package com.example.tomato_live.order.dto;

import com.example.tomato_live.order.entity.OrderStatus;
import jakarta.validation.constraints.NotNull;

public record UpdateOrderStatusRequest(
        @NotNull(message = "status is required")
        OrderStatus status,
        String reason
) {
}
