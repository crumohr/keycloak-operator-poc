package de.taures.poc.keycloak.demo;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.notContaining;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.oidc.server.OidcWireMock;
import io.quarkus.test.oidc.server.OidcWiremockTestResource;

/**
 * Exercises the client_credentials grant of quarkus-oidc-client against the WireMock OIDC server:
 * the projected ServiceAccount token from the token file must be sent as the client_assertion
 * (and nothing else), OAuth errors from the token endpoint must be propagated without ever
 * echoing raw token strings, and raw tokens must not leak into the demo responses.
 */
@QuarkusTest
@WithTestResource(OidcWiremockTestResource.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class DemoTokenResourceTest {

    private static final Path TOKEN_FILE = Path.of("target", "sa-token.jwt");
    private static final String TOKEN_ENDPOINT = "/auth/realms/quarkus/token";
    private static final String CLIENT_ASSERTION_TYPE_PARAM = "client_assertion_type=urn%3Aietf%3Aparams%3Aoauth"
            + "%3Aclient-assertion-type%3Ajwt-bearer";
    private static final String SA_ISSUER = "https://kubernetes.default.svc.cluster.local";
    private static final String SA_SUBJECT = "system:serviceaccount:orders:orders-api";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * The initial projection is short-lived: the rotation test needs the assertion provider's
     * cached copy to expire so that the next grant re-reads the token file.
     */
    private static final long INITIAL_TTL_SECONDS = 15;

    private static String projectedSaToken;
    private static Instant initialProjectionExpiresAt;

    // The Keycloak access token the mocked token endpoint returns for a successful grant.
    private static final String ACCESS_TOKEN = OidcWiremockTestResource.generateJwtToken("orders-api", Set.of(),
            "sub-123", null, Set.of("https://server.example.com"),
            Map.of("azp", "orders-api", "jti", "demo-jti-1"));

    @OidcWireMock
    WireMockServer wireMock;

    @BeforeAll
    static void projectInitialServiceAccountToken() throws IOException {
        projectedSaToken = serviceAccountJwt("keycloak-poc", INITIAL_TTL_SECONDS);
        initialProjectionExpiresAt = Instant.now().plusSeconds(INITIAL_TTL_SECONDS);
        writeTokenFile(projectedSaToken);
    }

    /**
     * The assertion provider loads the token file when the application boots, before any test
     * method runs. Leaving a still-valid token behind would poison the next test run with a
     * cached assertion this run's @BeforeAll cannot replace, so the file ends up expired.
     */
    @AfterAll
    static void invalidateProjectedToken() throws IOException {
        writeTokenFile(serviceAccountJwt("keycloak-poc-invalidated", -600));
    }

    @BeforeEach
    void resetRequestJournal() {
        wireMock.resetRequests();
    }

    @Test
    @Order(1)
    void grantUsesSaTokenAsJwtBearerAssertion() {
        stubSuccessfulGrant();

        String body = given()
                .when().get("/demo/token")
                .then().statusCode(200)
                .body("access_token_claims.iss", equalTo("https://server.example.com"))
                .body("access_token_claims.azp", equalTo("orders-api"))
                .body("access_token_claims.sub", equalTo("sub-123"))
                .body("access_token_claims.jti", equalTo("demo-jti-1"))
                .body("access_token_claims.aud", equalTo("https://server.example.com"))
                .body("projectedToken.iss", equalTo(SA_ISSUER))
                .body("projectedToken.sub", equalTo(SA_SUBJECT))
                .body("projectedToken.aud[0]", equalTo("keycloak-poc"))
                .extract().body().asString();

        assertFalse(body.contains(ACCESS_TOKEN), "the raw access token must not appear in the response");
        assertFalse(body.contains(projectedSaToken), "the raw projected token must not appear in the response");

        wireMock.verify(1, tokenRequest()
                .withRequestBody(containing(CLIENT_ASSERTION_TYPE_PARAM))
                .withRequestBody(containing("client_assertion=" + projectedSaToken))
                .withRequestBody(notContaining("client_secret")));
    }

    @Test
    @Order(2)
    void grantFailurePropagatesTheOauthError() {
        wireMock.stubFor(post(urlEqualTo(TOKEN_ENDPOINT))
                .withRequestBody(containing("grant_type=client_credentials"))
                .willReturn(aResponse()
                        .withStatus(400)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"invalid_client\",\"error_description\":\"Client authentication failed\"}")));

        given()
                .when().get("/demo/token")
                .then().statusCode(401)
                .body("error", equalTo("invalid_client"))
                .body("error_description", equalTo("Client authentication failed"));

        wireMock.verify(1, tokenRequest()
                .withRequestBody(containing(CLIENT_ASSERTION_TYPE_PARAM))
                .withRequestBody(containing("client_assertion=" + projectedSaToken))
                .withRequestBody(notContaining("client_secret")));
    }

    /**
     * Some providers echo the submitted client assertion or token back in the error response;
     * whatever the token endpoint says, a JWT-shaped value must not reach the caller.
     */
    @Test
    @Order(3)
    void grantFailureDoesNotEchoJwtShapedValues() {
        wireMock.stubFor(post(urlEqualTo(TOKEN_ENDPOINT))
                .withRequestBody(containing("grant_type=client_credentials"))
                .willReturn(aResponse()
                        .withStatus(400)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"invalid_client\",\"error_description\":\"Client authentication failed, assertion: "
                                + ACCESS_TOKEN + "\"}")));

        given()
                .when().get("/demo/token")
                .then().statusCode(401)
                .body("error", equalTo("invalid_client"))
                .body("error_description", containsString("Client authentication failed"))
                .body("error_description", containsString("[redacted]"))
                .body("error_description", not(containsString(ACCESS_TOKEN)));
    }

    @Test
    @Order(4)
    void callReachesOwnOrdersEndpointWithTheObtainedToken() {
        stubSuccessfulGrant();

        String body = given()
                .when().get("/demo/call")
                .then().statusCode(200)
                .body("orders[0].id", equalTo("A-1001"))
                .body("orders[1].id", equalTo("A-1002"))
                .body("azp", equalTo("orders-api"))
                .body("sub", equalTo("sub-123"))
                .extract().body().asString();

        assertFalse(body.contains(ACCESS_TOKEN), "the raw access token must not appear in the response");
        assertFalse(body.contains(projectedSaToken), "the raw projected token must not appear in the response");
    }

    /**
     * The kubelet rotates the projected token behind the application's back: once the cached
     * assertion has expired, the next grant must send the rotated file content without any
     * restart or configuration change.
     */
    @Test
    @Order(5)
    void rotatedProjectionIsSentWithoutRestart() throws IOException {
        stubSuccessfulGrant();
        String rotated = serviceAccountJwt("keycloak-poc-rotated", 60);
        writeTokenFile(rotated);

        // Each attempt triggers a fresh grant; the provider keeps serving the cached projection
        // until it has expired, then re-reads the token file.
        awaitRotation(rotated, initialProjectionExpiresAt.plusSeconds(10));

        given()
                .when().get("/demo/token")
                .then().statusCode(200)
                .body("projectedToken.aud[0]", equalTo("keycloak-poc-rotated"));

        assertTrue(
                wireMock.findAll(tokenRequest().withRequestBody(containing("client_assertion=" + rotated))).size() >= 1,
                "the rotated projection must be sent as client_assertion");
        assertTrue(
                wireMock.findAll(tokenRequest()).stream()
                        .noneMatch(request -> request.getBodyAsString().contains("client_secret=")),
                "no request to the token endpoint may carry a client_secret");
    }

    private void awaitRotation(String rotated, Instant deadline) {
        org.awaitility.Awaitility.await()
                .atMost(Duration.between(Instant.now(), deadline).isNegative()
                        ? Duration.ofSeconds(1)
                        : Duration.between(Instant.now(), deadline))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> {
                    given().when().get("/demo/token").then().statusCode(200);
                    return !wireMock
                            .findAll(tokenRequest().withRequestBody(containing("client_assertion=" + rotated)))
                            .isEmpty();
                });
    }

    private void stubSuccessfulGrant() {
        wireMock.stubFor(post(urlEqualTo(TOKEN_ENDPOINT))
                .withRequestBody(containing("grant_type=client_credentials"))
                .willReturn(okJson("{\"access_token\":\"" + ACCESS_TOKEN + "\",\"expires_in\":300}")));
    }

    private static RequestPatternBuilder tokenRequest() {
        return postRequestedFor(urlEqualTo(TOKEN_ENDPOINT));
    }

    /**
     * A projected ServiceAccount token as created by the kubelet. For the WireMock-backed tests the
     * signature is never verified, so a placeholder signature segment is sufficient; the assertion
     * provider decodes the payload to read the expiry.
     */
    private static String serviceAccountJwt(String audience, long ttlSeconds) {
        try {
            Map<String, Object> claims = Map.of(
                    "iss", SA_ISSUER,
                    "sub", SA_SUBJECT,
                    "aud", Set.of(audience),
                    "iat", Instant.now().getEpochSecond(),
                    "exp", Instant.now().getEpochSecond() + ttlSeconds);
            String header = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            String payload = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(MAPPER.writeValueAsBytes(claims));
            return header + "." + payload + ".K8sProjection";
        } catch (IOException e) {
            throw new IllegalStateException("Cannot build the ServiceAccount token", e);
        }
    }

    private static void writeTokenFile(String token) throws IOException {
        Files.createDirectories(TOKEN_FILE.getParent());
        Files.writeString(TOKEN_FILE, token, StandardCharsets.UTF_8);
    }
}
