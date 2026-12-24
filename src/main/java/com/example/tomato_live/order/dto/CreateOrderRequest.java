package com.example.tomato_live.order.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

public record CreateOrderRequest(

        @NotBlank(message = "restaurantId is required")
        @JsonAlias("restaurant_id")
        String restaurantId,

        @NotNull(message = "total is required")
        @DecimalMin(value = "0.01", message = "total must be greater than 0")
        BigDecimal total,

        @DecimalMin(value = "-90.0", message = "pickupLat must be between -90 and 90")
        @DecimalMax(value = "90.0", message = "pickupLat must be between -90 and 90")
        @JsonAlias("pickup_lat")
        Double pickupLat,

        @DecimalMin(value = "-180.0", message = "pickupLng must be between -180 and 180")
        @DecimalMax(value = "180.0", message = "pickupLng must be between -180 and 180")
        @JsonAlias("pickup_lng")
        Double pickupLng,

        @DecimalMin(value = "-90.0", message = "dropoffLat must be between -90 and 90")
        @DecimalMax(value = "90.0", message = "dropoffLat must be between -90 and 90")
        @JsonAlias("dropoff_lat")
        Double dropoffLat,

        @DecimalMin(value = "-180.0", message = "dropoffLng must be between -180 and 180")
        @DecimalMax(value = "180.0", message = "dropoffLng must be between -180 and 180")
        @JsonAlias("dropoff_lng")
        Double dropoffLng
) {
}
