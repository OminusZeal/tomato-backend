package com.tomato.dispatch.surge;

import com.tomato.common.ApiException;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/dispatch")
public class SurgeController {

    private final SurgeSnapshotService service;

    public SurgeController(
            SurgeSnapshotService service
    ) {
        this.service = service;
    }

    @GetMapping("/surge")
    public SurgeResponse getSurge(
            Authentication auth
    ) {

        boolean admin = auth != null
                && auth.getAuthorities()
                .stream()
                .anyMatch(authority ->
                        "ROLE_ADMIN".equals(
                                authority.getAuthority()
                        )
                );

        if (!admin) {

            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Only administrators can view surge metrics"
            );
        }

        return new SurgeResponse(
                service.enabled(),
                service.currentSnapshots()
        );
    }

    public record SurgeResponse(
            boolean enabled,
            List<SurgeSnapshotService.ZoneSnapshot> zones
    ) {
    }
}