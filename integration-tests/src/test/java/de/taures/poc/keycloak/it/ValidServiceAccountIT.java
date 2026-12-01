/*
 * Test 1: the workload's own ServiceAccount obtains an access token, both through the
 * demo application and directly against the token endpoint.
 */
package de.taures.poc.keycloak.it;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValidServiceAccountIT {

    @Test
    void demoObtainsAccessTokenForItsServiceAccount() {
        TestSupport.Response token = TestSupport.get(TestSupport.DEMO_URL + "/demo/token");

        assertTrue(token.isOk(), "GET /demo/token returned " + token.status() + ": " + token.body());
        assertEquals("orders-api", token.body().path("access_token_claims").path("azp").asText(),
                "the access token must be issued to the orders-api client");
        assertEquals(TestSupport.REALM_ISSUER, token.body().path("access_token_claims").path("iss").asText(),
                "the access token must come from the PoC realm");
        assertTrue(hasAudience(token.body().path("projectedToken").path("aud"), TestSupport.REALM_ISSUER),
                "the projected assertion must be bound to the realm issuer as its audience: " + token.body());
    }

    /** The aud claim of a Kubernetes ServiceAccount token is an array. */
    private static boolean hasAudience(com.fasterxml.jackson.databind.JsonNode aud, String expected) {
        if (aud.isArray()) {
            for (var value : aud) {
                if (expected.equals(value.asText())) {
                    return true;
                }
            }
            return false;
        }
        return expected.equals(aud.asText(null));
    }

    @Test
    void demoCallsTheOrdersApi() {
        TestSupport.Response call = TestSupport.get(TestSupport.DEMO_URL + "/demo/call");

        assertTrue(call.isOk(), "GET /demo/call returned " + call.status() + ": " + call.body());
        assertEquals("orders-api", call.body().path("azp").asText(),
                "the orders must be served to the orders-api client");
        assertEquals(2, call.body().path("orders").size(), "the demo's two orders must come back");
    }

    @Test
    void serviceAccountTokenObtainsAccessTokenFromTheTokenEndpoint() {
        String assertion = TestSupport.serviceAccountToken(TestSupport.ORDERS_NAMESPACE, "orders-api");

        TestSupport.Response grant = TestSupport.clientCredentialsGrant(assertion, null);

        // Status only: the response body of a successful grant contains an access token,
        // so it never goes into a message.
        assertTrue(grant.isOk(), "the token endpoint returned HTTP " + grant.status());
        assertNotNull(grant.body().path("access_token").asText(null),
                "the grant must return an access token");
    }
}
