package de.taures.poc.keycloak.demo;

import java.util.List;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import org.eclipse.microprofile.jwt.JsonWebToken;

@Path("/api/orders")
@Produces(MediaType.APPLICATION_JSON)
public class OrdersResource {

    public record Order(String id, String customer, String item) {
    }

    public record OrdersResponse(List<Order> orders, String azp, String sub) {
    }

    private static final List<Order> ORDERS = List.of(
            new Order("A-1001", "Erika Muster", "Rubber duck, yellow"),
            new Order("A-1002", "Tobias Beispiel", "Notebook, A4, squared"));

    @Inject
    JsonWebToken caller;

    @GET
    public OrdersResponse getOrders() {
        return new OrdersResponse(ORDERS, caller.getClaim("azp"), caller.getSubject());
    }
}
