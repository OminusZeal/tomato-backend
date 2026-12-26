package com.tomato.rider;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.common.ApiException;
import com.tomato.order.OrderResponse;
import com.tomato.order.OrderService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class RiderOfferService {

    private final JdbcClient jdbc;
    private final OrderService orderService;

    public RiderOfferService(
            JdbcClient jdbc,
            OrderService orderService
    ) {
        this.jdbc = jdbc;
        this.orderService = orderService;
    }

    public record OfferView(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId
    ) {}

    private record LockedOrder(
            String status,
            UUID riderId
    ) {}

    private record LockedRider(
            int activeOrders,
            int capacity
    ) {}

    public List<OfferView> getOffers(UUID riderId) {

        return jdbc.sql("""
                SELECT id, order_id
                FROM rider_offers
                WHERE rider_id = :id
                  AND status = 'PENDING'
                  AND expires_at > clock_timestamp()
                ORDER BY created_at
                """)
                .param("id", riderId)
                .query((rs, rowNum) -> new OfferView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class)
                ))
                .list();
    }

    @Transactional
    public OrderResponse accept(
            UUID riderId,
            UUID offerId,
            Authentication auth
    ) {
        // 1. Find the order ID without locking the offer.
        UUID orderId = jdbc.sql("""
                SELECT order_id
                FROM rider_offers
                WHERE id = :offerId
                  AND rider_id = :riderId
                """)
                .param("offerId", offerId)
                .param("riderId", riderId)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "OFFER_NOT_FOUND",
                        "Offer not found"
                ));

        // 2. Lock the order FIRST.
        LockedOrder order = jdbc.sql("""
                SELECT status, rider_id
                FROM orders
                WHERE id = :id
                FOR UPDATE
                """)
                .param("id", orderId)
                .query((rs, rowNum) -> new LockedOrder(
                        rs.getString("status"),
                        rs.getObject("rider_id", UUID.class)
                ))
                .single();

        // 3. Lock the rider SECOND.
        LockedRider rider = jdbc.sql("""
                SELECT active_orders, capacity
                FROM riders
                WHERE user_id = :id
                FOR UPDATE
                """)
                .param("id", riderId)
                .query((rs, rowNum) -> new LockedRider(
                        rs.getInt("active_orders"),
                        rs.getInt("capacity")
                ))
                .single();

        // 4. Lock the offer THIRD.
        String offerStatus = jdbc.sql("""
                SELECT status
                FROM rider_offers
                WHERE id = :id
                FOR UPDATE
                """)
                .param("id", offerId)
                .query(String.class)
                .single();

        if ("EXPIRED".equals(offerStatus)) {
            throw expired();
        }

        if (!"PENDING".equals(offerStatus)) {

            throw conflict(
                    "OFFER_UNAVAILABLE",
                    "Offer is no longer pending"
            );
        }

        // Check the actual DB time AFTER acquiring all locks.
        boolean live = jdbc.sql("""
                SELECT expires_at > clock_timestamp()
                FROM rider_offers
                WHERE id = :id
                """)
                .param("id", offerId)
                .query(Boolean.class)
                .single();

        if (!live) {
            throw expired();
        }

        if (!"READY".equals(order.status())
                || order.riderId() != null) {

            throw conflict(
                    "ORDER_UNAVAILABLE",
                    "Order cannot be assigned"
            );
        }

        if (rider.activeOrders() >= rider.capacity()) {

            throw conflict(
                    "RIDER_AT_CAPACITY",
                    "Rider has no available capacity"
            );
        }

        // 5. Accept the offer, rechecking expiry at the boundary.
        int accepted = jdbc.sql("""
                UPDATE rider_offers
                SET status = 'ACCEPTED',
                    responded_at = clock_timestamp()
                WHERE id = :id
                  AND status = 'PENDING'
                  AND expires_at > clock_timestamp()
                """)
                .param("id", offerId)
                .update();

        if (accepted != 1) {
            throw expired();
        }

        // 6. Assign the order.
        int assigned = jdbc.sql("""
                UPDATE orders
                SET rider_id = :riderId,
                    updated_at = clock_timestamp()
                WHERE id = :orderId
                  AND status = 'READY'
                  AND rider_id IS NULL
                """)
                .param("riderId", riderId)
                .param("orderId", orderId)
                .update();

        if (assigned != 1) {

            throw conflict(
                    "ORDER_UNAVAILABLE",
                    "Order has already been assigned"
            );
        }

        // 7. Consume the reserved capacity.
        int increased = jdbc.sql("""
                UPDATE riders
                SET active_orders = active_orders + 1,
                    updated_at = clock_timestamp()
                WHERE user_id = :id
                  AND active_orders < capacity
                """)
                .param("id", riderId)
                .update();

        if (increased != 1) {

            throw conflict(
                    "RIDER_AT_CAPACITY",
                    "Rider has no available capacity"
            );
        }

        // 8. Complete the dispatch job.
        jdbc.sql("""
                UPDATE dispatch_jobs
                SET status = 'DONE',
                    locked_by = NULL,
                    locked_until = NULL,
                    last_error = NULL,
                    updated_at = clock_timestamp()
                WHERE order_id = :id
                  AND status IN ('PENDING', 'LOCKED')
                """)
                .param("id", orderId)
                .update();

        return orderService.get(orderId, auth);
    }

    private ApiException expired() {

        return new ApiException(
                HttpStatus.GONE,
                "OFFER_EXPIRED",
                "The offer has expired"
        );
    }

    private ApiException conflict(
            String code,
            String message
    ) {

        return new ApiException(
                HttpStatus.CONFLICT,
                code,
                message
        );
    }
}