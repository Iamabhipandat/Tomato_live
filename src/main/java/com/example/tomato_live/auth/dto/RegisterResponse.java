package com.example.tomato_live.auth.dto;

import com.example.tomato_live.user.entity.UserRole;

public record RegisterResponse(
        Long id,
        String name,
        String email,
        UserRole role
) {
}