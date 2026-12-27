package com.tomato.support;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static com.tomato.support.SupportDtos.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DelayClassifierTest {

    private final DelayClassifier classifier =
            new DelayClassifier(5, 15, 2, 30);

    private final Instant now = Instant.now();

    @Test
    void detectsPendingPayment() {

        OrderTiming order = new OrderTiming(
                UUID.randomUUID(),
                "PLACED",
                "PENDING",
                null,
                now.minus(10, ChronoUnit.MINUTES),
                null,
                null,
                null
        );

        assertEquals(
                DelayReason.PAYMENT_PENDING,
                classifier.classify(order, now)
        );
    }

    @Test
    void detectsSlowRestaurant() {

        OrderTiming order = new OrderTiming(
                UUID.randomUUID(),
                "ACCEPTED",
                "SUCCEEDED",
                null,
                now.minus(25, ChronoUnit.MINUTES),
                now.minus(20, ChronoUnit.MINUTES),
                null,
                null
        );

        assertEquals(
                DelayReason.RESTAURANT_SLOW,
                classifier.classify(order, now)
        );
    }

    @Test
    void detectsMissingRider() {

        OrderTiming order = new OrderTiming(
                UUID.randomUUID(),
                "READY",
                "SUCCEEDED",
                null,
                now.minus(25, ChronoUnit.MINUTES),
                now.minus(20, ChronoUnit.MINUTES),
                now.minus(5, ChronoUnit.MINUTES),
                null
        );

        assertEquals(
                DelayReason.NO_RIDER_FOUND,
                classifier.classify(order, now)
        );
    }

    @Test
    void detectsSlowRider() {

        OrderTiming order = new OrderTiming(
                UUID.randomUUID(),
                "PICKED_UP",
                "SUCCEEDED",
                UUID.randomUUID(),
                now.minus(60, ChronoUnit.MINUTES),
                now.minus(55, ChronoUnit.MINUTES),
                now.minus(45, ChronoUnit.MINUTES),
                now.minus(40, ChronoUnit.MINUTES)
        );

        assertEquals(
                DelayReason.RIDER_SLOW,
                classifier.classify(order, now)
        );
    }

    @Test
    void deliveredOrderHasNoActiveDelay() {

        OrderTiming order = new OrderTiming(
                UUID.randomUUID(),
                "DELIVERED",
                "SUCCEEDED",
                UUID.randomUUID(),
                now.minus(90, ChronoUnit.MINUTES),
                null,
                null,
                null
        );

        assertEquals(
                DelayReason.NONE,
                classifier.classify(order, now)
        );
    }

    @Test
    void missingTimestampProducesUnknown() {

        OrderTiming order = new OrderTiming(
                UUID.randomUUID(),
                "ACCEPTED",
                "SUCCEEDED",
                null,
                now,
                null,
                null,
                null
        );

        assertEquals(
                DelayReason.UNKNOWN,
                classifier.classify(order, now)
        );
    }
}