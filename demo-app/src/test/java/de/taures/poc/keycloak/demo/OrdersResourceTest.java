package de.taures.poc.keycloak.demo;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.oidc.server.OidcWiremockTestResource;

@QuarkusTest
@WithTestResource(OidcWiremockTestResource.class)
public class OrdersResourceTest {

    @Test
    void rejectsRequestsWithoutToken() {
        given()
                .when().get("/api/orders")
                .then().statusCode(401);
    }

    @Test
    void returnsOrdersAndCallerClaimsForValidToken() {
        String token = OidcWiremockTestResource.generateJwtToken("erika", Set.of("user"), "sub-erika-1", null,
                Set.of("https://server.example.com"), Map.of("azp", "orders-api"));

        given()
                .auth().oauth2(token)
                .when().get("/api/orders")
                .then().statusCode(200)
                .body("orders.size()", equalTo(2))
                .body("orders[0].id", equalTo("A-1001"))
                .body("orders[0].customer", equalTo("Erika Muster"))
                .body("orders[1].id", equalTo("A-1002"))
                .body("azp", equalTo("orders-api"))
                .body("sub", equalTo("sub-erika-1"));
    }
}
