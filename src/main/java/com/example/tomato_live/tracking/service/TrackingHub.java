package com.example.tomato_live.tracking.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory SSE hub pushing realtime order status, payment, assignment, and rider location events.
 * For multi-instance horizontal scaling, events can be fanned out over Redis Pub/Sub.
 */
@Service
public class TrackingHub {

    private static final Logger log = LoggerFactory.getLogger(TrackingHub.class);
    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L;

    private final Map<String, CopyOnWriteArrayList<SseEmitter>> subscribers = new ConcurrentHashMap<>();

    public SseEmitter subscribe(String orderId, Map<String, Object> initialSnapshot) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        subscribers.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        sendToEmitter(orderId, emitter, "snapshot", initialSnapshot);
        return emitter;
    }

    public void publish(String orderId, String eventName, Object payload) {
        List<SseEmitter> list = subscribers.get(orderId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            sendToEmitter(orderId, emitter, eventName, payload);
        }
    }

    public int subscriberCount(String orderId) {
        List<SseEmitter> list = subscribers.get(orderId);
        return list == null ? 0 : list.size();
    }

    public int totalSubscribers() {
        return subscribers.values().stream().mapToInt(List::size).sum();
    }

    @Scheduled(fixedRate = 15000)
    public void sendHeartbeats() {
        if (subscribers.isEmpty()) {
            return;
        }
        Map<String, Object> ping = Map.of("ts", Instant.now().toString());
        for (Map.Entry<String, CopyOnWriteArrayList<SseEmitter>> entry : subscribers.entrySet()) {
            String orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                sendToEmitter(orderId, emitter, "heartbeat", ping);
            }
        }
    }

    private void sendToEmitter(String orderId, SseEmitter emitter, String eventName, Object payload) {
        try {
            emitter.send(SseEmitter.event()
                    .name(eventName)
                    .data(payload));
        } catch (IOException | IllegalStateException ex) {
            log.debug("Removing closed SSE emitter for order {}: {}", orderId, ex.getMessage());
            removeEmitter(orderId, emitter);
        }
    }

    private void removeEmitter(String orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                subscribers.remove(orderId, list);
            }
        }
    }
}
