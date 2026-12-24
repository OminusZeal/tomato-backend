package com.tomato.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "app.eval.enabled=true",
        "spring.datasource.url=jdbc:postgresql://localhost:5432/tomato_test",
        "spring.data.redis.database=15"
})
@AutoConfigureMockMvc
class OrderStatusIntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcClient jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {

        String secret = UUID.randomUUID().toString()
                + UUID.randomUUID();

        registry.add("app.jwt.secret", () -> secret);
    }

    private record Fixture(
            UUID orderId,
            UUID riderId,
            String customerToken,
            String restaurantToken,
            String riderToken
    ) {}

    private Fixture createOrder() throws Exception {

        String actorsResponse = mvc.perform(
                        post("/api/eval/actors")
                                .contentType("application/json")
                                .content("""
                                {
                                  "riders": 1,
                                  "restaurants": 1,
                                  "customers": 1,
                                  "near": {
                                    "lat": 13.08,
                                    "lng": 80.27
                                  },
                                  "rider_capacity": 2
                                }
                                """)
                )
                .andExpect(status().is2xxSuccessful())
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode actors = mapper.readTree(actorsResponse);

        JsonNode customer = actors.get("customers").get(0);
        JsonNode restaurant = actors.get("restaurants").get(0);
        JsonNode rider = actors.get("riders").get(0);

        String body = """
                {
                  "restaurant_id": "%s",
                  "total": 300,
                  "dropoff_lat": 13.085,
                  "dropoff_lng": 80.275,
                  "items": []
                }
                """.formatted(restaurant.get("id").asText());

        String result = mvc.perform(
                        post("/api/orders")
                                .header(
                                        "Authorization",
                                        "Bearer " + customer.get("token").asText()
                                )
                                .header(
                                        "Idempotency-Key",
                                        UUID.randomUUID().toString()
                                )
                                .contentType("application/json")
                                .content(body)
                )
                .andExpect(status().is2xxSuccessful())
                .andReturn()
                .getResponse()
                .getContentAsString();

        return new Fixture(
                UUID.fromString(
                        mapper.readTree(result).get("id").asText()
                ),
                UUID.fromString(rider.get("id").asText()),
                customer.get("token").asText(),
                restaurant.get("token").asText(),
                rider.get("token").asText()
        );
    }

    private ResultActions transition(
            Fixture fixture,
            String token,
            String target
    ) throws Exception {

        return mvc.perform(
                post("/api/orders/{id}/status", fixture.orderId())
                        .header("Authorization", "Bearer " + token)
                        .contentType("application/json")
                        .content("""
                                {"status":"%s"}
                                """.formatted(target))
        );
    }

    // Test-only fixture. Payment webhook is tested separately.
    private void markPaid(Fixture fixture) {

        jdbc.sql("""
                UPDATE orders
                SET payment_status = 'SUCCEEDED'
                WHERE id = :id
                """)
                .param("id", fixture.orderId())
                .update();
    }

    private void makeReady(Fixture fixture) throws Exception {

        markPaid(fixture);

        transition(
                fixture,
                fixture.restaurantToken(),
                "ACCEPTED"
        ).andExpect(status().isOk());

        transition(
                fixture,
                fixture.restaurantToken(),
                "READY"
        ).andExpect(status().isOk());
    }

    // Test-only fixture until dispatch is implemented.
    private void assignRider(Fixture fixture) {

        jdbc.sql("""
                UPDATE orders
                SET rider_id = :rider
                WHERE id = :orderId
                """)
                .param("rider", fixture.riderId())
                .param("orderId", fixture.orderId())
                .update();

        jdbc.sql("""
                UPDATE riders
                SET active_orders = 1
                WHERE user_id = :rider
                """)
                .param("rider", fixture.riderId())
                .update();

        jdbc.sql("""
                INSERT INTO rider_offers (
                    id, order_id, rider_id, status,
                    expires_at, responded_at
                )
                VALUES (
                    :id, :orderId, :rider,
                    'ACCEPTED',
                    clock_timestamp() + interval '30 seconds',
                    clock_timestamp()
                )
                """)
                .param("id", UUID.randomUUID())
                .param("orderId", fixture.orderId())
                .param("rider", fixture.riderId())
                .update();

        jdbc.sql("""
                UPDATE dispatch_jobs
                SET status = 'DONE'
                WHERE order_id = :orderId
                """)
                .param("orderId", fixture.orderId())
                .update();
    }

    private int activeOrders(Fixture fixture) {

        return jdbc.sql("""
                SELECT active_orders
                FROM riders
                WHERE user_id = :id
                """)
                .param("id", fixture.riderId())
                .query(Integer.class)
                .single();
    }

    @Test
    void unpaidOrderCannotBeAccepted() throws Exception {

        Fixture fixture = createOrder();

        transition(
                fixture,
                fixture.restaurantToken(),
                "ACCEPTED"
        )
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code")
                        .value("PAYMENT_REQUIRED"));
    }

    @Test
    void customerCannotAcceptOrder() throws Exception {

        Fixture fixture = createOrder();
        markPaid(fixture);

        transition(
                fixture,
                fixture.customerToken(),
                "ACCEPTED"
        ).andExpect(status().isForbidden());
    }

    @Test
    void unrelatedRestaurantCannotAcceptOrder() throws Exception {

        Fixture first = createOrder();
        Fixture second = createOrder();
        markPaid(first);

        transition(
                first,
                second.restaurantToken(),
                "ACCEPTED"
        ).andExpect(status().isForbidden());
    }

    @Test
    void cannotSkipAcceptedState() throws Exception {

        Fixture fixture = createOrder();
        markPaid(fixture);

        transition(
                fixture,
                fixture.restaurantToken(),
                "READY"
        ).andExpect(status().isConflict());
    }

    @Test
    void readyCreatesDispatchJob() throws Exception {

        Fixture fixture = createOrder();
        makeReady(fixture);

        String jobStatus = jdbc.sql("""
                SELECT status
                FROM dispatch_jobs
                WHERE order_id = :id
                """)
                .param("id", fixture.orderId())
                .query(String.class)
                .single();

        assertEquals("PENDING", jobStatus);
    }

    @Test
    void concurrentReadyCreatesOnlyOneJob() throws Exception {

        Fixture fixture = createOrder();
        markPaid(fixture);

        transition(
                fixture,
                fixture.restaurantToken(),
                "ACCEPTED"
        ).andExpect(status().isOk());

        CountDownLatch start = new CountDownLatch(1);

        try (var executor =
                     Executors.newVirtualThreadPerTaskExecutor()) {

            var first = executor.submit(() -> {
                start.await();

                return transition(
                        fixture,
                        fixture.restaurantToken(),
                        "READY"
                ).andReturn().getResponse().getStatus();
            });

            var second = executor.submit(() -> {
                start.await();

                return transition(
                        fixture,
                        fixture.restaurantToken(),
                        "READY"
                ).andReturn().getResponse().getStatus();
            });

            start.countDown();

            int a = first.get(10, TimeUnit.SECONDS);
            int b = second.get(10, TimeUnit.SECONDS);

            assertTrue(
                    (a == 200 && b == 409)
                            || (a == 409 && b == 200)
            );
        }

        long jobs = jdbc.sql("""
                SELECT COUNT(*)
                FROM dispatch_jobs
                WHERE order_id = :id
                """)
                .param("id", fixture.orderId())
                .query(Long.class)
                .single();

        assertEquals(1L, jobs);
    }

    @Test
    void customerCanCancelPlacedOrder() throws Exception {

        Fixture fixture = createOrder();

        transition(
                fixture,
                fixture.customerToken(),
                "CANCELLED"
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    void customerCannotCancelReadyOrder() throws Exception {

        Fixture fixture = createOrder();
        makeReady(fixture);

        transition(
                fixture,
                fixture.customerToken(),
                "CANCELLED"
        ).andExpect(status().isConflict());
    }

    @Test
    void restaurantCancellationCancelsDispatchJob()
            throws Exception {

        Fixture fixture = createOrder();
        makeReady(fixture);

        transition(
                fixture,
                fixture.restaurantToken(),
                "CANCELLED"
        ).andExpect(status().isOk());

        String status = jdbc.sql("""
                SELECT status
                FROM dispatch_jobs
                WHERE order_id = :id
                """)
                .param("id", fixture.orderId())
                .query(String.class)
                .single();

        assertEquals("CANCELLED", status);
    }

    @Test
    void assignedRiderCanDeliverAndReleaseCapacity()
            throws Exception {

        Fixture fixture = createOrder();

        makeReady(fixture);
        assignRider(fixture);

        transition(
                fixture,
                fixture.riderToken(),
                "PICKED_UP"
        ).andExpect(status().isOk());

        transition(
                fixture,
                fixture.riderToken(),
                "DELIVERED"
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        assertEquals(0, activeOrders(fixture));

        // Duplicate delivery must not decrement capacity again.
        transition(
                fixture,
                fixture.riderToken(),
                "DELIVERED"
        ).andExpect(status().isConflict());

        assertEquals(0, activeOrders(fixture));
    }

    @Test
    void cancellingAssignedOrderReleasesCapacity()
            throws Exception {

        Fixture fixture = createOrder();

        makeReady(fixture);
        assignRider(fixture);

        transition(
                fixture,
                fixture.restaurantToken(),
                "CANCELLED"
        ).andExpect(status().isOk());

        assertEquals(0, activeOrders(fixture));
    }

    @Test
    void cannotCancelAfterPickup() throws Exception {

        Fixture fixture = createOrder();

        makeReady(fixture);
        assignRider(fixture);

        transition(
                fixture,
                fixture.riderToken(),
                "PICKED_UP"
        ).andExpect(status().isOk());

        transition(
                fixture,
                fixture.restaurantToken(),
                "CANCELLED"
        ).andExpect(status().isConflict());

        assertEquals(1, activeOrders(fixture));
    }
}