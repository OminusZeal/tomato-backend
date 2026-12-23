package com.tomato.payment;

import com.tomato.common.ApiException;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentWebhookService {

    private final JdbcClient jdbc;

    public PaymentWebhookService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Map<String, String> process(PaymentEvent event) {

        // Validate the event envelope.
        if (event == null
                || event.id() == null
                || event.id().isBlank()
                || event.id().length() > 255
                || event.type() == null
                || event.type().isBlank()) {

            throw badRequest("Invalid payment event");
        }

        // Only successful payments affect orders.
        if (!"payment.succeeded".equals(event.type())) {
            return Map.of("status", "ignored");
        }

        if (event.data() == null
                || event.data().orderId() == null
                || event.data().amount() == null) {

            throw badRequest("Missing payment data");
        }

        UUID orderId = event.data().orderId();
        BigDecimal amount = event.data().amount();

        // 1. Lock the order row.
        BigDecimal orderTotal = jdbc.sql("""
                SELECT total
                FROM orders
                WHERE id = :id
                FOR UPDATE
                """)
                .param("id", orderId)
                .query(BigDecimal.class)
                .optional()
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "ORDER_NOT_FOUND",
                        "Order not found"
                ));

        // 2. Verify that the paid amount is correct.
        if (amount.compareTo(orderTotal) != 0) {

            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "AMOUNT_MISMATCH",
                    "Payment amount does not match order total"
            );
        }

        // 3. Record the event ID exactly once.
        int inserted = jdbc.sql("""
                INSERT INTO processed_webhooks (
                    event_id,
                    event_type,
                    order_id
                )
                VALUES (
                    :eventId,
                    :eventType,
                    :orderId
                )
                ON CONFLICT (event_id)
                DO NOTHING
                """)
                .param("eventId", event.id())
                .param("eventType", event.type())
                .param("orderId", orderId)
                .update();

        // 4. If the event already exists, stop.
        if (inserted == 0) {
            return Map.of("status", "duplicate");
        }

        // 5. Mark the order as paid.
        jdbc.sql("""
                UPDATE orders
                SET payment_status = 'SUCCEEDED',
                    updated_at = clock_timestamp()
                WHERE id = :id
                  AND payment_status <> 'SUCCEEDED'
                """)
                .param("id", orderId)
                .update();

        return Map.of("status", "processed");
    }

    private ApiException badRequest(String message) {

        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "BAD_REQUEST",
                message
        );
    }
}