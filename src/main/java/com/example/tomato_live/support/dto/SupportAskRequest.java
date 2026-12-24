package com.example.tomato_live.support.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotBlank;

public record SupportAskRequest(
        @NotBlank(message = "order_id is required")
        @JsonAlias("orderId")
        String orderId,

        @NotBlank(message = "question is required")
        String question
) {
}
