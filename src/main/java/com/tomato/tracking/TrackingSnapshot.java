package com.tomato.tracking;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.UUID;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record TrackingSnapshot(

        @JsonProperty("order_id")
        UUID orderId,

        String status,

        @JsonProperty("payment_status")
        String paymentStatus,

        @JsonProperty("rider_id")
        UUID riderId,

        @JsonProperty("rider_location")
        Location riderLocation,

        @JsonProperty("eta_seconds")
        Long etaSeconds

) {

    public record Location(
            double lat,
            double lng,
            long timestamp,
            boolean online
    ) {}
}