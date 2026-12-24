package com.example.tomato_live.order.controller;

import com.example.tomato_live.auth.security.UserPrincipal;
import com.example.tomato_live.order.dto.CreateOrderRequest;
import com.example.tomato_live.order.dto.OrderResponse;
import com.example.tomato_live.order.dto.UpdateOrderStatusRequest;
import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.service.OrderService;
import com.example.tomato_live.tracking.service.TrackingHub;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;
    private final TrackingHub trackingHub;

    public OrderController(OrderService orderService, TrackingHub trackingHub) {
        this.orderService = orderService;
        this.trackingHub = trackingHub;
    }

    @PostMapping
    public ResponseEntity<OrderResponse> createOrder(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request,
            Authentication authentication
    ) {
        UserPrincipal principal = (UserPrincipal) authentication.getPrincipal();
        OrderService.CreateOrderResult result = orderService.createOrder(
                principal.userIdAsString(),
                request,
                idempotencyKey
        );

        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(OrderResponse.from(result.order()));
    }

    @GetMapping("/{id}")
    public ResponseEntity<OrderResponse> getOrder(
            @PathVariable String id,
            Authentication authentication
    ) {
        UserPrincipal principal = (UserPrincipal) authentication.getPrincipal();
        Order order = orderService.getOrderForPrincipal(id, principal);
        return ResponseEntity.ok(OrderResponse.from(order));
    }

    @PostMapping("/{id}/status")
    public ResponseEntity<OrderResponse> updateStatus(
            @PathVariable String id,
            @Valid @RequestBody UpdateOrderStatusRequest request,
            Authentication authentication
    ) {
        UserPrincipal principal = (UserPrincipal) authentication.getPrincipal();
        Order updated = orderService.updateStatus(id, request.status(), request.reason(), principal);
        return ResponseEntity.ok(OrderResponse.from(updated));
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter trackOrder(
            @PathVariable String id,
            Authentication authentication
    ) {
        UserPrincipal principal = (UserPrincipal) authentication.getPrincipal();
        Order order = orderService.getOrderForPrincipal(id, principal);
        Map<String, Object> snapshot = orderService.buildTrackingSnapshot(order);
        return trackingHub.subscribe(order.getId(), snapshot);
    }
}
