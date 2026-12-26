package com.tomato.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.ApiException;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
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
class PaymentWebhookIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper mapper;

    @Autowired
    JdbcClient jdbc;

    private String customerToken;
    private String restaurantId;

    private static final String JWT_SECRET =
            UUID.randomUUID() + "-" + UUID.randomUUID();

    private static final String WEBHOOK_SECRET =
            UUID.randomUUID() + "-" + UUID.randomUUID();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("app.jwt.secret", () -> JWT_SECRET);

        registry.add(
                "app.payment.webhook-secret",
                () -> WEBHOOK_SECRET
        );
    }

    @BeforeAll
    void createActors() throws Exception {

        var result = mvc.perform(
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
                                        """))
                .andExpect(status().isOk())
                .andReturn();

        var actors = mapper.readTree(
                result.getResponse().getContentAsString()
        );

        customerToken = actors.path("customers")
                .get(0).path("token").asText();

        restaurantId = actors.path("restaurants")
                .get(0).path("id").asText();
    }

    private UUID newOrder() throws Exception {

        String body = """
                {
                    "restaurant_id": "%s",
                    "total": 300,
                    "dropoff_lat": 13.085,
                    "dropoff_lng": 80.275,
                    "items": []
                }
                """.formatted(restaurantId);

        var result = mvc.perform(
                        post("/api/orders")
                                .header("Authorization",
                                        "Bearer " + customerToken)
                                .header("Idempotency-Key",
                                        UUID.randomUUID().toString())
                                .contentType("application/json")
                                .content(body))
                .andExpect(status().isCreated())
                .andReturn();

        return UUID.fromString(
                mapper.readTree(
                        result.getResponse().getContentAsString()
                ).path("id").asText()
        );
    }

    private String payload(
            String eventId,
            UUID orderId,
            int amount,
            String type
    ) {
        return """
                {
                    "id": "%s",
                    "type": "%s",
                    "data": {
                        "order_id": "%s",
                        "amount": %d
                    }
                }
                """.formatted(eventId, type, orderId, amount);
    }

    private String sign(String body, long timestamp)
            throws Exception {

        Mac mac = Mac.getInstance("HmacSHA256");

        mac.init(new SecretKeySpec(
                WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8),
                "HmacSHA256"
        ));

        byte[] digest = mac.doFinal(
                (timestamp + "." + body)
                        .getBytes(StandardCharsets.UTF_8)
        );

        return "t=" + timestamp + ",v1="
                + HexFormat.of().formatHex(digest);
    }

    private String sign(String body) throws Exception {
        return sign(body, Instant.now().getEpochSecond());
    }

    private ResultActions send(String body, String signature)
            throws Exception {

        var request = post("/api/payments/webhook")
                .contentType("application/json")
                .content(body.getBytes(StandardCharsets.UTF_8));

        if (signature != null) {
            request.header("X-Signature", signature);
        }

        return mvc.perform(request);
    }

    private String paymentStatus(UUID orderId) {

        return jdbc.sql("""
                SELECT payment_status
                FROM orders
                WHERE id = :id
                """)
                .param("id", orderId)
                .query(String.class)
                .single();
    }

    private long eventCount(String eventId) {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM processed_webhooks
                WHERE event_id = :id
                """)
                .param("id", eventId)
                .query(Long.class)
                .single();
    }

    @Test
    void validPaymentAndDuplicateRetry() throws Exception {

        UUID orderId = newOrder();
        String eventId = UUID.randomUUID().toString();

        String body = payload(
                eventId, orderId, 300, "payment.succeeded"
        );

        String signature = sign(body);

        send(body, signature)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        send(body, signature)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("duplicate"));

        assertThat(paymentStatus(orderId))
                .isEqualTo("SUCCEEDED");

        assertThat(eventCount(eventId)).isEqualTo(1);
    }

    @Test
    void forgedMissingAndTamperedSignaturesRejected()
            throws Exception {

        UUID orderId = newOrder();
        String eventId = UUID.randomUUID().toString();

        String body = payload(
                eventId, orderId, 300, "payment.succeeded"
        );

        send(body, null)
                .andExpect(status().isUnauthorized());

        send(body, "t=" + Instant.now().getEpochSecond()
                + ",v1=" + "0".repeat(64))
                .andExpect(status().isUnauthorized());

        String signature = sign(body);

        String tamperedBody = body.replace(
                "\"amount\": 300",
                "\"amount\": 500"
        );

        send(tamperedBody, signature)
                .andExpect(status().isUnauthorized());

        assertThat(paymentStatus(orderId))
                .isEqualTo("PENDING");

        assertThat(eventCount(eventId)).isZero();
    }

    @Test
    void staleAndFutureTimestampsRejected() throws Exception {

        UUID orderId = newOrder();
        String eventId = UUID.randomUUID().toString();

        String body = payload(
                eventId, orderId, 300, "payment.succeeded"
        );

        long now = Instant.now().getEpochSecond();

        send(body, sign(body, now - 600))
                .andExpect(status().isUnauthorized());

        send(body, sign(body, now + 600))
                .andExpect(status().isUnauthorized());

        assertThat(paymentStatus(orderId))
                .isEqualTo("PENDING");

        assertThat(eventCount(eventId)).isZero();
    }

    @Test
    void incorrectAmountRejected() throws Exception {

        UUID orderId = newOrder();
        String eventId = UUID.randomUUID().toString();

        String body = payload(
                eventId, orderId, 100, "payment.succeeded"
        );

        send(body, sign(body))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(
                        jsonPath("$.code").value("AMOUNT_MISMATCH")
                );

        assertThat(paymentStatus(orderId))
                .isEqualTo("PENDING");

        assertThat(eventCount(eventId)).isZero();
    }

    @Test
    void unknownOrderRejected() throws Exception {

        String body = payload(
                UUID.randomUUID().toString(),
                UUID.randomUUID(),
                300,
                "payment.succeeded"
        );

        send(body, sign(body))
                .andExpect(status().isNotFound());
    }

    @Test
    void unrelatedEventDoesNotMarkOrderPaid()
            throws Exception {

        UUID orderId = newOrder();
        String eventId = UUID.randomUUID().toString();

        String body = payload(
                eventId, orderId, 300, "payment.failed"
        );

        send(body, sign(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ignored"));

        assertThat(paymentStatus(orderId))
                .isEqualTo("PENDING");
    }

    @Test
    void signatureIsVerifiedBeforeJsonParsing()
            throws Exception {

        String invalidJson = "{broken-json";

        send(invalidJson, null)
                .andExpect(status().isUnauthorized());

        send(invalidJson, sign(invalidJson))
                .andExpect(status().isBadRequest());
    }

    @Test
    void missingSecretFailsClosed() throws Exception {

        String body = "{}";
        String signature = sign(body);

        var verifier = new PaymentWebhookVerifier("");

        assertThatThrownBy(() -> verifier.verify(
                signature,
                body.getBytes(StandardCharsets.UTF_8)
        )).isInstanceOfSatisfying(
                ApiException.class,
                ex -> assertThat(ex.getStatus())
                        .isEqualTo(HttpStatus.UNAUTHORIZED)
        );
    }

    @Test
    void concurrentWebhooksProcessedExactlyOnce()
            throws Exception {

        UUID orderId = newOrder();
        String eventId = UUID.randomUUID().toString();

        String body = payload(
                eventId, orderId, 300, "payment.succeeded"
        );

        String signature = sign(body);

        CountDownLatch start = new CountDownLatch(1);

        int processed = 0;
        int duplicate = 0;

        try (ExecutorService executor =
                     Executors.newVirtualThreadPerTaskExecutor()) {

            List<Future<String>> futures = new ArrayList<>();

            for (int i = 0; i < 10; i++) {

                futures.add(executor.submit(() -> {

                    start.await();

                    var result = send(body, signature)
                            .andExpect(status().isOk())
                            .andReturn();

                    return mapper.readTree(
                            result.getResponse()
                                    .getContentAsString()
                    ).path("status").asText();
                }));
            }

            start.countDown();

            for (var future : futures) {

                String status = future.get(
                        30, TimeUnit.SECONDS
                );

                if ("processed".equals(status)) {
                    processed++;
                } else if ("duplicate".equals(status)) {
                    duplicate++;
                } else {
                    fail("Unexpected webhook status: " + status);
                }
            }
        }

        assertThat(processed).isEqualTo(1);
        assertThat(duplicate).isEqualTo(9);
        assertThat(eventCount(eventId)).isEqualTo(1);

        assertThat(paymentStatus(orderId))
                .isEqualTo("SUCCEEDED");
    }
}