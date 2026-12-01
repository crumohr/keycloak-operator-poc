/*
 * Test 4 (tagged "extended", runs with -Pextended): the kubelet rotates the projected
 * token and the workload keeps authenticating, without any restart.
 *
 * Observing a newer iat in the file alone does not prove the workload uses the rotated
 * token: the Quarkus assertion provider may still send the cached old one, which stays
 * valid until its exp. The test therefore waits past the ORIGINAL token's exp (plus a
 * margin) and then requires a successful grant: at that point only the rotated token
 * can be valid, so the 200 proves the workload uses it.
 *
 * The projection lives for 600 s and the kubelet rotates the file at 80% of that, so the
 * test polls up to ten minutes for the newer iat.
 */
package de.taures.poc.keycloak.it;

import java.time.Instant;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.fabric8.kubernetes.api.model.Pod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("extended")
class TokenRenewalIT {

    private static final long POLL_INTERVAL_MILLIS = 15_000;
    private static final long ROTATION_DEADLINE_MILLIS = 10 * 60 * 1000;
    /** Margin after the original token's exp, for clock differences around the cluster. */
    private static final long EXPIRY_MARGIN_MILLIS = 30_000;

    @Test
    void rotatedProjectedTokenKeepsWorkingWithoutRestart() throws InterruptedException {
        Pod pod = demoPod();
        int restartsBefore = pod.getStatus().getContainerStatuses().get(0).getRestartCount();

        TestSupport.Response first = TestSupport.get(TestSupport.DEMO_URL + "/demo/token");
        assertTrue(first.isOk(), "GET /demo/token returned " + first.status() + ": " + first.body());
        long iatBefore = first.body().path("projectedToken").path("iat").asLong();
        long expBefore = first.body().path("projectedToken").path("exp").asLong();

        long rotationDeadline = System.currentTimeMillis() + ROTATION_DEADLINE_MILLIS;
        long iatRotated = iatBefore;
        while (System.currentTimeMillis() < rotationDeadline) {
            Thread.sleep(POLL_INTERVAL_MILLIS);

            long currentIat = projectedTokenIat();
            if (currentIat > iatBefore) {
                iatRotated = currentIat;
                break;
            }
        }
        assertTrue(iatRotated > iatBefore,
                "the kubelet did not rotate the projected token within "
                        + (ROTATION_DEADLINE_MILLIS / 1000) + " s (iat stayed at " + Instant.ofEpochSecond(iatBefore) + ")");

        // Once the original token's exp has passed, only the rotated one can be valid.
        long onlyRotatedValidAfter = expBefore * 1000 + EXPIRY_MARGIN_MILLIS;
        while (System.currentTimeMillis() < onlyRotatedValidAfter) {
            long remaining = onlyRotatedValidAfter - System.currentTimeMillis();
            Thread.sleep(Math.min(POLL_INTERVAL_MILLIS, remaining));
        }

        TestSupport.Response afterExpiry = TestSupport.get(TestSupport.DEMO_URL + "/demo/token");
        assertTrue(afterExpiry.isOk(),
                "the grant failed after the original token expired (status " + afterExpiry.status()
                        + "), so the workload is not using the rotated token");
        assertTrue(afterExpiry.body().path("projectedToken").path("iat").asLong() > iatBefore,
                "the grant at this point must be based on the rotated file content");

        Pod podAfter = demoPod();
        assertEquals(restartsBefore, podAfter.getStatus().getContainerStatuses().get(0).getRestartCount(),
                "the rotation must not restart the Pod");
    }

    /** A /demo/token call; also asserts the grant keeps succeeding while polling. */
    private long projectedTokenIat() {
        TestSupport.Response token = TestSupport.get(TestSupport.DEMO_URL + "/demo/token");
        assertTrue(token.isOk(), "GET /demo/token returned " + token.status() + ": " + token.body());
        return token.body().path("projectedToken").path("iat").asLong();
    }

    private Pod demoPod() {
        return TestSupport.k8s().pods().inNamespace(TestSupport.ORDERS_NAMESPACE)
                .withLabel("app", "orders-api").list().getItems().get(0);
    }
}
