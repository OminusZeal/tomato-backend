package com.tomato.ratelimit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class RedisRateLimiterTest {

    private static LettuceConnectionFactory factory;

    private static RedisRateLimiter limiter;

    @BeforeAll
    static void setup() {

        String host = System.getenv().getOrDefault(
                "TEST_REDIS_HOST",
                "localhost"
        );

        int port = Integer.parseInt(
                System.getenv().getOrDefault(
                        "TEST_REDIS_PORT",
                        "6379"
                )
        );

        RedisStandaloneConfiguration config =
                new RedisStandaloneConfiguration(host, port);

        String password = System.getenv(
                "TEST_REDIS_PASSWORD"
        );

        if (password != null && !password.isBlank()) {

            config.setPassword(
                    RedisPassword.of(password)
            );
        }

        factory = new LettuceConnectionFactory(config);

        factory.afterPropertiesSet();

        StringRedisTemplate redis =
                new StringRedisTemplate(factory);

        limiter = new RedisRateLimiter(redis);
    }

    @AfterAll
    static void cleanup() {

        if (factory != null) {
            factory.destroy();
        }
    }

    @Test
    void rejectsRequestsAfterLimit() {

        String user = UUID.randomUUID().toString();

        assertTrue(
                limiter.check("test", user, 3, 60)
                        .allowed()
        );

        assertTrue(
                limiter.check("test", user, 3, 60)
                        .allowed()
        );

        var third = limiter.check(
                "test",
                user,
                3,
                60
        );

        assertTrue(third.allowed());

        assertEquals(0L, third.remaining());

        var fourth = limiter.check(
                "test",
                user,
                3,
                60
        );

        assertFalse(fourth.allowed());

        assertTrue(fourth.retryAfterSeconds() > 0);
    }

    @Test
    void usersHaveIndependentLimits() {

        String user1 = UUID.randomUUID().toString();

        String user2 = UUID.randomUUID().toString();

        assertTrue(
                limiter.check("test", user1, 1, 60)
                        .allowed()
        );

        assertFalse(
                limiter.check("test", user1, 1, 60)
                        .allowed()
        );

        assertTrue(
                limiter.check("test", user2, 1, 60)
                        .allowed()
        );
    }

    @Test
    void limitResetsAfterWindowExpires()
            throws InterruptedException {

        String user = UUID.randomUUID().toString();

        String key = "tomato:rate-limit:v1:test:" + user;

        StringRedisTemplate redis =
                new StringRedisTemplate(factory);

        // First request must succeed.
        assertTrue(
                limiter.check("test", user, 1, 2)
                        .allowed()
        );

        // Verify that Redis received the correct expiration.
        Long ttl = redis.getExpire(
                key,
                java.util.concurrent.TimeUnit.MILLISECONDS
        );

        assertNotNull(ttl);

        assertTrue(
                ttl > 0 && ttl <= 2000,
                "Unexpected Redis TTL: " + ttl
        );

        // Second request must be rejected.
        assertFalse(
                limiter.check("test", user, 1, 2)
                        .allowed()
        );

        // Wait for actual Redis key expiration.
        long deadline = System.nanoTime()
                + java.time.Duration.ofSeconds(10).toNanos();

        while (Boolean.TRUE.equals(redis.hasKey(key))
                && System.nanoTime() < deadline) {

            Thread.sleep(100);
        }

        assertFalse(
                Boolean.TRUE.equals(redis.hasKey(key)),
                "Rate limit key did not expire"
        );

        // A new request must succeed after expiration.
        assertTrue(
                limiter.check("test", user, 1, 2)
                        .allowed()
        );
    }

    @Test
    void concurrentRequestsCannotExceedLimit()
            throws Exception {

        String user = UUID.randomUUID().toString();

        List<Callable<Boolean>> tasks =
                new ArrayList<>();

        for (int i = 0; i < 100; i++) {

            tasks.add(() ->
                    limiter.check(
                            "concurrency-test",
                            user,
                            20,
                            60
                    ).allowed()
            );
        }

        try (
                ExecutorService executor =
                        Executors.newFixedThreadPool(24)
        ) {

            List<Future<Boolean>> results =
                    executor.invokeAll(tasks);

            int allowed = 0;

            for (Future<Boolean> result : results) {

                if (result.get()) {
                    allowed++;
                }
            }

            assertEquals(20, allowed);
        }
    }
}