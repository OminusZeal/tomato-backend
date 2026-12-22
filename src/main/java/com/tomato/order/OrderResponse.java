package com.tomato.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record OrderResponse(

        UUID id,
        String status,
        BigDecimal total,

        @JsonProperty("customer_id")
        UUID customerId,

        @JsonProperty("restaurant_id")
        UUID restaurantId,

        @JsonProperty("rider_id")
        UUID riderId,

        @JsonProperty("payment_status")
        String paymentStatus,

        @JsonProperty("pickup_lat")
        double pickupLat,

        @JsonProperty("pickup_lng")
        double pickupLng,

        @JsonProperty("dropoff_lat")
        double dropoffLat,

        @JsonProperty("dropoff_lng")
        double dropoffLng,

        JsonNode items,

        @JsonProperty("placed_at")
        Instant placedAt,

        @JsonProperty("updated_at")
        Instant updatedAt

) {}