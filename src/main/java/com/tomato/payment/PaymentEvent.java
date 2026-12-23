package com.tomato.payment;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.util.UUID;

public record PaymentEvent(
        String id,
        String type,
        PaymentData data
) {

    public record PaymentData(
            @JsonProperty("order_id")
            UUID orderId,

            BigDecimal amount
    ) {}
}