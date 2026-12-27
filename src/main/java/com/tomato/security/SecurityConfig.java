package com.tomato.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.ApiError;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.io.IOException;
import jakarta.servlet.DispatcherType;
import org.springframework.http.HttpMethod;
import jakarta.servlet.DispatcherType;

import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.DispatcherTypeRequestMatcher;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtFilter;
    private final ObjectMapper objectMapper;

    public SecurityConfig(JwtAuthenticationFilter jwtFilter, ObjectMapper objectMapper) {
        this.jwtFilter = jwtFilter;
        this.objectMapper = objectMapper;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, res, e) ->
                                writeError(res, ApiError.of("UNAUTHORIZED", "Authentication required", 401, req.getRequestURI())))
                        .accessDeniedHandler((req, res, e) ->
                                writeError(res, ApiError.of("FORBIDDEN", "Insufficient permissions", 403, req.getRequestURI())))
                )
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                new AndRequestMatcher(
                                        new DispatcherTypeRequestMatcher(
                                                DispatcherType.ASYNC
                                        ),
                                        new AntPathRequestMatcher(
                                                "/api/orders/*/track",
                                                "GET"
                                        )
                                )
                        ).permitAll()
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/dispatch/surge"
                        ).hasRole("ADMIN")
                        .requestMatchers(
                                "/health",
                                "/docs",
                                "/docs/**",
                                "/swagger-ui/**",
                                "/swagger-ui.html",
                                "/v3/api-docs/**",
                                "/error"
                        ).permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/payments/webhook").permitAll()
                        // Eval endpoint returns 404 when APP_EVAL_ENABLED=false because the bean is not registered
                        .requestMatchers(HttpMethod.POST, "/api/eval/actors").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/support/ask"
                        ).hasAnyRole("CUSTOMER", "ADMIN")

                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/support/delays"
                        ).hasRole("ADMIN")
                        .anyRequest().authenticated()
                )
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    private void writeError(HttpServletResponse res, ApiError error) throws IOException {
        res.setStatus(error.status());
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(res.getOutputStream(), error);
    }
}