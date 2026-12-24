package com.example.tomato_live.auth.security;

import com.example.tomato_live.user.entity.UserRole;

import java.security.Principal;

public record UserPrincipal(
        Long userId,
        String email,
        UserRole role
) implements Principal {

    @Override
    public String getName() {
        return email;
    }

    public String userIdAsString() {
        return String.valueOf(userId);
    }

    public boolean hasRole(UserRole expected) {
        return this.role == expected;
    }
}
