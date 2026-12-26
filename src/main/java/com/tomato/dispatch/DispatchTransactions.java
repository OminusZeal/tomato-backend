package com.tomato.dispatch;

import com.tomato.rider.RiderLocationService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Service
public class DispatchTransactions {

    private final JdbcClient jdbc;
    private final DispatchQueue queue;
    private final int offerExpirySeconds;

    public DispatchTransactions(
            JdbcClient jdbc,
            DispatchQueue queue,
            @Value("${app.dispatch.offer-expiry-seconds:30}")
            int offerExpirySeconds
    ) {
        if (offerExpirySeconds <= 0) {
            throw new IllegalArgumentException(
                    "Offer expiry must be positive"
            );
        }

        this.jdbc = jdbc;
        this.queue = queue;
        this.offerExpirySeconds = offerExpirySeconds;
    }

    public record Pickup(double lat, double lng) {}

    private record LockedOrder(
            String status,
            UUID riderId,
            double lat,
            double lng
    ) {}

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Pickup> prepare(DispatchQueue.Lease lease) {

        LockedOrder order = lockOrder(lease.orderId());

        queue.requireLease(lease);

        if (!needsRider(order)) {
            queue.finish(lease);
            return Optional.empty();
        }

        expirePendingOffers(lease.orderId());

        var liveOffer = liveOfferExpiry(lease.orderId());

        if (liveOffer.isPresent()) {

            queue.park(
                    lease,
                    liveOffer.get().plusSeconds(1)
            );

            return Optional.empty();
        }

        return Optional.of(
                new Pickup(order.lat(), order.lng())
        );
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean tryOffer(
            DispatchQueue.Lease lease,
            RiderLocationService.NearbyRider candidate
    ) {
        // Lock 1: order
        LockedOrder order = lockOrder(lease.orderId());

        queue.requireLease(lease);

        if (!needsRider(order)) {
            queue.finish(lease);
            return true;
        }

        // Check before attempting another rider.
        var liveOffer = liveOfferExpiry(lease.orderId());

        if (liveOffer.isPresent()) {

            queue.park(
                    lease,
                    liveOffer.get().plusSeconds(1)
            );

            return true;
        }

        UUID riderId = candidate.riderId();

        // Lock 2: only ONE rider.
        var lockedRider = jdbc.sql("""
                SELECT user_id
                FROM riders
                WHERE user_id = :id
                FOR UPDATE SKIP LOCKED
                """)
                .param("id", riderId)
                .query(UUID.class)
                .optional();

        if (lockedRider.isEmpty()) {
            return false;
        }

        // Check capacity AFTER acquiring the rider lock.
        boolean available = jdbc.sql("""
                SELECT (
                    r.active_orders + (
                        SELECT COUNT(*)
                        FROM rider_offers ro
                        WHERE ro.rider_id = r.user_id
                          AND ro.status = 'PENDING'
                          AND ro.expires_at > clock_timestamp()
                    )
                ) < r.capacity
                FROM riders r
                WHERE r.user_id = :id
                """)
                .param("id", riderId)
                .query(Boolean.class)
                .single();

        if (!available) {
            return false;
        }

        // Lock order -> rider -> offers.
        expirePendingOffers(lease.orderId());

        // Create offer; unique indexes are the final safeguard.
        var expiry = jdbc.sql("""
                INSERT INTO rider_offers (
                    id,
                    order_id,
                    rider_id,
                    status,
                    distance_meters,
                    expires_at
                )
                VALUES (
                    :offerId,
                    :orderId,
                    :riderId,
                    'PENDING',
                    :distance,
                    clock_timestamp()
                        + (:seconds * interval '1 second')
                )
                ON CONFLICT DO NOTHING
                RETURNING expires_at
                """)
                .param("offerId", UUID.randomUUID())
                .param("orderId", lease.orderId())
                .param("riderId", riderId)
                .param("distance", candidate.distanceMeters())
                .param("seconds", offerExpirySeconds)
                .query((rs, rowNum) ->
                        rs.getObject(
                                "expires_at",
                                OffsetDateTime.class
                        )
                )
                .optional();

        if (expiry.isEmpty()) {

            queue.retry(lease, "OFFER_CONFLICT");
            return true;
        }

        // Same transaction as the offer insertion.
        queue.park(
                lease,
                expiry.get().plusSeconds(1)
        );

        return true;
    }

    private LockedOrder lockOrder(UUID orderId) {

        return jdbc.sql("""
                SELECT status, rider_id,
                       pickup_lat, pickup_lng
                FROM orders
                WHERE id = :id
                FOR UPDATE
                """)
                .param("id", orderId)
                .query((rs, rowNum) -> new LockedOrder(
                        rs.getString("status"),
                        rs.getObject("rider_id", UUID.class),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng")
                ))
                .single();
    }

    private boolean needsRider(LockedOrder order) {

        return "READY".equals(order.status())
                && order.riderId() == null;
    }

    private void expirePendingOffers(UUID orderId) {

        jdbc.sql("""
                UPDATE rider_offers
                SET status = 'EXPIRED',
                    responded_at = clock_timestamp()
                WHERE order_id = :id
                  AND status = 'PENDING'
                  AND expires_at <= clock_timestamp()
                """)
                .param("id", orderId)
                .update();
    }

    private Optional<OffsetDateTime> liveOfferExpiry(
            UUID orderId
    ) {
        return jdbc.sql("""
                SELECT expires_at
                FROM rider_offers
                WHERE order_id = :id
                  AND status = 'PENDING'
                  AND expires_at > clock_timestamp()
                """)
                .param("id", orderId)
                .query((rs, rowNum) ->
                        rs.getObject(
                                "expires_at",
                                OffsetDateTime.class
                        )
                )
                .optional();
    }
}