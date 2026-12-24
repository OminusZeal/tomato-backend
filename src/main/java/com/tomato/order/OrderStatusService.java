package com.tomato.order;

import com.tomato.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.UUID;

@Service
public class OrderStatusService {

    private final JdbcClient jdbc;
    private final OrderService orderService;

    public OrderStatusService(
            JdbcClient jdbc,
            OrderService orderService
    ) {
        this.jdbc = jdbc;
        this.orderService = orderService;
    }

    private record LockedOrder(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            OrderStatus status,
            String paymentStatus
    ) {}

    @Transactional
    public OrderResponse changeStatus(
            UUID orderId,
            ChangeOrderStatusRequest request,
            Authentication auth
    ) {
        OrderStatus target = parseStatus(request.status());

        // 1. Lock the order.
        LockedOrder order = lockOrder(orderId);

        UUID actorId = UUID.fromString(auth.getName());

        // 2. Validate permissions.
        authorize(order, target, actorId, auth);

        // 3. Validate state transition.
        validateTransition(order, target, auth);

        // 4. Perform the transition and its side effects.
        switch (target) {

            case ACCEPTED -> markAccepted(orderId);

            case READY -> markReady(orderId);

            case PICKED_UP -> markPickedUp(orderId);

            case DELIVERED -> {
                markDelivered(orderId);
                releaseRiderCapacity(order.riderId());
                wakeWaitingJobs();
            }

            case CANCELLED -> cancelOrder(order);

            default -> throw conflict(
                    "INVALID_TRANSITION",
                    "Unsupported order transition"
            );
        }

        // 5. Return the updated order.
        return orderService.get(orderId, auth);
    }

    private LockedOrder lockOrder(UUID orderId) {

        return jdbc.sql("""
                SELECT id, customer_id, restaurant_id,
                       rider_id, status, payment_status
                FROM orders
                WHERE id = :id
                FOR UPDATE
                """)
                .param("id", orderId)
                .query((rs, rowNum) -> new LockedOrder(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getObject("restaurant_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getString("payment_status")
                ))
                .optional()
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "ORDER_NOT_FOUND",
                        "Order not found"
                ));
    }

    private OrderStatus parseStatus(String status) {

        if (status == null || status.isBlank()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_STATUS",
                    "Order status is required"
            );
        }

        try {
            return OrderStatus.valueOf(
                    status.trim().toUpperCase(Locale.ROOT)
            );
        } catch (IllegalArgumentException ex) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_STATUS",
                    "Unknown order status"
            );
        }
    }

    private void authorize(
            LockedOrder order,
            OrderStatus target,
            UUID actorId,
            Authentication auth
    ) {
        boolean customer =
                hasRole(auth, "CUSTOMER")
                        && actorId.equals(order.customerId());

        boolean restaurant =
                hasRole(auth, "RESTAURANT")
                        && actorId.equals(order.restaurantId());

        boolean rider =
                hasRole(auth, "RIDER")
                        && actorId.equals(order.riderId());

        boolean admin = hasRole(auth, "ADMIN");

        boolean allowed = switch (target) {

            case ACCEPTED, READY -> restaurant;

            case PICKED_UP, DELIVERED -> rider;

            case CANCELLED -> customer || restaurant || admin;

            case PLACED -> customer || restaurant || rider || admin;
        };

        if (!allowed) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "You cannot perform this order transition"
            );
        }
    }

    private void validateTransition(
            LockedOrder order,
            OrderStatus target,
            Authentication auth
    ) {
        OrderStatus current = order.status();

        boolean legal = switch (target) {

            case ACCEPTED -> current == OrderStatus.PLACED;

            case READY -> current == OrderStatus.ACCEPTED;

            case PICKED_UP -> current == OrderStatus.READY;

            case DELIVERED -> current == OrderStatus.PICKED_UP;

            case CANCELLED -> {

                if (hasRole(auth, "CUSTOMER")) {
                    yield current == OrderStatus.PLACED
                            || current == OrderStatus.ACCEPTED;
                }

                yield current == OrderStatus.PLACED
                        || current == OrderStatus.ACCEPTED
                        || current == OrderStatus.READY;
            }

            case PLACED -> false;
        };

        if (!legal) {
            throw conflict(
                    "INVALID_TRANSITION",
                    "Cannot change order from "
                            + current + " to " + target
            );
        }

        if (target == OrderStatus.ACCEPTED
                && !"SUCCEEDED".equals(order.paymentStatus())) {

            throw conflict(
                    "PAYMENT_REQUIRED",
                    "Payment must succeed before acceptance"
            );
        }
    }

    private void markAccepted(UUID orderId) {

        jdbc.sql("""
                UPDATE orders
                SET status = 'ACCEPTED',
                    accepted_at = clock_timestamp(),
                    updated_at = clock_timestamp()
                WHERE id = :id
                """)
                .param("id", orderId)
                .update();
    }

    private void markReady(UUID orderId) {

        jdbc.sql("""
                UPDATE orders
                SET status = 'READY',
                    ready_at = clock_timestamp(),
                    updated_at = clock_timestamp()
                WHERE id = :id
                """)
                .param("id", orderId)
                .update();

        jdbc.sql("""
                INSERT INTO dispatch_jobs (
                    order_id, status, next_attempt_at
                )
                VALUES (
                    :orderId, 'PENDING', clock_timestamp()
                )
                """)
                .param("orderId", orderId)
                .update();
    }

    private void markPickedUp(UUID orderId) {

        jdbc.sql("""
                UPDATE orders
                SET status = 'PICKED_UP',
                    picked_up_at = clock_timestamp(),
                    updated_at = clock_timestamp()
                WHERE id = :id
                """)
                .param("id", orderId)
                .update();
    }

    private void markDelivered(UUID orderId) {

        jdbc.sql("""
                UPDATE orders
                SET status = 'DELIVERED',
                    delivered_at = clock_timestamp(),
                    updated_at = clock_timestamp()
                WHERE id = :id
                """)
                .param("id", orderId)
                .update();
    }

    private void cancelOrder(LockedOrder order) {

        jdbc.sql("""
                UPDATE orders
                SET status = 'CANCELLED',
                    cancelled_at = clock_timestamp(),
                    updated_at = clock_timestamp()
                WHERE id = :id
                """)
                .param("id", order.id())
                .update();

        if (order.riderId() != null) {
            releaseRiderCapacity(order.riderId());
        }

        jdbc.sql("""
                UPDATE rider_offers
                SET status = 'CANCELLED',
                    responded_at = clock_timestamp()
                WHERE order_id = :id
                  AND status = 'PENDING'
                """)
                .param("id", order.id())
                .update();

        jdbc.sql("""
                UPDATE dispatch_jobs
                SET status = 'CANCELLED',
                    locked_until = NULL,
                    locked_by = NULL,
                    updated_at = clock_timestamp()
                WHERE order_id = :id
                """)
                .param("id", order.id())
                .update();

        wakeWaitingJobs();
    }

    private void releaseRiderCapacity(UUID riderId) {

        int updated = jdbc.sql("""
                UPDATE riders
                SET active_orders = active_orders - 1,
                    updated_at = clock_timestamp()
                WHERE user_id = :id
                  AND active_orders > 0
                """)
                .param("id", riderId)
                .update();

        if (updated != 1) {
            throw new IllegalStateException(
                    "Rider capacity invariant violated"
            );
        }
    }

    private void wakeWaitingJobs() {

        jdbc.sql("""
                WITH waiting AS (
                    SELECT j.id
                    FROM dispatch_jobs j
                    WHERE j.status = 'PENDING'
                      AND j.next_attempt_at > clock_timestamp()
                      AND NOT EXISTS (
                          SELECT 1
                          FROM rider_offers ro
                          WHERE ro.order_id = j.order_id
                            AND ro.status = 'PENDING'
                            AND ro.expires_at > clock_timestamp()
                      )
                    ORDER BY j.id
                    FOR UPDATE OF j SKIP LOCKED
                )
                UPDATE dispatch_jobs j
                SET next_attempt_at = clock_timestamp(),
                    updated_at = clock_timestamp()
                FROM waiting
                WHERE j.id = waiting.id
                """)
                .update();
    }

    private boolean hasRole(Authentication auth, String role) {

        return auth.getAuthorities()
                .stream()
                .anyMatch(authority ->
                        authority.getAuthority()
                                .equals("ROLE_" + role)
                );
    }

    private ApiException conflict(String code, String message) {

        return new ApiException(
                HttpStatus.CONFLICT,
                code,
                message
        );
    }
}