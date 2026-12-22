package com.tomato.order;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @PreAuthorize("hasRole('CUSTOMER')")
    public ResponseEntity<OrderResponse> createOrder(

            @AuthenticationPrincipal UUID customerId,

            @RequestHeader("Idempotency-Key") String key,

            @Valid @RequestBody CreateOrderRequest request

    ) {

        var result = orderService.create(
                customerId, key, request
        );

        return ResponseEntity
                .status(result.created()
                        ? HttpStatus.CREATED
                        : HttpStatus.OK)
                .body(result.order());
    }

    @GetMapping("/{id}")
    public OrderResponse getOrder(
            @PathVariable UUID id,
            Authentication authentication
    ) {
        return orderService.get(id, authentication);
    }
}