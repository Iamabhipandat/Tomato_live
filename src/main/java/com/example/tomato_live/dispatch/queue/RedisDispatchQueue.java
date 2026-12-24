package com.example.tomato_live.dispatch.queue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Async dispatch queue backed by Redis List (LPUSH / BRPOP) with resilient local fallback
 * if Redis is temporarily unreachable.
 */
@Component
@ConditionalOnProperty(name = "tomato.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisDispatchQueue implements DispatchQueue {

    private static final Logger log = LoggerFactory.getLogger(RedisDispatchQueue.class);
    private static final String QUEUE_KEY = "dispatch:queue";

    private final StringRedisTemplate redis;
    private final BlockingQueue<String> fallback = new LinkedBlockingQueue<>();

    public RedisDispatchQueue(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public void enqueue(String orderId) {
        try {
            redis.opsForList().leftPush(QUEUE_KEY, orderId);
        } catch (Exception ex) {
            log.warn("Redis queue push failed for order {}; falling back to local queue: {}", orderId, ex.getMessage());
            fallback.offer(orderId);
        }
    }

    @Override
    public String dequeue(Duration timeout) throws InterruptedException {
        // Drain local fallback first if any items landed there during a Redis blip
        String local = fallback.poll();
        if (local != null) {
            return local;
        }
        try {
            return redis.opsForList().rightPop(QUEUE_KEY, timeout);
        } catch (Exception ex) {
            log.debug("Redis queue pop failed; polling fallback: {}", ex.getMessage());
            return fallback.poll(Math.min(timeout.toMillis(), 500), TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public long size() {
        long localSize = fallback.size();
        try {
            Long redisSize = redis.opsForList().size(QUEUE_KEY);
            return localSize + (redisSize == null ? 0L : redisSize);
        } catch (Exception ex) {
            return localSize;
        }
    }
}
