package com.example.tomato_live.order.dto;

import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.entity.OrderStatus;
import com.example.tomato_live.order.entity.PaymentStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record OrderResponse(
        String id,
        OrderStatus status,
        BigDecimal total,
        PaymentStatus paymentStatus,
        String customerId,
        String restaurantId,
        String riderId,
        Double pickupLat,
        Double pickupLng,
        Double dropoffLat,
        Double dropoffLng,
        Integer etaSeconds,
        String delayReason,
        boolean batched,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        LocalDateTime paidAt,
        LocalDateTime acceptedAt,
        LocalDateTime readyAt,
        LocalDateTime assignedAt,
        LocalDateTime pickedUpAt,
        LocalDateTime deliveredAt,
        LocalDateTime cancelledAt,
        String cancellationReason
) {
    public static OrderResponse from(Order order) {
        return new OrderResponse(
                order.getId(),
                order.getStatus(),
                order.getTotal(),
                order.getPaymentStatus(),
                order.getCustomerId(),
                order.getRestaurantId(),
                order.getRiderId(),
                order.getPickupLat(),
                order.getPickupLng(),
                order.getDropoffLat(),
                order.getDropoffLng(),
                order.getEtaSeconds(),
                order.getDelayReason(),
                order.isBatched(),
                order.getCreatedAt(),
                order.getUpdatedAt(),
                order.getPaidAt(),
                order.getAcceptedAt(),
                order.getReadyAt(),
                order.getAssignedAt(),
                order.getPickedUpAt(),
                order.getDeliveredAt(),
                order.getCancelledAt(),
                order.getCancellationReason()
        );
    }
}
