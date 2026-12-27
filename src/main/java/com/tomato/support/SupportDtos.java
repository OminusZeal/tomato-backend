package com.tomato.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.UUID;

public final class SupportDtos {

    private SupportDtos() {
    }

    public record Request(
            @JsonProperty("order_id")
            @JsonAlias("orderId")
            UUID orderId,

            String question
    ) {
    }

    public record Response(
            @JsonProperty("order_id")
            UUID orderId,

            String answer,
            String status,

            @JsonProperty("payment_status")
            String paymentStatus,

            @JsonProperty("eta_seconds")
            Long etaSeconds,

            @JsonProperty("delay_reason")
            DelayReason delayReason,

            String source
    ) {
    }

    public enum Intent {
        STATUS,
        PAYMENT,
        TRACKING,
        DELAY,
        ALL,
        UNSUPPORTED
    }

    public enum DelayReason {
        PAYMENT_PENDING,
        NO_RIDER_FOUND,
        RESTAURANT_SLOW,
        RIDER_SLOW,
        NONE,
        UNKNOWN
    }

    public record OrderTiming(
            UUID orderId,
            String status,
            String paymentStatus,
            UUID riderId,
            Instant placedAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant pickedUpAt
    ) {
    }

    public record Facts(
            String status,
            String paymentStatus,
            boolean riderAssigned,
            Boolean riderOnline,
            Long etaSeconds,
            DelayReason delayReason
    ) {
    }

    public record DelayView(
            @JsonProperty("order_id")
            UUID orderId,

            String status,

            @JsonProperty("delay_reason")
            DelayReason delayReason
    ) {
    }
}