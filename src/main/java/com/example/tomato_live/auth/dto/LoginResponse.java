package com.example.tomato_live.auth.dto;

import com.example.tomato_live.user.entity.UserRole;

public record LoginResponse(

        String accessToken,

        String tokenType,

        Long userId,

        String email,

        UserRole role

) {
}