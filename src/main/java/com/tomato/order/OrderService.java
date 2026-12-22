package com.tomato.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.tomato.common.ApiException;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

@Service
public class OrderService {

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public OrderService(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public record CreationResult(
            OrderResponse order,
            boolean created
    ) {}

    private record StoredOrder(
            OrderResponse order,
            String requestHash
    ) {}

    private record Point(double lat, double lng) {}

    // --------------------------------------------------
    // ORDER CREATION
    // --------------------------------------------------

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreationResult create(
            UUID customerId,
            String key,
            CreateOrderRequest request
    ) {

        validateKey(key);

        BigDecimal total = normalizeTotal(request.total());

        Point dropoff = resolvePoint(
                request.dropoff(),
                request.dropoffLat(),
                request.dropoffLng(),
                "dropoff",
                true
        );

        Point requestedPickup = resolvePoint(
                request.pickup(),
                request.pickupLat(),
                request.pickupLng(),
                "pickup",
                false
        );

        JsonNode items = normalizeItems(request.items());

        String hash = requestHash(
                request.restaurantId(),
                total,
                requestedPickup,
                dropoff,
                items
        );

        // Verify the authenticated customer exists.
        boolean customerExists = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM users
                    WHERE id = :id AND role = 'CUSTOMER'
                )
                """)
                .param("id", customerId)
                .query(Boolean.class)
                .single();

        if (!customerExists) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Invalid customer identity"
            );
        }

        // Fast path for an existing idempotency key.
        var existing = findByKey(customerId, key);

        if (existing.isPresent()) {
            return replay(existing.get(), hash);
        }

        // Retrieve the restaurant's registered location.
        var restaurant = jdbc.sql("""
                SELECT lat, lng
                FROM users
                WHERE id = :id
                AND role = 'RESTAURANT'
                """)
                .param("id", request.restaurantId())
                .query((rs, rowNum) ->
                        new CreateOrderRequest.Coordinates(
                                rs.getObject("lat", Double.class),
                                rs.getObject("lng", Double.class)
                        ))
                .optional()
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "RESTAURANT_NOT_FOUND",
                        "Restaurant not found"
                ));

        Point pickup = requestedPickup != null
                ? requestedPickup
                : validatePoint(
                restaurant.lat(),
                restaurant.lng(),
                "restaurant pickup"
        );

        UUID orderId = UUID.randomUUID();

        // PostgreSQL is responsible for duplicate prevention.
        int inserted = jdbc.sql("""
                INSERT INTO orders (
                    id,
                    idempotency_key,
                    request_hash,
                    customer_id,
                    restaurant_id,
                    status,
                    payment_status,
                    total,
                    pickup_lat,
                    pickup_lng,
                    dropoff_lat,
                    dropoff_lng,
                    items
                )
                VALUES (
                    :id,
                    :key,
                    :hash,
                    :customerId,
                    :restaurantId,
                    'PLACED',
                    'PENDING',
                    :total,
                    :pickupLat,
                    :pickupLng,
                    :dropoffLat,
                    :dropoffLng,
                    CAST(:items AS jsonb)
                )
                ON CONFLICT (customer_id, idempotency_key)
                DO NOTHING
                """)
                .param("id", orderId)
                .param("key", key)
                .param("hash", hash)
                .param("customerId", customerId)
                .param("restaurantId", request.restaurantId())
                .param("total", total)
                .param("pickupLat", pickup.lat())
                .param("pickupLng", pickup.lng())
                .param("dropoffLat", dropoff.lat())
                .param("dropoffLng", dropoff.lng())
                .param("items", items.toString())
                .update();

        if (inserted == 1) {
            return new CreationResult(
                    findById(orderId).orElseThrow().order(),
                    true
            );
        }

        // Another concurrent request inserted the order.
        var winner = findByKey(customerId, key)
                .orElseThrow();

        return replay(winner, hash);
    }

    // --------------------------------------------------
    // ORDER RETRIEVAL AND OWNERSHIP
    // --------------------------------------------------

    @Transactional(readOnly = true)
    public OrderResponse get(
            UUID orderId,
            Authentication auth
    ) {
        OrderResponse order = findById(orderId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "ORDER_NOT_FOUND",
                        "Order not found"
                ))
                .order();

        UUID userId = (UUID) auth.getPrincipal();

        boolean allowed =
                hasRole(auth, "ADMIN")

                        || (hasRole(auth, "CUSTOMER")
                        && userId.equals(order.customerId()))

                        || (hasRole(auth, "RESTAURANT")
                        && userId.equals(order.restaurantId()))

                        || (hasRole(auth, "RIDER")
                        && userId.equals(order.riderId()));

        if (!allowed) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "You cannot access this order"
            );
        }

        return order;
    }

    private boolean hasRole(Authentication auth, String role) {
        return auth.getAuthorities()
                .stream()
                .anyMatch(a ->
                        a.getAuthority().equals("ROLE_" + role));
    }

    // --------------------------------------------------
    // IDEMPOTENCY
    // --------------------------------------------------

    private CreationResult replay(
            StoredOrder existing,
            String hash
    ) {
        if (!existing.requestHash().equals(hash)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "CONFLICT",
                    "Idempotency key reused with different request data"
            );
        }

        return new CreationResult(existing.order(), false);
    }

    private String requestHash(
            UUID restaurantId,
            BigDecimal total,
            Point pickup,
            Point dropoff,
            JsonNode items
    ) {
        var payload = mapper.createObjectNode();

        payload.put("restaurant_id", restaurantId.toString());
        payload.put("total", total);
        payload.set("pickup", mapper.valueToTree(pickup));
        payload.set("dropoff", mapper.valueToTree(dropoff));
        payload.set("items", items);

        try {
            byte[] bytes = mapper.writeValueAsBytes(payload);

            byte[] hash = MessageDigest
                    .getInstance("SHA-256")
                    .digest(bytes);

            return HexFormat.of().formatHex(hash);

        } catch (NoSuchAlgorithmException
                 | JsonProcessingException e) {

            throw new IllegalStateException(
                    "Cannot hash order request", e
            );
        }
    }

    // --------------------------------------------------
    // DATABASE QUERIES
    // --------------------------------------------------

    private Optional<StoredOrder> findById(UUID id) {
        return jdbc.sql("""
                SELECT * FROM orders
                WHERE id = :id
                """)
                .param("id", id)
                .query(this::mapOrder)
                .optional();
    }

    private Optional<StoredOrder> findByKey(
            UUID customerId,
            String key
    ) {
        return jdbc.sql("""
                SELECT * FROM orders
                WHERE customer_id = :customerId
                AND idempotency_key = :key
                """)
                .param("customerId", customerId)
                .param("key", key)
                .query(this::mapOrder)
                .optional();
    }

    private StoredOrder mapOrder(
            ResultSet rs,
            int rowNum
    ) throws SQLException {

        JsonNode items;

        try {
            items = mapper.readTree(rs.getString("items"));
        } catch (JsonProcessingException e) {
            throw new SQLException("Invalid order items", e);
        }

        OrderResponse order = new OrderResponse(
                rs.getObject("id", UUID.class),
                rs.getString("status"),
                rs.getBigDecimal("total"),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("rider_id", UUID.class),
                rs.getString("payment_status"),
                rs.getDouble("pickup_lat"),
                rs.getDouble("pickup_lng"),
                rs.getDouble("dropoff_lat"),
                rs.getDouble("dropoff_lng"),
                items,
                rs.getObject(
                        "placed_at", OffsetDateTime.class
                ).toInstant(),
                rs.getObject(
                        "updated_at", OffsetDateTime.class
                ).toInstant()
        );

        return new StoredOrder(
                order,
                rs.getString("request_hash")
        );
    }

    // --------------------------------------------------
    // VALIDATION AND NORMALIZATION
    // --------------------------------------------------

    private void validateKey(String key) {
        if (key == null || key.isBlank() || key.length() > 200) {
            throw badRequest("Invalid Idempotency-Key");
        }
    }

    private BigDecimal normalizeTotal(BigDecimal total) {

        if (total == null
                || total.signum() < 0
                || total.compareTo(
                new BigDecimal("99999999.99")
        ) > 0) {

            throw badRequest("Invalid order total");
        }

        try {
            return total.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw badRequest(
                    "Total cannot have more than two decimal places"
            );
        }
    }

    private Point resolvePoint(
            CreateOrderRequest.Coordinates nested,
            Double lat,
            Double lng,
            String name,
            boolean required
    ) {
        if (nested != null) {
            if (lat != null || lng != null) {
                throw badRequest(
                        "Use only one coordinate format for " + name
                );
            }

            return validatePoint(
                    nested.lat(), nested.lng(), name
            );
        }

        if (lat == null && lng == null && !required) {
            return null;
        }

        return validatePoint(lat, lng, name);
    }

    private Point validatePoint(
            Double lat,
            Double lng,
            String name
    ) {
        if (lat == null || lng == null
                || !Double.isFinite(lat)
                || !Double.isFinite(lng)
                || Math.abs(lat) > 85.05112878
                || Math.abs(lng) > 180) {

            throw badRequest("Invalid " + name + " coordinates");
        }

        return new Point(
                lat == 0 ? 0 : lat,
                lng == 0 ? 0 : lng
        );
    }

    private JsonNode normalizeItems(JsonNode items) {

        if (items == null || items.isNull()) {
            return mapper.createArrayNode();
        }

        if (!items.isArray()) {
            throw badRequest("Items must be a JSON array");
        }

        return canonicalize(items);
    }

    // Sort JSON object fields for stable request hashing.
    private JsonNode canonicalize(JsonNode node) {

        if (node.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();

            node.fields().forEachRemaining(
                    entry -> sorted.put(
                            entry.getKey(),
                            entry.getValue()
                    )
            );

            var result = mapper.createObjectNode();

            sorted.forEach((key, value) ->
                    result.set(key, canonicalize(value)));

            return result;
        }

        if (node.isArray()) {
            var result = mapper.createArrayNode();

            node.forEach(child ->
                    result.add(canonicalize(child)));

            return result;
        }

        if (node.isNumber()) {
            return DecimalNode.valueOf(
                    node.decimalValue().stripTrailingZeros()
            );
        }

        return node;
    }

    private ApiException badRequest(String message) {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "BAD_REQUEST",
                message
        );
    }
}