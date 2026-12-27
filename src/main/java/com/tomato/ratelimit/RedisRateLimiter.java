package com.tomato.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class RedisRateLimiter {

    private final StringRedisTemplate redis;

    public RedisRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> SCRIPT =
            new DefaultRedisScript<>(
                    """
                    local key = KEYS[1]

                    local limit = tonumber(ARGV[1])
                    local window = tonumber(ARGV[2])

                    local current = redis.call('GET', key)

                    if not current then

                        redis.call(
                            'SET',
                            key,
                            1,
                            'PX',
                            window
                        )

                        return {1, limit - 1, window}
                    end

                    local ttl = redis.call('PTTL', key)

                    if ttl < 0 then

                        redis.call('PEXPIRE', key, window)

                        ttl = window
                    end

                    local used = tonumber(current)

                    if used >= limit then

                        return {0, 0, ttl}
                    end

                    used = redis.call('INCR', key)

                    return {
                        1,
                        limit - used,
                        ttl
                    }
                    """,
                    List.class
            );

    public Decision check(
            String bucket,
            String subject,
            long limit,
            long windowSeconds
    ) {

        if (limit <= 0 || windowSeconds <= 0) {

            throw new IllegalArgumentException(
                    "Rate limit and window must be positive"
            );
        }

        String key = "tomato:rate-limit:v1:"
                + bucket
                + ":"
                + subject;

        long windowMillis = Math.multiplyExact(
                windowSeconds,
                1000L
        );

        List<?> result = redis.execute(
                SCRIPT,
                List.of(key),
                Long.toString(limit),
                Long.toString(windowMillis)
        );

        if (result == null || result.size() != 3) {

            throw new IllegalStateException(
                    "Invalid Redis rate limit response"
            );
        }

        boolean allowed =
                ((Number) result.get(0)).longValue() == 1;

        long remaining =
                ((Number) result.get(1)).longValue();

        long ttlMillis =
                ((Number) result.get(2)).longValue();

        long retryAfterSeconds = Math.max(
                1,
                (ttlMillis + 999) / 1000
        );

        return new Decision(
                allowed,
                limit,
                remaining,
                retryAfterSeconds
        );
    }

    public record Decision(
            boolean allowed,
            long limit,
            long remaining,
            long retryAfterSeconds
    ) {
    }
}