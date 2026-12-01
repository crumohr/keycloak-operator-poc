package de.taures.poc.keycloak.demo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Base64;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.rest.client.inject.RestClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.quarkus.oidc.client.OidcClient;
import io.quarkus.oidc.client.OidcClientException;
import io.quarkus.oidc.client.Tokens;

@Path("/demo")
@Produces(MediaType.APPLICATION_JSON)
public class DemoTokenResource {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration GRANT_TIMEOUT = Duration.ofSeconds(10);

    @Inject
    OidcClient oidcClient;

    @RestClient
    OrdersApiClient ordersApi;

    @ConfigProperty(name = "quarkus.oidc-client.credentials.jwt.token-path")
    String tokenPath;

    /**
     * Performs a fresh client_credentials grant and reports the decoded claims of the obtained
     * access token plus the claims of the projected ServiceAccount token file at response time.
     * OidcClient.getTokens() posts a new grant request on every call; it does not cache tokens
     * (unlike the {@code @Token} filter path, whose cache lives in TokensHelper). The projected
     * token claims are not necessarily the ones of the assertion that was sent for this grant:
     * the assertion provider caches the file content until its expiry, so right after a kubelet
     * rotation the file is ahead of the assertion still in use. Raw token strings are never
     * returned.
     */
    @GET
    @Path("/token")
    public Response token() {
        try {
            Tokens tokens = freshGrant();
            JsonNode projectedTokenClaims = selectClaims(jwtPayload(readAssertionToken()), "iss", "sub", "aud", "iat",
                    "exp");
            JsonNode accessTokenClaims = selectClaims(jwtPayload(tokens.getAccessToken()), "iss", "azp", "sub", "aud",
                    "exp", "iat", "jti");

            ObjectNode response = MAPPER.createObjectNode();
            response.set("access_token_claims", accessTokenClaims);
            response.set("projectedToken", projectedTokenClaims);
            return Response.ok(response).build();
        } catch (OidcClientException e) {
            return grantFailure(e);
        } catch (IOException e) {
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .type(MediaType.APPLICATION_JSON)
                    .entity(MAPPER.createObjectNode().put("error", "server_error").put("error_description",
                            "Cannot read or decode the client assertion or the access token: " + e.getMessage()))
                    .build();
        }
    }

    /**
     * Obtains a token as above and calls this application's own /api/orders with it, returning the
     * downstream response.
     */
    @GET
    @Path("/call")
    public Response call() {
        Tokens tokens;
        try {
            tokens = freshGrant();
        } catch (OidcClientException e) {
            return grantFailure(e);
        }
        try (Response downstream = ordersApi.getOrders("Bearer " + tokens.getAccessToken())) {
            String body = downstream.readEntity(String.class);
            return Response.status(downstream.getStatus()).type(MediaType.APPLICATION_JSON).entity(body).build();
        }
    }

    private Tokens freshGrant() {
        return oidcClient.getTokens().await().atMost(GRANT_TIMEOUT);
    }

    private String readAssertionToken() throws IOException {
        return Files.readString(java.nio.file.Path.of(tokenPath), StandardCharsets.UTF_8).trim();
    }

    private static final int ERROR_DESCRIPTION_MAX_LENGTH = 200;
    private static final java.util.regex.Pattern JWT_SHAPE =
            java.util.regex.Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");

    /**
     * OidcClientImpl fails the grant with the raw token endpoint response body as the exception
     * message, so the OAuth error and error_description survive here. Only the parsed error and
     * error_description fields are passed on; anything JWT-shaped is redacted and the
     * description is capped, because token endpoint errors of some providers echo submitted
     * tokens back.
     */
    private static Response grantFailure(OidcClientException e) {
        ObjectNode response = MAPPER.createObjectNode();
        String body = e.getMessage();
        String error;
        String errorDescription;
        try {
            JsonNode json = MAPPER.readTree(body);
            error = json.path("error").asText(null);
            errorDescription = json.path("error_description").asText(null);
        } catch (Exception parseFailure) {
            error = "server_error";
            errorDescription = body;
        }
        response.put("error", redact(error));
        response.put("error_description", cap(redact(errorDescription)));
        return Response.status(Response.Status.UNAUTHORIZED).type(MediaType.APPLICATION_JSON).entity(response).build();
    }

    private static String redact(String value) {
        return value == null ? null : JWT_SHAPE.matcher(value).replaceAll("[redacted]");
    }

    private static String cap(String value) {
        if (value == null || value.length() <= ERROR_DESCRIPTION_MAX_LENGTH) {
            return value;
        }
        return value.substring(0, ERROR_DESCRIPTION_MAX_LENGTH);
    }

    private static JsonNode jwtPayload(String jwt) throws IOException {
        String[] parts = jwt.split("\\.");
        if (parts.length < 2) {
            throw new IOException("not a JWT: expected at least two segments");
        }
        return MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
    }

    private static ObjectNode selectClaims(JsonNode payload, String... claimNames) {
        ObjectNode selected = MAPPER.createObjectNode();
        for (String claimName : claimNames) {
            selected.set(claimName, payload.get(claimName));
        }
        return selected;
    }
}
