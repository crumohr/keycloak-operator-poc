/*
 * Test 5: a ServiceAccount named orders-api in another namespace has a different subject
 * (system:serviceaccount:attacker:orders-api) and must not authenticate as the client
 * bound to system:serviceaccount:orders:orders-api.
 */
package de.taures.poc.keycloak.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.ServiceAccountBuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NamespaceIsolationIT {

    private static final String ATTACKER_NAMESPACE = "attacker";

    @AfterEach
    void cleanup() {
        TestSupport.k8s().namespaces().withName(ATTACKER_NAMESPACE).delete();
    }

    @Test
    void sameServiceAccountNameInAnotherNamespaceIsRejected() {
        TestSupport.assertMatchingSubjectIsAccepted();

        TestSupport.k8s().namespaces()
                .resource(new NamespaceBuilder().withNewMetadata().withName(ATTACKER_NAMESPACE).endMetadata().build())
                .create();
        TestSupport.k8s().serviceAccounts().inNamespace(ATTACKER_NAMESPACE)
                .resource(new ServiceAccountBuilder().withNewMetadata()
                        .withName("orders-api").withNamespace(ATTACKER_NAMESPACE).endMetadata().build())
                .create();

        String assertion = TestSupport.serviceAccountToken(ATTACKER_NAMESPACE, "orders-api");
        TestSupport.Response grant = TestSupport.clientCredentialsGrant(assertion, "orders-api");

        // Status and error code only: the response body of an unexpectedly successful
        // grant would contain an access token, so it never goes into a message.
        assertEquals(401, grant.status(),
                "the token endpoint must reject the subject of the attacker namespace (the positive control passed)");
        assertEquals("invalid_client", grant.error(),
                "the OAuth error for a subject from another namespace is invalid_client");
    }
}
