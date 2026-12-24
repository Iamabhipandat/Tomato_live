package com.example.tomato_live.auth.service;

import com.example.tomato_live.auth.dto.LoginRequest;
import com.example.tomato_live.auth.dto.LoginResponse;
import com.example.tomato_live.auth.dto.RegisterRequest;
import com.example.tomato_live.auth.jwt.JwtService;
import com.example.tomato_live.common.exception.ApiException;
import com.example.tomato_live.user.entity.User;
import com.example.tomato_live.user.entity.UserRole;
import com.example.tomato_live.user.repository.UserRepository;

import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private final JwtService jwtService;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    public AuthService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService
    ) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public User register(RegisterRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase();
        if (userRepository.existsByEmail(normalizedEmail)) {
            throw ApiException.conflict("Email is already registered");
        }

        // Public registration always assigns CUSTOMER to prevent privilege escalation
        User user = User.builder()
                .name(request.name().trim())
                .email(normalizedEmail)
                .passwordHash(passwordEncoder.encode(request.password()))
                .role(UserRole.CUSTOMER)
                .build();

        return userRepository.save(user);
    }

    @Transactional
    public User createActorUser(String name, String email, String rawPassword, UserRole role, Double lat, Double lng) {
        User user = User.builder()
                .name(name)
                .email(email.trim().toLowerCase())
                .passwordHash(passwordEncoder.encode(rawPassword))
                .role(role)
                .lat(lat)
                .lng(lng)
                .build();
        return userRepository.save(user);
    }

    public String issueToken(User user) {
        return jwtService.generateToken(user);
    }

    @Transactional(readOnly = true)
    public LoginResponse login(LoginRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase();
        User user = userRepository.findByEmail(normalizedEmail)
                .orElseThrow(() -> new BadCredentialsException("Invalid email or password"));

        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new BadCredentialsException("Invalid email or password");
        }

        String token = jwtService.generateToken(user);

        return new LoginResponse(
                token,
                "Bearer",
                user.getId(),
                user.getEmail(),
                user.getRole()
        );
    }
}
