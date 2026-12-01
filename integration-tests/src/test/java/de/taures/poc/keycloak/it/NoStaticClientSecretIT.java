/*
 * Test 3: no static OIDC client secret exists anywhere on the workload path.
 *
 * Three angles: the demo Deployment mounts or references no Secret; namespace "orders"
 * contains no Secret carrying client credentials (the only Secrets present are the
 * controller-manager-generated kubernetes.io/service-account-token Secrets that every
 * ServiceAccount gets); and in Keycloak the client authenticates with federated-jwt, so
 * a client_credentials grant with the client secret Keycloak generated for it is rejected.
 *
 * The Keycloak angle reads the operator's initial admin Secret and the Admin REST API:
 * the test harness may use those, the workload path must not.
 */
package de.taures.poc.keycloak.it;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.apps.Deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NoStaticClientSecretIT {

    private static final String SERVICE_ACCOUNT_TOKEN_TYPE = "kubernetes.io/service-account-token";

    @Test
    void demoDeploymentReferencesNoSecret() {
        Deployment deployment = TestSupport.k8s().apps().deployments()
                .inNamespace(TestSupport.ORDERS_NAMESPACE).withName("orders-api").get();
        assertNotNull(deployment, "the demo Deployment must exist");

        deployment.getSpec().getTemplate().getSpec().getContainers().forEach(container -> {
            List<EnvVar> env = container.getEnv();
            if (env != null) {
                env.forEach(var -> assertFalse(
                        var.getValueFrom() != null && var.getValueFrom().getSecretKeyRef() != null,
                        "no env var may read from a Secret: " + var.getName()));
            }
            List<io.fabric8.kubernetes.api.model.EnvFromSource> envFrom = container.getEnvFrom();
            if (envFrom != null) {
                envFrom.forEach(source -> assertTrue(source.getSecretRef() == null,
                        "no envFrom block may come from a Secret"));
            }
        });

        List<Volume> volumes = deployment.getSpec().getTemplate().getSpec().getVolumes();
        if (volumes != null) {
            volumes.forEach(volume -> {
                assertTrue(volume.getSecret() == null,
                        "no volume may be a Secret volume: " + volume.getName());
                assertTrue(volume.getProjected() == null || volume.getProjected().getSources() == null
                        || volume.getProjected().getSources().stream()
                                .noneMatch(source -> source.getSecret() != null),
                        "no projected source may be a Secret: " + volume.getName());
            });
        }

        assertEquals(Boolean.FALSE, deployment.getSpec().getTemplate().getSpec().getAutomountServiceAccountToken(),
                "the demo must not mount its Kubernetes ServiceAccount token");
    }

    @Test
    void ordersNamespaceContainsNoClientCredentialSecret() {
        // Expected finding: no Secret at all. Since Kubernetes 1.24 the controller manager
        // no longer generates a long-lived token Secret per ServiceAccount, so a clean
        // "orders" namespace contains zero Secrets. On clusters that still generate them,
        // the kubernetes.io/service-account-token type distinguishes them from OIDC client
        // credentials; anything else in this namespace is a client credential in disguise.
        List<io.fabric8.kubernetes.api.model.Secret> secrets = TestSupport.k8s().secrets()
                .inNamespace(TestSupport.ORDERS_NAMESPACE).list().getItems();

        secrets.forEach(secret -> assertEquals(SERVICE_ACCOUNT_TOKEN_TYPE, secret.getType(),
                "a Secret that is not a generated ServiceAccount token has no business in this namespace: "
                        + secret.getMetadata().getName()));
    }

    @Test
    void keycloakClientUsesFederatedJwtAndRejectsItsGeneratedSecret() {
        JsonNode client = fetchClientThroughAdminApi();

        assertEquals("federated-jwt", client.path("clientAuthenticatorType").asText(),
                "the client must authenticate through the federated-jwt authenticator");
        assertEquals("system:serviceaccount:orders:orders-api",
                client.path("attributes").path("jwt.credential.sub").asText(),
                "the client must be bound to the workload's ServiceAccount subject");

        String generatedSecret = client.path("secret").asText("");
        String secretUnderTest;
        String observedCase;
        if (!generatedSecret.isBlank()) {
            // Observed case: Keycloak generated a secret for the confidential client at
            // import time. The grant below proves that very secret worthless.
            secretUnderTest = generatedSecret;
            observedCase = "the secret Keycloak generated for the client";
        } else {
            // The other acceptable case: no secret at all. The Admin API must say so
            // explicitly (JSON null, not some blank value), and the static-credential
            // path is still proven dead with a random value.
            assertTrue(client.path("secret").isNull() || client.path("secret").isMissingNode(),
                    "the Admin API returned neither a secret nor an explicit null");
            secretUnderTest = "no-secret-was-generated-" + UUID.randomUUID();
            observedCase = "a random value because the Admin API returned no secret";
        }

        TestSupport.Response grant = TestSupport.clientSecretGrant("orders-api", secretUnderTest);

        // Status and error code only: the response body of an unexpectedly successful
        // grant would contain an access token, so it never goes into a message.
        assertEquals(401, grant.status(),
                "a client_credentials grant must be rejected; the client's authentication flow accepts only the projected assertion, regardless of the static secret (tested with " + observedCase + ")");
        assertEquals("invalid_client", grant.error(),
                "the OAuth error for a rejected static secret is invalid_client");
    }

    private JsonNode fetchClientThroughAdminApi() {
        io.fabric8.kubernetes.api.model.Secret adminSecret = TestSupport.k8s().secrets()
                .inNamespace(TestSupport.KEYCLOAK_NAMESPACE).withName("keycloak-initial-admin").get();
        assertNotNull(adminSecret, "the operator must create the initial admin Secret");

        String username = decode(adminSecret, "username");
        String password = decode(adminSecret, "password");
        TestSupport.Response adminToken = TestSupport.postForm(
                TestSupport.KEYCLOAK_URL + "/realms/master/protocol/openid-connect/token",
                Map.of("grant_type", "password", "client_id", "admin-cli",
                        "username", username, "password", password));
        assertTrue(adminToken.isOk(), "the initial admin must obtain an admin token (status " + adminToken.status() + ")");
        String bearer = adminToken.body().path("access_token").asText();

        // None of the assertion messages below concatenates a response body: the token
        // responses carry access tokens and the client representation carries its secret.
        TestSupport.Response search = TestSupport.getWithBearer(
                TestSupport.KEYCLOAK_URL + "/admin/realms/" + TestSupport.REALM + "/clients?clientId=orders-api",
                bearer);
        assertTrue(search.isOk(), "the client search failed (status " + search.status() + ")");
        JsonNode client = search.body().get(0);
        assertNotNull(client, "the orders-api client must exist in the realm");

        TestSupport.Response full = TestSupport.getWithBearer(
                TestSupport.KEYCLOAK_URL + "/admin/realms/" + TestSupport.REALM
                        + "/clients/" + client.path("id").asText(),
                bearer);
        assertTrue(full.isOk(), "fetching the full client representation failed (status " + full.status() + ")");
        return full.body();
    }

    private static String decode(io.fabric8.kubernetes.api.model.Secret secret, String key) {
        return new String(Base64.getDecoder().decode(secret.getData().get(key)), StandardCharsets.UTF_8);
    }
}
