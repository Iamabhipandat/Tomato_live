package com.example.tomato_live.config;

import com.example.tomato_live.auth.filter.JwtAuthenticationFilter;
import com.example.tomato_live.auth.jwt.JwtService;
import com.example.tomato_live.config.security.CustomAccessDeniedHandler;
import com.example.tomato_live.config.security.CustomAuthenticationEntryPoint;
import com.example.tomato_live.config.security.RateLimitFilter;
import com.example.tomato_live.user.repository.UserRepository;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtService jwtService,
            UserRepository userRepository,
            CustomAuthenticationEntryPoint authenticationEntryPoint,
            CustomAccessDeniedHandler accessDeniedHandler,
            RateLimitFilter rateLimitFilter
    ) throws Exception {

        JwtAuthenticationFilter jwtFilter =
                new JwtAuthenticationFilter(jwtService, userRepository);

        http
                .csrf(csrf -> csrf.disable())
                .cors(cors -> {})
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler)
                )
                .authorizeHttpRequests(auth -> auth
                        // PUBLIC DOCS & HEALTH
                        .requestMatchers(
                                HttpMethod.GET,
                                "/swagger-ui/**",
                                "/swagger-ui.html",
                                "/v3/api-docs/**",
                                "/",
                                "/docs",
                                "/docs/**",
                                "/v3/api-docs",
                                "/openapi.json",
                                "/actuator/health",
                                "/actuator/info"
                        ).permitAll()

                        // PUBLIC AUTHENTICATION
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/auth/register",
                                "/api/auth/login"
                        ).permitAll()

                        // PUBLIC PAYMENT WEBHOOK (authenticated by HMAC-SHA256 X-Signature header)
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/payments/webhook"
                        ).permitAll()

                        // EVAL ACTOR BOOTSTRAP (gated by EVAL_ENABLED env flag inside controller)
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/eval/actors"
                        ).permitAll()

                        // TEST ME
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/test/me"
                        ).authenticated()

                        // CUSTOMER / ADMIN: CREATE ORDER
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/orders"
                        ).hasAnyRole("CUSTOMER", "ADMIN")

                        // ORDER STATUS TRANSITIONS
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/orders/{id}/status"
                        ).hasAnyRole("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN")

                        // ORDER DETAILS
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/orders/{id}"
                        ).hasAnyRole("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN")

                        // LIVE ORDER TRACKING (SSE)
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/orders/{id}/track"
                        ).hasAnyRole("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN")

                        // RIDER LOCATION
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/riders/{id}/location"
                        ).hasAnyRole("RIDER", "ADMIN")

                        // RIDER OFFERS
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/riders/{id}/offers"
                        ).hasAnyRole("RIDER", "ADMIN")

                        // RIDER ACCEPTS / DECLINES OFFER
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/riders/{id}/offers/{offerId}/accept",
                                "/api/riders/{id}/offers/{offerId}/decline"
                        ).hasAnyRole("RIDER", "ADMIN")

                        // AI CUSTOMER SUPPORT
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/support/ask"
                        ).hasAnyRole("CUSTOMER", "ADMIN")

                        // ADMIN DASHBOARD
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/admin/dashboard"
                        ).hasRole("ADMIN")

                        .anyRequest().denyAll()
                )
                .addFilterBefore(rateLimitFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
