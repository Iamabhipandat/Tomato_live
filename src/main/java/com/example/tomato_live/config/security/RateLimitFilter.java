package com.example.tomato_live.config.security;

import com.example.tomato_live.common.exception.ApiError;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bonus: lightweight fixed-window rate limiter protecting auth and API routes.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final boolean enabled;
    private final int authPerMinute;
    private final int apiPerSecond;
    private final ObjectMapper objectMapper;

    private final Map<String, WindowCounter> counters = new ConcurrentHashMap<>();

    public RateLimitFilter(
            @Value("${tomato.rate-limit.enabled:true}") boolean enabled,
            @Value("${tomato.rate-limit.auth-per-minute:120}") int authPerMinute,
            @Value("${tomato.rate-limit.api-per-second:200}") int apiPerSecond,
            ObjectMapper objectMapper
    ) {
        this.enabled = enabled;
        this.authPerMinute = authPerMinute;
        this.apiPerSecond = apiPerSecond;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (!enabled) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = request.getRequestURI();
        if (path.startsWith("/docs")
                || path.startsWith("/actuator")
                || path.equals("/v3/api-docs")
                || path.equals("/openapi.json")
                || path.endsWith("/track")) {
            filterChain.doFilter(request, response);
            return;
        }

        String clientIp = resolveClientIp(request);
        long nowSec = Instant.now().getEpochSecond();

        boolean isAuth = path.startsWith("/api/auth/");
        String key;
        long bucket;
        int limit;
        int retryAfter;

        if (isAuth) {
            bucket = nowSec / 60;
            key = "auth:" + clientIp;
            limit = authPerMinute;
            retryAfter = (int) (60 - (nowSec % 60));
        } else {
            bucket = nowSec;
            key = "api:" + clientIp;
            limit = apiPerSecond;
            retryAfter = 1;
        }

        WindowCounter counter = counters.compute(key, (k, existing) -> {
            if (existing == null || existing.bucket != bucket) {
                return new WindowCounter(bucket, new AtomicInteger(1));
            }
            existing.count.incrementAndGet();
            return existing;
        });

        if (counter.count.get() > limit) {
            ApiError error = new ApiError(
                    HttpStatus.TOO_MANY_REQUESTS.value(),
                    "Too Many Requests",
                    "Rate limit exceeded. Please retry shortly.",
                    Instant.now()
            );
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader("Retry-After", String.valueOf(retryAfter));
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(objectMapper.writeValueAsString(error));
            return;
        }

        // Prevent unbounded map growth under many ephemeral IPs
        if (counters.size() > 10_000) {
            counters.entrySet().removeIf(e -> e.getValue().bucket < bucket - 2);
        }

        filterChain.doFilter(request, response);
    }

    private String resolveClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    private record WindowCounter(long bucket, AtomicInteger count) {
    }
}
