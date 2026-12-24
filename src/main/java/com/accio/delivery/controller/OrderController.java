package com.accio.delivery.controller;

import com.accio.delivery.domain.Order;
import com.accio.delivery.dto.OrderDtos.CreateOrderRequest;
import com.accio.delivery.dto.OrderDtos.OrderResponse;
import com.accio.delivery.dto.OrderDtos.UpdateOrderStatusRequest;
import com.accio.delivery.security.AuthPrincipal;
import com.accio.delivery.service.OrderService;
import com.accio.delivery.service.TrackingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Idempotent order creation, state machine transitions, and live tracking")
public class OrderController {

    private final OrderService orderService;
    private final TrackingService trackingService;

    public OrderController(OrderService orderService, TrackingService trackingService) {
        this.orderService = orderService;
        this.trackingService = trackingService;
    }

    @PostMapping
    @Operation(summary = "Create an order (idempotent via Idempotency-Key header)")
    public ResponseEntity<OrderResponse> createOrder(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request
    ) {
        OrderService.CreateOrderResult result = orderService.createOrder(principal, idempotencyKey, request);
        HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status)
                .header("Idempotency-Replayed", String.valueOf(result.replayed()))
                .body(result.order());
    }

    @GetMapping
    @Operation(summary = "List orders scoped to the authenticated user's role")
    public ResponseEntity<List<OrderResponse>> listOrders(@AuthenticationPrincipal AuthPrincipal principal) {
        return ResponseEntity.ok(orderService.listOrders(principal));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get order details including status, total, ETA, and rider location")
    public ResponseEntity<OrderResponse> getOrder(
            @PathVariable String id,
            @AuthenticationPrincipal AuthPrincipal principal
    ) {
        return ResponseEntity.ok(orderService.getOrder(id, principal));
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Transition order status according to the order state machine")
    public ResponseEntity<OrderResponse> updateStatus(
            @PathVariable String id,
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody UpdateOrderStatusRequest request
    ) {
        return ResponseEntity.ok(orderService.updateStatus(id, principal, request));
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Subscribe to real-time order status, rider location, and ETA updates via SSE")
    public SseEmitter trackOrder(
            @PathVariable String id,
            @AuthenticationPrincipal AuthPrincipal principal
    ) {
        Order order = orderService.getAuthorizedOrder(id, principal);
        return trackingService.subscribe(order);
    }
}
