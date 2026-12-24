package com.example.tomato_live.dispatch.queue;

import java.time.Duration;

public interface DispatchQueue {

    void enqueue(String orderId);

    String dequeue(Duration timeout) throws InterruptedException;

    long size();
}
