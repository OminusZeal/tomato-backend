package com.tomato.dispatch;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
public class DispatchQueue {

    private final JdbcClient jdbc;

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
                    SELECT id
                    FROM dispatch_jobs
                    WHERE (
                        status = 'PENDING'
                        AND next_attempt_at <= clock_timestamp()
                    ) OR (
                        status = 'LOCKED'
                        AND locked_until <= clock_timestamp()
                    )
                    ORDER BY next_attempt_at, id
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE dispatch_jobs j
                SET status = 'LOCKED',
                    locked_by = :token,
                    locked_until = clock_timestamp()
                                   + interval '10 seconds',
                    attempts = attempts + 1,
                    updated_at = clock_timestamp()
                FROM candidates c
                WHERE j.id = c.id
                RETURNING j.id, j.order_id,
                          j.attempts, j.locked_by
                """)
                .param("limit", limit)
                .param("token", token)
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