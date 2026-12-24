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
    private final OrderStatusService orderStatusService;

    public OrderController(
            OrderService orderService,
            OrderStatusService orderStatusService
    ) {
        this.orderService = orderService;
        this.orderStatusService = orderStatusService;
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

    @PostMapping("/{id}/status")
    public OrderResponse updateStatus(
            @PathVariable UUID id,
            @Valid @RequestBody ChangeOrderStatusRequest request,
            Authentication authentication
    ) {
        return orderStatusService.changeStatus(
                id,
                request,
                authentication
        );
    }
}