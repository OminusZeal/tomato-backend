package com.tomato.dispatch;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;

@Service
public class DispatchQueue {

    private final JdbcClient jdbc;

    @Value("${app.dispatch.surge.enabled:false}")
    private boolean surgeEnabled;

    public DispatchQueue(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Lease(
            long id,
            UUID orderId,
            int attempts,
            String token
    ) {}

    public static class LostLeaseException
            extends RuntimeException {}

    @Transactional
    public List<Lease> claim(int limit) {

        String token = UUID.randomUUID().toString();

        return jdbc.sql("""
                        WITH candidates AS (
                        
                            SELECT j.id
                        
                            FROM dispatch_jobs j
                        
                            JOIN orders o
                                ON o.id = j.order_id
                        
                            LEFT JOIN dispatch_surge_zones z
                        
                                ON :surgeEnabled
                        
                                AND z.zone_lat =
                                    FLOOR(o.pickup_lat * 100)::INTEGER
                        
                                AND z.zone_lng =
                                    FLOOR(o.pickup_lng * 100)::INTEGER
                        
                                AND z.calculated_at >=
                                    clock_timestamp() - INTERVAL '20 seconds'
                        
                            WHERE (
                        
                                j.status = 'PENDING'
                        
                                AND j.next_attempt_at <= clock_timestamp()
                        
                            ) OR (
                        
                                j.status = 'LOCKED'
                        
                                AND j.locked_until <= clock_timestamp()
                            )
                        
                            ORDER BY
                        
                                CASE
                        
                                    WHEN :surgeEnabled
                                        AND j.created_at <=
                                            clock_timestamp() - INTERVAL '60 seconds'
                        
                                    THEN 0
                        
                                    ELSE 1
                        
                                END ASC,
                        
                                CASE
                        
                                    WHEN :surgeEnabled
                        
                                        AND j.created_at >
                                            clock_timestamp() - INTERVAL '60 seconds'
                        
                                    THEN COALESCE(z.dispatch_priority, 1.0)
                        
                                    ELSE 1.0
                        
                                END DESC,
                        
                                j.next_attempt_at,
                        
                                j.id
                        
                            LIMIT :limit
                        
                            FOR UPDATE OF j SKIP LOCKED
                        )
                        
                        UPDATE dispatch_jobs j
                        
                        SET status = 'LOCKED',
                        
                            locked_by = :token,
                        
                            locked_until =
                                clock_timestamp() + INTERVAL '10 seconds',
                        
                            attempts = j.attempts + 1,
                        
                            updated_at = clock_timestamp()
                        
                        FROM candidates c
                        
                        WHERE j.id = c.id
                        
                        RETURNING
                            j.id,
                            j.order_id,
                            j.attempts,
                            j.locked_by
                """)
                .param("limit", limit)
                .param("token", token)
                .param("surgeEnabled", surgeEnabled)
                .query((rs, rowNum) -> new Lease(
                        rs.getLong("id"),
                        rs.getObject("order_id", UUID.class),
                        rs.getInt("attempts"),
                        rs.getString("locked_by")
                ))
                .list();
    }

    public void requireLease(Lease lease) {

        boolean valid = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM dispatch_jobs
                    WHERE id = :id
                      AND status = 'LOCKED'
                      AND locked_by = :token
                      AND locked_until > clock_timestamp()
                )
                """)
                .param("id", lease.id())
                .param("token", lease.token())
                .query(Boolean.class)
                .single();

        if (!valid) {
            throw new LostLeaseException();
        }
    }

    public void park(Lease lease, OffsetDateTime nextAttempt) {

        int updated = jdbc.sql("""
                UPDATE dispatch_jobs
                SET status = 'PENDING',
                    next_attempt_at = :nextAttempt,
                    locked_by = NULL,
                    locked_until = NULL,
                    last_error = NULL,
                    updated_at = clock_timestamp()
                WHERE id = :id
                  AND status = 'LOCKED'
                  AND locked_by = :token
                  AND locked_until > clock_timestamp()
                """)
                .param("nextAttempt", nextAttempt)
                .param("id", lease.id())
                .param("token", lease.token())
                .update();

        verifyUpdate(updated);
    }

    public void retry(Lease lease, String reason) {

        int delaySeconds = Math.min(
                5, Math.max(1, lease.attempts())
        );

        int updated = jdbc.sql("""
                UPDATE dispatch_jobs
                SET status = 'PENDING',
                    next_attempt_at = clock_timestamp()
                        + (:delay * interval '1 second'),
                    locked_by = NULL,
                    locked_until = NULL,
                    last_error = :reason,
                    updated_at = clock_timestamp()
                WHERE id = :id
                  AND status = 'LOCKED'
                  AND locked_by = :token
                  AND locked_until > clock_timestamp()
                """)
                .param("delay", delaySeconds)
                .param("reason", reason)
                .param("id", lease.id())
                .param("token", lease.token())
                .update();

        verifyUpdate(updated);
    }

    public void finish(Lease lease) {

        int updated = jdbc.sql("""
                UPDATE dispatch_jobs
                SET status = 'DONE',
                    locked_by = NULL,
                    locked_until = NULL,
                    last_error = NULL,
                    updated_at = clock_timestamp()
                WHERE id = :id
                  AND status = 'LOCKED'
                  AND locked_by = :token
                  AND locked_until > clock_timestamp()
                """)
                .param("id", lease.id())
                .param("token", lease.token())
                .update();

        verifyUpdate(updated);
    }

    private void verifyUpdate(int updated) {

        if (updated != 1) {
            throw new LostLeaseException();
        }
    }
}