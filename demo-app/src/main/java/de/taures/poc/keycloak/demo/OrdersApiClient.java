package de.taures.poc.keycloak.demo;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;

import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/**
 * REST client for this application's own /api/orders, used by the /demo/call diagnostic endpoint.
 * The bearer token is passed explicitly; the client is deliberately not annotated with
 * {@code @OidcClientFilter} so that the token sent is exactly the one obtained for the call.
 */
@RegisterRestClient(configKey = "orders-api")
@Path("/")
public interface OrdersApiClient {

    @GET
    @Path("/api/orders")
    Response getOrders(@HeaderParam("Authorization") String authorization);
}
