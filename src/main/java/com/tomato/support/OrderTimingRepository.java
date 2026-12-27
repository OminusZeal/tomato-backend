package com.tomato.support;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.tomato.support.SupportDtos.OrderTiming;

@Repository
public class OrderTimingRepository {

    private final JdbcClient jdbc;

    public OrderTimingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static final String SELECT_COLUMNS = """
        SELECT id,
               status,
               payment_status,
               rider_id,
               placed_at,
               accepted_at,
               ready_at,
               picked_up_at
        FROM orders
        """;

    public Optional<OrderTiming> find(UUID orderId) {

        return jdbc.sql(SELECT_COLUMNS + """
                WHERE id = :orderId
                """)
                .param("orderId", orderId)
                .query(this::map)
                .optional();
    }

    public List<OrderTiming> findActive(
            int limit,
            int offset
    ) {

        return jdbc.sql(SELECT_COLUMNS + """
                WHERE status NOT IN ('DELIVERED', 'CANCELLED')
                ORDER BY placed_at, id
                LIMIT :limit OFFSET :offset
                """)
                .param("limit", limit)
                .param("offset", offset)
                .query(this::map)
                .list();
    }

    private OrderTiming map(
            ResultSet rs,
            int rowNum
    ) throws SQLException {

        return new OrderTiming(
                rs.getObject("id", UUID.class),
                rs.getString("status"),
                rs.getString("payment_status"),
                rs.getObject("rider_id", UUID.class),
                instant(rs, "placed_at"),
                instant(rs, "accepted_at"),
                instant(rs, "ready_at"),
                instant(rs, "picked_up_at")
        );
    }

    private Instant instant(
            ResultSet rs,
            String column
    ) throws SQLException {

        Timestamp timestamp = rs.getTimestamp(column);

        return timestamp == null
                ? null
                : timestamp.toInstant();
    }
}