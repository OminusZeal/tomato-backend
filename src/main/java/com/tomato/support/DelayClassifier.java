package com.tomato.support;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

import com.tomato.support.SupportDtos.DelayReason;
import com.tomato.support.SupportDtos.OrderTiming;

@Component
public class DelayClassifier {

    private final long paymentMinutes;
    private final long restaurantMinutes;
    private final long dispatchMinutes;
    private final long riderMinutes;

    public DelayClassifier(
            @Value("${app.support.delay.payment-minutes:5}")
            long paymentMinutes,

            @Value("${app.support.delay.restaurant-minutes:15}")
            long restaurantMinutes,

            @Value("${app.support.delay.dispatch-minutes:2}")
            long dispatchMinutes,

            @Value("${app.support.delay.rider-minutes:30}")
            long riderMinutes
    ) {
        this.paymentMinutes = paymentMinutes;
        this.restaurantMinutes = restaurantMinutes;
        this.dispatchMinutes = dispatchMinutes;
        this.riderMinutes = riderMinutes;
    }

    public DelayReason classify(
            OrderTiming order,
            Instant now
    ) {

        if ("DELIVERED".equals(order.status())
                || "CANCELLED".equals(order.status())) {

            return DelayReason.NONE;
        }

        if ("PENDING".equals(order.paymentStatus())) {

            return evaluate(
                    order.placedAt(),
                    now,
                    paymentMinutes,
                    DelayReason.PAYMENT_PENDING
            );
        }

        if (!"SUCCEEDED".equals(order.paymentStatus())) {
            return DelayReason.UNKNOWN;
        }

        return switch (order.status()) {

            case "ACCEPTED" -> evaluate(
                    order.acceptedAt(),
                    now,
                    restaurantMinutes,
                    DelayReason.RESTAURANT_SLOW
            );

            case "READY" -> order.riderId() == null

                    ? evaluate(
                    order.readyAt(),
                    now,
                    dispatchMinutes,
                    DelayReason.NO_RIDER_FOUND
            )

                    : DelayReason.UNKNOWN;

            case "PICKED_UP" -> evaluate(
                    order.pickedUpAt(),
                    now,
                    riderMinutes,
                    DelayReason.RIDER_SLOW
            );

            default -> DelayReason.UNKNOWN;
        };
    }

    private DelayReason evaluate(
            Instant start,
            Instant now,
            long thresholdMinutes,
            DelayReason reason
    ) {

        if (start == null || start.isAfter(now)) {
            return DelayReason.UNKNOWN;
        }

        Duration elapsed = Duration.between(start, now);

        return elapsed.compareTo(
                Duration.ofMinutes(thresholdMinutes)
        ) >= 0

                ? reason
                : DelayReason.NONE;
    }
}