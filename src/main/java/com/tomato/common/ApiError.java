package com.tomato.common;

import java.time.Instant;
import java.util.Map;

public record ApiError(
        String code,
        String message,
        int status,
        String path,
        Instant timestamp,
        Map<String, String> details
) {
    public static ApiError of(
            String code,
            String message,
            int status,
            String path
    ) {
        return of(code, message, status, path, Map.of());
    }

    public static ApiError of(
            String code,
            String message,
            int status,
            String path,
            Map<String, String> details
    ) {
        return new ApiError(
                code,
                message,
                status,
                path,
                Instant.now(),
                details == null ? Map.of() : details
        );
    }
}