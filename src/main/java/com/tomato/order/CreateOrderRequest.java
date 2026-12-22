package com.tomato.order;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.util.UUID;

public record CreateOrderRequest(

        @NotNull
        @JsonProperty("restaurant_id")
        @JsonAlias("restaurantId")
        UUID restaurantId,

        @NotNull
        BigDecimal total,

        JsonNode items,

        @JsonProperty("pickup_lat")
        @JsonAlias({"pickupLat", "restaurant_lat"})
        Double pickupLat,

        @JsonProperty("pickup_lng")
        @JsonAlias({"pickupLng", "restaurant_lng"})
        Double pickupLng,

        @JsonProperty("dropoff_lat")
        @JsonAlias({"dropoffLat", "delivery_lat",
                "deliveryLat", "customer_lat"})
        Double dropoffLat,

        @JsonProperty("dropoff_lng")
        @JsonAlias({"dropoffLng", "delivery_lng",
                "deliveryLng", "customer_lng"})
        Double dropoffLng,

        Coordinates pickup,

        @JsonAlias({"delivery", "delivery_location",
                "dropoff_location", "deliveryLocation"})
        Coordinates dropoff

) {
    public record Coordinates(
            @JsonAlias("latitude") Double lat,
            @JsonAlias("longitude") Double lng
    ) {}
}