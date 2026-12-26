package com.tomato.tracking;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class TrackingController {

    private final TrackingService trackingService;

    public TrackingController(
            TrackingService trackingService
    ) {
        this.trackingService = trackingService;
    }

    @GetMapping("/{id}/track")
    public ResponseEntity<SseEmitter> track(
            @PathVariable("id") UUID orderId,
            Authentication authentication
    ) {

        SseEmitter emitter = trackingService.subscribe(
                orderId,
                authentication
        );

        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .header(
                        "Cache-Control",
                        "no-cache, no-transform"
                )
                .header("X-Accel-Buffering", "no")
                .body(emitter);
    }
}