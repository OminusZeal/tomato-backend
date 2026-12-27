package com.tomato.ratelimit;

import com.tomato.common.ApiException;

import jakarta.servlet.DispatcherType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import org.springframework.web.servlet.HandlerMapping;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RateLimitInterceptorTest {

    private RedisRateLimiter limiter;

    private RateLimitInterceptor interceptor;

    @BeforeEach
    void setup() {

        limiter = mock(RedisRateLimiter.class);

        interceptor = new RateLimitInterceptor(
                limiter,
                true,
                60,
                600,
                120,
                5
        );

        var authentication =
                new UsernamePasswordAuthenticationToken(
                        "test-user",
                        null,
                        List.of(
                                new SimpleGrantedAuthority(
                                        "ROLE_CUSTOMER"
                                )
                        )
                );

        SecurityContextHolder.getContext()
                .setAuthentication(authentication);
    }

    @AfterEach
    void cleanup() {

        SecurityContextHolder.clearContext();
    }

    @Test
    void allowsRequestAndExposesRemainingQuota() {

        MockHttpServletRequest request =
                new MockHttpServletRequest(
                        "POST",
                        "/api/orders"
                );

        request.setDispatcherType(
                DispatcherType.REQUEST
        );

        request.setAttribute(
                HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/orders"
        );

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        when(limiter.check(
                "orders",
                "test-user",
                600,
                60
        )).thenReturn(
                new RedisRateLimiter.Decision(
                        true,
                        600,
                        599,
                        60
                )
        );

        assertTrue(
                interceptor.preHandle(
                        request,
                        response,
                        new Object()
                )
        );

        assertEquals(
                "599",
                response.getHeader(
                        "X-RateLimit-Remaining"
                )
        );
    }

    @Test
    void rejectsRequestWhenLimitExceeded() {

        MockHttpServletRequest request =
                new MockHttpServletRequest(
                        "POST",
                        "/api/support/ask"
                );

        request.setDispatcherType(
                DispatcherType.REQUEST
        );

        request.setAttribute(
                HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/support/ask"
        );

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        when(limiter.check(
                "support",
                "test-user",
                5,
                60
        )).thenReturn(
                new RedisRateLimiter.Decision(
                        false,
                        5,
                        0,
                        25
                )
        );

        assertThrows(
                ApiException.class,
                () -> interceptor.preHandle(
                        request,
                        response,
                        new Object()
                )
        );

        assertEquals(
                "25",
                response.getHeader("Retry-After")
        );
    }

    @Test
    void offerAcceptanceIsExempt() {

        MockHttpServletRequest request =
                new MockHttpServletRequest(
                        "POST",
                        "/api/riders/rider1/offers/offer1/accept"
                );

        request.setDispatcherType(
                DispatcherType.REQUEST
        );

        request.setAttribute(
                HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/riders/{id}/offers/{offerId}/accept"
        );

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        assertTrue(
                interceptor.preHandle(
                        request,
                        response,
                        new Object()
                )
        );

        verifyNoInteractions(limiter);
    }
}