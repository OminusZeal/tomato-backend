package com.tomato.tracking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.eval.enabled=true",
                "app.dispatch.enabled=false",
                "app.tracking.poll-interval-ms=200",
                "app.tracking.heartbeat-interval-ms=500",
                "spring.datasource.url=jdbc:postgresql://localhost:5432/tomato_test",
                "spring.data.redis.database=15"
        }
)
@AutoConfigureMockMvc
class TrackingIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private StringRedisTemplate redis;

    private final HttpClient client =
            HttpClient.newHttpClient();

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
            String otherCustomerToken,
            String riderToken
    ) {}

    private Fixture createOrder(boolean assign)
            throws Exception {

        String response = mvc.perform(
                        post("/api/eval/actors")
                                .contentType("application/json")
                                .content("""
                                {
                                  "riders": 1,
                                  "restaurants": 1,
                                  "customers": 2,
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

        JsonNode actors = mapper.readTree(response);

        JsonNode customer =
                actors.get("customers").get(0);

        JsonNode otherCustomer =
                actors.get("customers").get(1);

        JsonNode restaurant =
                actors.get("restaurants").get(0);

        JsonNode rider =
                actors.get("riders").get(0);

        String customerToken =
                customer.get("token").asText();

        String restaurantToken =
                restaurant.get("token").asText();

        UUID riderId = UUID.fromString(
                rider.get("id").asText()
        );

        String orderResponse = mvc.perform(
                        post("/api/orders")
                                .header(
                                        "Authorization",
                                        "Bearer " + customerToken
                                )
                                .header(
                                        "Idempotency-Key",
                                        UUID.randomUUID().toString()
                                )
                                .contentType("application/json")
                                .content("""
                                {
                                  "restaurant_id": "%s",
                                  "total": 300,
                                  "pickup_lat": 13.08,
                                  "pickup_lng": 80.27,
                                  "dropoff_lat": 13.10,
                                  "dropoff_lng": 80.29,
                                  "items": []
                                }
                                """.formatted(
                                        restaurant.get("id").asText()
                                ))
                )
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();

        UUID orderId = UUID.fromString(
                mapper.readTree(orderResponse)
                        .get("id").asText()
        );

        // Payment processing has its own integration tests.
        jdbc.sql("""
                UPDATE orders
                SET payment_status = 'SUCCEEDED'
                WHERE id = :id
                """)
                .param("id", orderId)
                .update();

        transition(orderId, restaurantToken, "ACCEPTED");
        transition(orderId, restaurantToken, "READY");

        if (assign) {

            // Test-only assignment fixture.
            // The real dispatcher is tested separately.
            jdbc.sql("""
                    UPDATE orders
                    SET rider_id = :riderId
                    WHERE id = :orderId
                    """)
                    .param("riderId", riderId)
                    .param("orderId", orderId)
                    .update();

            jdbc.sql("""
                    UPDATE riders
                    SET active_orders = 1
                    WHERE user_id = :id
                    """)
                    .param("id", riderId)
                    .update();

            jdbc.sql("""
                    UPDATE dispatch_jobs
                    SET status = 'DONE'
                    WHERE order_id = :id
                    """)
                    .param("id", orderId)
                    .update();
        }

        Fixture fixture = new Fixture(
                orderId,
                riderId,
                customerToken,
                otherCustomer.get("token").asText(),
                rider.get("token").asText()
        );

        ping(fixture, 13.08, 80.27);

        return fixture;
    }

    private void transition(
            UUID orderId,
            String token,
            String target
    ) throws Exception {

        mvc.perform(
                post("/api/orders/{id}/status", orderId)
                        .header(
                                "Authorization",
                                "Bearer " + token
                        )
                        .contentType("application/json")
                        .content("""
                                {"status":"%s"}
                                """.formatted(target))
        ).andExpect(status().isOk());
    }

    private void ping(
            Fixture fixture,
            double lat,
            double lng
    ) throws Exception {

        String body = mapper.writeValueAsString(
                java.util.Map.of("lat", lat, "lng", lng)
        );

        mvc.perform(
                post(
                        "/api/riders/{id}/location",
                        fixture.riderId()
                )
                        .header(
                                "Authorization",
                                "Bearer " + fixture.riderToken()
                        )
                        .contentType("application/json")
                        .content(body)
        ).andExpect(status().isOk());
    }

    private HttpRequest request(
            UUID orderId,
            String token
    ) {

        var builder = HttpRequest.newBuilder()
                .uri(URI.create(
                        "http://localhost:" + port
                                + "/api/orders/" + orderId
                                + "/track"
                ))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "text/event-stream")
                .GET();

        if (token != null) {

            builder.header(
                    "Authorization",
                    "Bearer " + token
            );
        }

        return builder.build();
    }

    private HttpResponse<InputStream> connect(
            Fixture fixture
    ) throws Exception {

        return client.send(
                request(
                        fixture.orderId(),
                        fixture.customerToken()
                ),
                HttpResponse.BodyHandlers.ofInputStream()
        );
    }

    private BufferedReader reader(InputStream stream) {

        return new BufferedReader(
                new InputStreamReader(
                        stream,
                        StandardCharsets.UTF_8
                )
        );
    }

    private JsonNode awaitEvent(
            BufferedReader reader,
            Predicate<JsonNode> condition
    ) throws Exception {

        var executor =
                Executors.newVirtualThreadPerTaskExecutor();

        try {

            var future = executor.submit(() -> {

                String line;

                while ((line = reader.readLine()) != null) {

                    if (line.startsWith("data:")) {

                        JsonNode event = mapper.readTree(
                                line.substring(5).trim()
                        );

                        if (condition.test(event)) {
                            return event;
                        }
                    }
                }

                throw new EOFException(
                        "Stream ended before expected event"
                );
            });

            return future.get(10, TimeUnit.SECONDS);

        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void initialSnapshotAndLiveUpdates()
            throws Exception {

        Fixture fixture = createOrder(true);

        var response = connect(fixture);

        try (var stream = response.body()) {

            assertEquals(200, response.statusCode());

            assertTrue(
                    response.headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .startsWith("text/event-stream")
            );

            assertEquals(
                    "no",
                    response.headers()
                            .firstValue("X-Accel-Buffering")
                            .orElse("")
            );

            BufferedReader reader = reader(stream);

            JsonNode initial = awaitEvent(
                    reader,
                    event -> true
            );

            assertEquals(
                    "READY",
                    initial.path("status").asText()
            );

            assertEquals(
                    fixture.riderId().toString(),
                    initial.path("rider_id").asText()
            );

            long initialEta =
                    initial.path("eta_seconds").asLong();

            assertTrue(initialEta > 0);

            transition(
                    fixture.orderId(),
                    fixture.riderToken(),
                    "PICKED_UP"
            );

            ping(fixture, 13.0998, 80.2898);

            JsonNode updated = awaitEvent(
                    reader,
                    event ->
                            "PICKED_UP".equals(
                                    event.path("status").asText()
                            )
                                    && Math.abs(
                                    event.path("rider_location")
                                            .path("lat").asDouble()
                                            - 13.0998
                            ) < 0.000001
            );

            assertFalse(updated.path("eta_seconds").isNull());

            assertTrue(
                    updated.path("eta_seconds").asLong()
                            < initialEta
            );

            transition(
                    fixture.orderId(),
                    fixture.riderToken(),
                    "DELIVERED"
            );

            JsonNode delivered = awaitEvent(
                    reader,
                    event -> "DELIVERED".equals(
                            event.path("status").asText()
                    )
            );

            assertEquals(
                    0,
                    delivered.path("eta_seconds").asLong()
            );

            assertTrue(
                    delivered.path("rider_location").isNull()
            );
        }
    }

    @Test
    void trackingRequiresAuthenticationAndOwnership()
            throws Exception {

        Fixture fixture = createOrder(true);

        var anonymous = client.send(
                request(fixture.orderId(), null),
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(401, anonymous.statusCode());

        var unauthorized = client.send(
                request(
                        fixture.orderId(),
                        fixture.otherCustomerToken()
                ),
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(403, unauthorized.statusCode());

        assertEquals(
                "FORBIDDEN",
                mapper.readTree(unauthorized.body())
                        .path("code").asText()
        );
    }

    @Test
    void unassignedOrderHasNoEta()
            throws Exception {

        Fixture fixture = createOrder(false);

        var response = connect(fixture);

        try (var stream = response.body()) {

            assertEquals(200, response.statusCode());

            JsonNode snapshot = awaitEvent(
                    reader(stream),
                    event -> true
            );

            assertTrue(snapshot.path("rider_id").isNull());
            assertTrue(snapshot.path("rider_location").isNull());
            assertTrue(snapshot.path("eta_seconds").isNull());
        }
    }

    @Test
    void offlineRiderKeepsLastLocationButLosesEta()
            throws Exception {

        Fixture fixture = createOrder(true);

        var response = connect(fixture);

        try (var stream = response.body()) {

            assertEquals(200, response.statusCode());

            BufferedReader reader = reader(stream);

            JsonNode initial = awaitEvent(
                    reader,
                    event -> true
            );

            assertTrue(
                    initial.path("rider_location")
                            .path("online").asBoolean()
            );

            // Simulate the online TTL expiring.
            redis.delete("rider:online:" + fixture.riderId());

            JsonNode offline = awaitEvent(
                    reader,
                    event -> !event.path("rider_location")
                            .path("online").asBoolean()
            );

            assertEquals(
                    13.08,
                    offline.path("rider_location")
                            .path("lat").asDouble(),
                    0.000001
            );

            assertTrue(
                    offline.path("eta_seconds").isNull()
            );
        }
    }
}