/*
 * Test 2: a different ServiceAccount of the same namespace must not authenticate as the
 * orders-api client. The federated lookup finds the client by the assertion's subject, so
 * the wrong subject leaves the flow without a client: HTTP 401, error=invalid_client,
 * with and without a client_id parameter.
 */
package de.taures.poc.keycloak.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.fabric8.kubernetes.api.model.ServiceAccount;
import io.fabric8.kubernetes.api.model.ServiceAccountBuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WrongServiceAccountIT {

    private static final String SA_NAME = "unauthorized-client";

    @AfterEach
    void cleanup() {
        TestSupport.k8s().serviceAccounts().inNamespace(TestSupport.ORDERS_NAMESPACE).withName(SA_NAME).delete();
    }

    @Test
    void wrongServiceAccountIsRejectedWithClientId() {
        TestSupport.assertMatchingSubjectIsAccepted();

        String assertion = tokenOfUnauthorizedClient();
        TestSupport.Response grant = TestSupport.clientCredentialsGrant(assertion, "orders-api");

        assertInvalidClient(grant);
    }

    @Test
    void wrongServiceAccountIsRejectedWithoutClientId() {
        TestSupport.assertMatchingSubjectIsAccepted();

        String assertion = tokenOfUnauthorizedClient();
        TestSupport.Response grant = TestSupport.clientCredentialsGrant(assertion, null);

        assertInvalidClient(grant);
    }

    private String tokenOfUnauthorizedClient() {
        TestSupport.k8s().serviceAccounts().inNamespace(TestSupport.ORDERS_NAMESPACE)
                .resource(new ServiceAccountBuilder().withNewMetadata().withName(SA_NAME).endMetadata().build())
                .create();
        return TestSupport.serviceAccountToken(TestSupport.ORDERS_NAMESPACE, SA_NAME);
    }

    private static void assertInvalidClient(TestSupport.Response grant) {
        // Status and error code only: the response body of an unexpectedly successful
        // grant would contain an access token, so it never goes into a message.
        assertEquals(401, grant.status(),
                "the token endpoint must reject the assertion of the wrong ServiceAccount (the positive control passed)");
        assertEquals("invalid_client", grant.error(),
                "the OAuth error for an unmatched federated subject is invalid_client");
        assertTrue(grant.body().path("error_description").asText("").contains("Invalid client"),
                "the description names the invalid client credentials");
    }
}
