package com.tomato.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "app.eval.enabled=true",
        "spring.datasource.url=jdbc:postgresql://localhost:5432/tomato_test",
        "spring.data.redis.database=15",
        "app.dispatch.enabled=false"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OrderCreationIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper mapper;

    @Autowired
    JdbcClient jdbc;

    private String customerToken;
    private String customerId;
    private String otherCustomerToken;
    private String restaurantId;
    private String restaurantToken;

    private static final String TEST_SECRET =
            UUID.randomUUID().toString()
                    + UUID.randomUUID();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add(
                "app.jwt.secret",
                () -> TEST_SECRET
        );
    }

    @BeforeAll
    void createActors() throws Exception {

        var response = mvc.perform(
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
                                        """))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode actors = json(response);

        customerId = actors.get("customers")
                .get(0).get("id").asText();

        customerToken = actors.get("customers")
                .get(0).get("token").asText();

        otherCustomerToken = actors.get("customers")
                .get(1).get("token").asText();

        restaurantId = actors.get("restaurants")
                .get(0).get("id").asText();

        restaurantToken = actors.get("restaurants")
                .get(0).get("token").asText();
    }

    private String body(int total) {
        return """
                {
                    "restaurant_id": "%s",
                    "total": %d,
                    "dropoff_lat": 13.085,
                    "dropoff_lng": 80.275,
                    "items": []
                }
                """.formatted(restaurantId, total);
    }

    private MvcResult create(
            String key,
            String body,
            String token
    ) throws Exception {
        return mvc.perform(post("/api/orders")
                        .header(
                                "Authorization",
                                "Bearer " + token
                        )
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content(body))
                .andReturn();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(
                result.getResponse().getContentAsString()
        );
    }

    @Test
    void createsOrder() throws Exception {

        var result = create(
                UUID.randomUUID().toString(),
                body(300),
                customerToken
        );

        assertThat(result.getResponse().getStatus())
                .isEqualTo(201);

        var order = json(result);

        assertThat(order.get("status").asText())
                .isEqualTo("PLACED");

        assertThat(order.get("payment_status").asText())
                .isEqualTo("PENDING");

        assertThat(order.get("total").asInt())
                .isEqualTo(300);

        String id = order.get("id").asText();

        mvc.perform(get("/api/orders/" + id)
                        .header("Authorization",
                                "Bearer " + customerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));

        mvc.perform(get("/api/orders/" + id)
                        .header("Authorization",
                                "Bearer " + restaurantToken))
                .andExpect(status().isOk());
    }

    @Test
    void identicalRetryReturnsSameOrder() throws Exception {

        String key = UUID.randomUUID().toString();

        var first = create(key, body(300), customerToken);

        // Use an equivalent request with camelCase aliases.
        String equivalent = body(300)
                .replace("restaurant_id", "restaurantId")
                .replace("dropoff_lat", "dropoffLat")
                .replace("dropoff_lng", "dropoffLng");

        var second = create(
                key, equivalent, customerToken
        );

        assertThat(first.getResponse().getStatus())
                .isEqualTo(201);

        assertThat(second.getResponse().getStatus())
                .isEqualTo(200);

        assertThat(json(first).get("id").asText())
                .isEqualTo(json(second).get("id").asText());
    }

    @Test
    void differentRequestWithSameKeyReturnsConflict()
            throws Exception {

        String key = UUID.randomUUID().toString();

        var first = create(key, body(300), customerToken);

        assertThat(first.getResponse().getStatus())
                .isEqualTo(201);

        var second = create(key, body(500), customerToken);

        assertThat(second.getResponse().getStatus())
                .isEqualTo(409);
    }

    @Test
    void customerCannotReadAnotherCustomersOrder()
            throws Exception {

        var result = create(
                UUID.randomUUID().toString(),
                body(300),
                customerToken
        );

        String id = json(result).get("id").asText();

        mvc.perform(get("/api/orders/" + id)
                        .header("Authorization",
                                "Bearer " + otherCustomerToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void restaurantCannotCreateCustomerOrder()
            throws Exception {

        var result = create(
                UUID.randomUUID().toString(),
                body(300),
                restaurantToken
        );

        assertThat(result.getResponse().getStatus())
                .isEqualTo(403);
    }

    @Test
    void missingIdempotencyKeyReturnsBadRequest()
            throws Exception {

        mvc.perform(post("/api/orders")
                        .header("Authorization",
                                "Bearer " + customerToken)
                        .contentType("application/json")
                        .content(body(300)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void negativeTotalRejected() throws Exception {

        var result = create(
                UUID.randomUUID().toString(),
                body(-300),
                customerToken
        );

        assertThat(result.getResponse().getStatus())
                .isEqualTo(400);
    }

    @Test
    void concurrentRequestsCreateExactlyOneOrder()
            throws Exception {

        String key = UUID.randomUUID().toString();
        int threads = 30;

        CountDownLatch start = new CountDownLatch(1);

        Set<String> orderIds = new HashSet<>();
        int createdCount = 0;

        try (ExecutorService executor =
                     Executors.newVirtualThreadPerTaskExecutor()) {

            List<Future<MvcResult>> futures =
                    new ArrayList<>();

            for (int i = 0; i < threads; i++) {

                futures.add(executor.submit(() -> {
                    start.await();
                    return create(
                            key,
                            body(300),
                            customerToken
                    );
                }));
            }

            start.countDown();

            for (var future : futures) {

                var result = future.get(
                        30, TimeUnit.SECONDS
                );

                int status = result.getResponse().getStatus();

                assertThat(status).isIn(200, 201);

                if (status == 201) {
                    createdCount++;
                }

                orderIds.add(
                        json(result).get("id").asText()
                );
            }
        }

        assertThat(createdCount).isEqualTo(1);
        assertThat(orderIds).hasSize(1);

        Long rows = jdbc.sql("""
                SELECT COUNT(*)
                FROM orders
                WHERE customer_id = :customerId
                AND idempotency_key = :key
                """)
                .param(
                        "customerId",
                        UUID.fromString(customerId)
                )
                .param("key", key)
                .query(Long.class)
                .single();

        assertThat(rows).isEqualTo(1L);
    }
}