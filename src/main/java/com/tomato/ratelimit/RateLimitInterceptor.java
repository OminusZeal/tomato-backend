package com.tomato.ratelimit;

import com.tomato.common.ApiException;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final Logger log =
            LoggerFactory.getLogger(RateLimitInterceptor.class);

    private final RedisRateLimiter limiter;

    private final boolean enabled;

    private final long windowSeconds;

    private final long orderRequests;

    private final long locationRequests;

    private final long supportRequests;

    public RateLimitInterceptor(
            RedisRateLimiter limiter,

            @Value("${app.rate-limit.enabled:true}")
            boolean enabled,

            @Value("${app.rate-limit.window-seconds:60}")
            long windowSeconds,

            @Value("${app.rate-limit.order-requests:600}")
            long orderRequests,

            @Value("${app.rate-limit.location-requests:120}")
            long locationRequests,

            @Value("${app.rate-limit.support-requests:5}")
            long supportRequests
    ) {

        if (windowSeconds <= 0
                || orderRequests <= 0
                || locationRequests <= 0
                || supportRequests <= 0) {

            throw new IllegalArgumentException(
                    "Rate limit settings must be positive"
            );
        }

        this.limiter = limiter;
        this.enabled = enabled;

        this.windowSeconds = windowSeconds;
        this.orderRequests = orderRequests;
        this.locationRequests = locationRequests;
        this.supportRequests = supportRequests;
    }

    @Override
    public boolean preHandle(
            HttpServletRequest request,
            HttpServletResponse response,
            Object handler
    ) {

        if (!enabled) {
            return true;
        }

        // Skip internal asynchronous and error dispatches.

        if (request.getDispatcherType()
                != DispatcherType.REQUEST) {

            return true;
        }

        // Only selected POST endpoints are protected.

        if (!"POST".equals(request.getMethod())) {
            return true;
        }

        Policy policy = resolvePolicy(request);

        if (policy == null) {
            return true;
        }

        Authentication auth =
                SecurityContextHolder.getContext()
                        .getAuthentication();

        // Existing Spring Security rules handle
        // unauthenticated requests.

        if (auth == null
                || !auth.isAuthenticated()
                || auth instanceof AnonymousAuthenticationToken) {

            return true;
        }

        // JWT subject is the stable user UUID.
        String subject = auth.getName();

        RedisRateLimiter.Decision decision;

        try {

            decision = limiter.check(
                    policy.bucket(),
                    subject,
                    policy.limit(),
                    windowSeconds
            );

        } catch (DataAccessException e) {

            log.warn(
                    "Redis rate limiter unavailable for bucket {}",
                    policy.bucket()
            );

            // Protect the external LLM quota if Redis is down.
            if ("support".equals(policy.bucket())) {

                throw new ApiException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "RATE_LIMIT_UNAVAILABLE",
                        "AI support is temporarily unavailable"
                );
            }

            // Fail open for critical order and location APIs.
            // An unavailable bonus limiter should not be
            // the sole reason these requests fail.

            return true;
        }

        response.setHeader(
                "X-RateLimit-Limit",
                Long.toString(decision.limit())
        );

        response.setHeader(
                "X-RateLimit-Remaining",
                Long.toString(decision.remaining())
        );

        if (!decision.allowed()) {

            response.setHeader(
                    "Retry-After",
                    Long.toString(
                            decision.retryAfterSeconds()
                    )
            );

            throw new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMITED",
                    "Too many requests. Try again in "
                            + decision.retryAfterSeconds()
                            + " seconds"
            );
        }

        return true;
    }

    private Policy resolvePolicy(
            HttpServletRequest request
    ) {

        Object matchedPattern = request.getAttribute(
                HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE
        );

        if (matchedPattern == null) {
            return null;
        }

        String route = matchedPattern.toString();

        if ("/api/orders".equals(route)) {

            return new Policy(
                    "orders",
                    orderRequests
            );
        }

        if (route.startsWith("/api/riders/")
                && route.endsWith("/location")) {

            return new Policy(
                    "location",
                    locationRequests
            );
        }

        if ("/api/support/ask".equals(route)) {

            return new Policy(
                    "support",
                    supportRequests
            );
        }

        return null;
    }

    private record Policy(
            String bucket,
            long limit
    ) {
    }
}