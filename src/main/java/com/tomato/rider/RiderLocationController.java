package com.tomato.rider;

import com.tomato.common.ApiException;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderLocationController {

    private final RiderLocationService locationService;

    public RiderLocationController(
            RiderLocationService locationService
    ) {
        this.locationService = locationService;
    }

    @PostMapping("/{id}/location")
    @PreAuthorize("hasRole('RIDER')")
    public Map<String, Object> updateLocation(
            @PathVariable("id") UUID id,
            @Valid @RequestBody RiderLocationRequest request,
            Authentication authentication
    ) {
        UUID actorId = UUID.fromString(
                authentication.getName()
        );

        if (!actorId.equals(id)) {

            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Cannot update another rider's location"
            );
        }

        long timestamp = locationService.updateLocation(
                id,
                request.lat(),
                request.lng()
        );

        return Map.of(
                "status", "ok",
                "timestamp", timestamp
        );
    }
}