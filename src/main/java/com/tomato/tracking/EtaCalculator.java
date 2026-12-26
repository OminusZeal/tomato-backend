package com.tomato.tracking;

import com.tomato.order.OrderResponse;
import com.tomato.rider.RiderLocationService.RiderLocation;

public final class EtaCalculator {

    private static final double EARTH_RADIUS_METERS = 6371000;

    private static final double ROAD_DISTANCE_FACTOR = 1.3;

    private static final double SPEED_METERS_PER_SECOND =
            20.0 / 3.6;

    private static final long PICKUP_SECONDS = 60;

    private EtaCalculator() {}

    public static Long estimate(
            OrderResponse order,
            RiderLocation location
    ) {

        if ("DELIVERED".equals(order.status())) {
            return 0L;
        }

        if (location == null || !location.online()) {
            return null;
        }

        double distance;
        long extraSeconds = 0;

        switch (order.status()) {

            case "READY" -> {

                double toRestaurant = distanceMeters(
                        location.lat(),
                        location.lng(),
                        order.pickupLat(),
                        order.pickupLng()
                );

                double toCustomer = distanceMeters(
                        order.pickupLat(),
                        order.pickupLng(),
                        order.dropoffLat(),
                        order.dropoffLng()
                );

                distance = toRestaurant + toCustomer;
                extraSeconds = PICKUP_SECONDS;
            }

            case "PICKED_UP" -> {

                distance = distanceMeters(
                        location.lat(),
                        location.lng(),
                        order.dropoffLat(),
                        order.dropoffLng()
                );
            }

            default -> {
                return null;
            }
        }

        double roadDistance =
                distance * ROAD_DISTANCE_FACTOR;

        return (long) Math.ceil(
                roadDistance / SPEED_METERS_PER_SECOND
        ) + extraSeconds;
    }

    public static double distanceMeters(
            double lat1,
            double lng1,
            double lat2,
            double lng2
    ) {

        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);

        double a =
                Math.pow(Math.sin(dLat / 2), 2)
                        + Math.cos(Math.toRadians(lat1))
                        * Math.cos(Math.toRadians(lat2))
                        * Math.pow(Math.sin(dLng / 2), 2);

        a = Math.max(0, Math.min(1, a));

        double c = 2 * Math.atan2(
                Math.sqrt(a),
                Math.sqrt(1 - a)
        );

        return EARTH_RADIUS_METERS * c;
    }
}