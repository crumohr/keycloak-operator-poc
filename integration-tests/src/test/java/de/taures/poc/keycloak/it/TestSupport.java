/*
 * Shared environment and helpers for the E2E tests: the fabric8 Kubernetes client built
 * from the KIND kubeconfig, ServiceAccount tokens via the TokenRequest API, and a plain
 * HTTP client for Keycloak and the demo application.
 */
package de.taures.poc.keycloak.it;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.fabric8.kubernetes.api.model.authentication.TokenRequest;
import io.fabric8.kubernetes.api.model.authentication.TokenRequestBuilder;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TestSupport {

    static final String KEYCLOAK_NAMESPACE = System.getProperty("keycloak.namespace", "keycloak");
    static final String ORDERS_NAMESPACE = System.getProperty("demo.namespace", "orders");
    static final String REALM = System.getProperty("keycloak.realm.name", "platform");
    /** The realm issuer URL: the fixed-hostname issuer, and the audience of every assertion. */
    static final String REALM_ISSUER = requiredProperty("keycloak.realm.url");
    static final String KEYCLOAK_URL = requiredProperty("keycloak.url");
    static final String DEMO_URL = requiredProperty("demo.url");

    static final String JWT_BEARER_ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static KubernetesClient client;

    private TestSupport() {
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("system property " + name + " is not set; it is provided by the Maven build");
        }
        return value;
    }

    /** The fabric8 client of the test cluster, built from the kubeconfig the build produced. */
    static synchronized KubernetesClient k8s() {
        if (client == null) {
            String kubeconfig = requiredProperty("kubeconfig");
            try {
                client = new KubernetesClientBuilder()
                        .withConfig(Config.fromKubeconfig(Files.readString(Path.of(kubeconfig), StandardCharsets.UTF_8)))
                        .build();
            } catch (IOException e) {
                throw new IllegalStateException("cannot read kubeconfig at " + kubeconfig, e);
            }
        }
        return client;
    }

    /** The token endpoint of the PoC realm, reached through the host-mapped NodePort. */
    static String realmTokenEndpoint() {
        return KEYCLOAK_URL + "/realms/" + REALM + "/protocol/openid-connect/token";
    }

    /**
     * The ServiceAccount issuer of the test cluster, from the API server's OIDC discovery
     * endpoint: the same source deploy.sh configured the Kubernetes identity provider
     * with, read here independently instead of assumed.
     */
    static String clusterServiceAccountIssuer() {
        String issuer;
        try {
            issuer = JSON.readTree(k8s().raw("/.well-known/openid-configuration"))
                    .path("issuer").asText(null);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read the cluster's OIDC discovery document", e);
        }
        if (issuer == null || issuer.isBlank()) {
            throw new IllegalStateException("the cluster's OIDC discovery document carries no issuer");
        }
        return issuer;
    }

    /**
     * A ServiceAccount token from the TokenRequest API, bound to the realm issuer as its
     * audience: the same audience the workload's projected token carries.
     *
     * The decoded claims are asserted before the token is used – issuer: the cluster
     * issuer, audience: exactly the realm issuer URL, subject: the requested
     * ServiceAccount – so the tests that post a token can only pass or fail because of
     * the subject it carries. No signature check: the TokenRequest API is the trusted
     * source, Keycloak does the signature check.
     */
    static String serviceAccountToken(String namespace, String serviceAccount) {
        TokenRequest request = new TokenRequestBuilder()
                .withNewMetadata().withName(serviceAccount).endMetadata()
                .withNewSpec()
                .withAudiences(REALM_ISSUER)
                .withExpirationSeconds(3600L)
                .endSpec()
                .build();
        TokenRequest response = k8s().serviceAccounts()
                .inNamespace(namespace)
                .withName(serviceAccount)
                .tokenRequest(request);
        String token = response.getStatus() == null ? null : response.getStatus().getToken();
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("TokenRequest for " + namespace + "/" + serviceAccount + " returned no token");
        }

        JsonNode claims = jwtPayload(token);
        assertEquals(clusterServiceAccountIssuer(), claims.path("iss").asText(),
                "the TokenRequest must issue with the cluster issuer the Kubernetes IdP is configured with");
        JsonNode aud = claims.get("aud");
        boolean exactlyRealmIssuer = aud != null && aud.isArray()
                ? aud.size() == 1 && REALM_ISSUER.equals(aud.get(0).asText())
                : REALM_ISSUER.equals(aud.asText(null));
        assertTrue(exactlyRealmIssuer,
                "the TokenRequest audience must be exactly the realm issuer URL, not " + aud);
        assertEquals("system:serviceaccount:" + namespace + ":" + serviceAccount, claims.path("sub").asText(),
                "the TokenRequest must carry the ServiceAccount's own subject");
        return token;
    }

    /**
     * Positive control for the rejection tests: the token the helper just validated for
     * orders:orders-api is accepted by the token endpoint in the same test run. A
     * rejection in those tests can then only be caused by the subject difference.
     */
    static void assertMatchingSubjectIsAccepted() {
        String assertion = serviceAccountToken(ORDERS_NAMESPACE, "orders-api");
        Response grant = clientCredentialsGrant(assertion, null);
        assertTrue(grant.isOk(),
                "positive control failed: the orders:orders-api ServiceAccount must authenticate (status " + grant.status() + ")");
    }

    /**
     * A master admin bearer token from the initial admin Secret the operator created.
     * Only the test harness uses it; the workload path never may.
     */
    static String adminBearer() {
        io.fabric8.kubernetes.api.model.Secret adminSecret = k8s().secrets()
                .inNamespace(KEYCLOAK_NAMESPACE).withName("keycloak-initial-admin").get();
        assertTrue(adminSecret != null, "the operator must create the initial admin Secret");

        Response adminToken = postForm(
                KEYCLOAK_URL + "/realms/master/protocol/openid-connect/token",
                Map.of("grant_type", "password", "client_id", "admin-cli",
                        "username", base64SecretValue(adminSecret, "username"),
                        "password", base64SecretValue(adminSecret, "password")));
        assertTrue(adminToken.isOk(), "the initial admin must obtain an admin token (status " + adminToken.status() + ")");
        String bearer = adminToken.body().path("access_token").asText(null);
        assertTrue(bearer != null && !bearer.isBlank(), "the admin token response carries no access token");
        return bearer;
    }

    /**
     * The full client representation from the Admin REST API, or null if the realm has
     * no client of that name: the consent tests assert both directions (no client ever
     * created, and a managed client disabled).
     */
    static JsonNode findClient(String clientId) {
        Response search = getWithBearer(
                KEYCLOAK_URL + "/admin/realms/" + REALM + "/clients?clientId=" + encode(clientId),
                adminBearer());
        assertTrue(search.isOk(), "the client search failed (status " + search.status() + ")");
        JsonNode match = search.body().isArray() && !search.body().isEmpty() ? search.body().get(0) : null;
        if (match == null) {
            return null;
        }
        Response full = getWithBearer(
                KEYCLOAK_URL + "/admin/realms/" + REALM + "/clients/" + match.path("id").asText(),
                adminBearer());
        assertTrue(full.isOk(), "fetching the full client representation failed (status " + full.status() + ")");
        return full.body();
    }

    private static String base64SecretValue(io.fabric8.kubernetes.api.model.Secret secret, String key) {
        String value = secret.getData().get(key);
        assertTrue(value != null, "the Secret carries no '" + key + "' entry");
        return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
    }

    /**
     * Polls until the condition holds, with a timeout naming what is waited for. All
     * waits in the consent tests go through here: they name what they wait for and
     * fail with that name, not with a bare flag that stopped flipping.
     */
    static void await(String what, Duration timeout, Duration pollInterval, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("timed out after " + timeout.toSeconds() + " s waiting for " + what);
            }
            try {
                Thread.sleep(pollInterval.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for " + what, e);
            }
        }
    }

    private static JsonNode jwtPayload(String token) {
        String[] parts = token.split("\\.");
        if (parts.length < 2) {
            throw new IllegalStateException("the TokenRequest did not return a JWT");
        }
        try {
            return JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
        } catch (IOException e) {
            throw new IllegalStateException("cannot decode the TokenRequest token payload", e);
        }
    }

    /** A client_credentials grant with the given assertion as jwt-bearer client assertion. */
    static Response clientCredentialsGrant(String clientAssertion, String clientId) {
        StringBuilder form = new StringBuilder()
                .append("grant_type=client_credentials")
                .append("&client_assertion_type=").append(encode(JWT_BEARER_ASSERTION_TYPE))
                .append("&client_assertion=").append(encode(clientAssertion));
        if (clientId != null) {
            form.append("&client_id=").append(encode(clientId));
        }
        return postForm(realmTokenEndpoint(), form.toString());
    }

    /** A client_credentials grant with a static client secret, the path that must not work. */
    static Response clientSecretGrant(String clientId, String clientSecret) {
        String form = "grant_type=client_credentials"
                + "&client_id=" + encode(clientId)
                + "&client_secret=" + encode(clientSecret);
        return postForm(realmTokenEndpoint(), form);
    }

    static Response get(String url) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .GET()
                .build();
        return send(request);
    }

    static Response getWithBearer(String url, String bearerToken) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + bearerToken)
                .GET()
                .build();
        return send(request);
    }

    static Response postWithBearer(String url, String bearerToken, String jsonBody) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + bearerToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();
        return send(request);
    }

    static Response deleteWithBearer(String url, String bearerToken) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + bearerToken)
                .DELETE()
                .build();
        return send(request);
    }

    static Response postForm(String url, Map<String, String> form) {
        return postForm(url, form.entrySet().stream()
                .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                .collect(Collectors.joining("&")));
    }

    static Response postForm(String url, String encodedForm) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encodedForm, StandardCharsets.UTF_8))
                .build();
        return send(request);
    }

    private static Response send(HttpRequest request) {
        HttpResponse<String> response;
        try {
            response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("request to " + request.uri() + " failed", e);
        }
        JsonNode body;
        try {
            body = JSON.readTree(response.body());
        } catch (IOException notJson) {
            body = JSON.getNodeFactory().textNode(response.body());
        }
        return new Response(response.statusCode(), body);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** An HTTP response with the parsed body; token endpoint errors are JSON error objects. */
    record Response(int status, JsonNode body) {
        boolean isOk() {
            return status == 200;
        }

        String error() {
            return body.path("error").asText(null);
        }
    }
}
