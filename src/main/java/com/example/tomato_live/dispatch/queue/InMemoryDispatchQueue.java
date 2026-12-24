package com.example.tomato_live.dispatch.queue;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "tomato.redis.enabled", havingValue = "false")
public class InMemoryDispatchQueue implements DispatchQueue {

    private final BlockingQueue<String> queue = new LinkedBlockingQueue<>();

    @Override
    public void enqueue(String orderId) {
        queue.offer(orderId);
    }

    @Override
    public String dequeue(Duration timeout) throws InterruptedException {
        return queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public long size() {
        return queue.size();
    }
}
