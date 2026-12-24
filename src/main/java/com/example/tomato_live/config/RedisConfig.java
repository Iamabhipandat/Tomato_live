package com.example.tomato_live.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Configures Redis (Lettuce) for cloud providers such as Upstash (rediss:// TLS),
 * Railway, Render, Redis Cloud, or local Docker Redis.
 *
 * Precedence:
 * 1. If REDIS_URL / spring.data.redis.url is provided, parses host, port, username, password, and TLS scheme.
 * 2. Otherwise falls back to spring.data.redis.host / port / username / password / ssl.enabled.
 */
@Configuration
@ConditionalOnProperty(name = "tomato.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisConfig {

    private static final Logger log = LoggerFactory.getLogger(RedisConfig.class);

    @Bean
    public LettuceConnectionFactory redisConnectionFactory(
            @Value("${spring.data.redis.url:}") String redisUrl,
            @Value("${spring.data.redis.host:localhost}") String host,
            @Value("${spring.data.redis.port:6379}") int port,
            @Value("${spring.data.redis.username:}") String username,
            @Value("${spring.data.redis.password:}") String password,
            @Value("${spring.data.redis.ssl.enabled:false}") boolean sslEnabled,
            @Value("${tomato.redis.command-timeout-seconds:35}") long commandTimeoutSeconds
    ) {
        RedisStandaloneConfiguration standalone;
        boolean useTls = sslEnabled;

        if (redisUrl != null && !redisUrl.isBlank()) {
            URI uri = URI.create(redisUrl.trim());
            String scheme = uri.getScheme() == null ? "redis" : uri.getScheme().toLowerCase();
            useTls = "rediss".equals(scheme);

            String parsedHost = uri.getHost();
            int parsedPort = uri.getPort() > 0 ? uri.getPort() : 6379;
            standalone = new RedisStandaloneConfiguration(parsedHost, parsedPort);

            String userInfo = uri.getRawUserInfo();
            if (userInfo != null && !userInfo.isBlank()) {
                String[] parts = userInfo.split(":", 2);
                if (parts.length == 2) {
                    String parsedUser = decode(parts[0]);
                    String parsedPass = decode(parts[1]);
                    if (!parsedUser.isBlank()) {
                        standalone.setUsername(parsedUser);
                    }
                    if (!parsedPass.isBlank()) {
                        standalone.setPassword(RedisPassword.of(parsedPass));
                    }
                } else {
                    standalone.setPassword(RedisPassword.of(decode(parts[0])));
                }
            }
            log.info("Configuring Redis from URL: host={}, port={}, tls={}", parsedHost, parsedPort, useTls);
        } else {
            standalone = new RedisStandaloneConfiguration(host, port);
            if (username != null && !username.isBlank()) {
                standalone.setUsername(username);
            }
            if (password != null && !password.isBlank()) {
                standalone.setPassword(RedisPassword.of(password));
            }
            log.info("Configuring Redis from host/port: host={}, port={}, tls={}", host, port, useTls);
        }

        LettuceClientConfiguration.LettuceClientConfigurationBuilder clientBuilder =
                LettuceClientConfiguration.builder()
                        // Must stay larger than DispatchWorker's BRPOP timeout (default 25s)
                        .commandTimeout(Duration.ofSeconds(Math.max(10, commandTimeoutSeconds)))
                        .shutdownTimeout(Duration.ofMillis(500));

        if (useTls) {
            clientBuilder.useSsl();
        }

        return new LettuceConnectionFactory(standalone, clientBuilder.build());
    }

    @Bean
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory) {
        StringRedisTemplate template = new StringRedisTemplate();
        template.setConnectionFactory(connectionFactory);
        return template;
    }

    @Bean
    public ApplicationRunner redisStartupCheck(RedisConnectionFactory connectionFactory) {
        return args -> {
            try (RedisConnection connection = connectionFactory.getConnection()) {
                String pong = connection.ping();
                log.info("Connected to Redis successfully (PING -> {})", pong);
            } catch (Exception ex) {
                log.warn("Redis connection check failed on startup (app will use in-memory fallback until reachable): {}",
                        ex.getMessage());
            }
        };
    }

    private String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }
}
