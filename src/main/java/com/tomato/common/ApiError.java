package com.tomato.common;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record ApiError(
        String code,
        String message,
        int status,
        String path,
        Instant timestamp,
        Map<String, String> details
) {
    public static ApiError of(String code, String message, int status, String path) {
        return new ApiError(code, message, status, path, Instant.now(), Map.of());
    }

    public static ApiError of(String code, String message, int status, String path, Map<String, String> details) {
        return new ApiError(code, message, status, path, Instant.now(), details);
    }
}