package com.example.tomato_live.dispatch.service;

import com.example.tomato_live.dispatch.queue.DispatchQueue;
import com.example.tomato_live.rider.service.RiderService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background worker pool draining the async dispatch queue, plus scheduled sweepers for
 * offer timeouts (30s), outbox recovery, and offline rider eviction (60s).
 */
@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final DispatchQueue dispatchQueue;
    private final DispatchService dispatchService;
    private final RiderService riderService;
    private final int workerThreads;
    private final boolean sweeperEnabled;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService executor;

    public DispatchWorker(
            DispatchQueue dispatchQueue,
            DispatchService dispatchService,
            RiderService riderService,
            @Value("${tomato.dispatch.worker-threads:2}") int workerThreads,
            @Value("${tomato.dispatch.sweeper-enabled:true}") boolean sweeperEnabled
    ) {
        this.dispatchQueue = dispatchQueue;
        this.dispatchService = dispatchService;
        this.riderService = riderService;
        this.workerThreads = Math.max(1, workerThreads);
        this.sweeperEnabled = sweeperEnabled;
    }

    @PostConstruct
    public void start() {
        running.set(true);
        executor = Executors.newFixedThreadPool(workerThreads, r -> {
            Thread t = new Thread(r, "dispatch-worker");
            t.setDaemon(true);
            return t;
        });
        for (int i = 0; i < workerThreads; i++) {
            executor.submit(this::workerLoop);
        }
        log.info("Started {} async dispatch worker thread(s)", workerThreads);
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private void workerLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                // Long-poll BRPOP: wakes up immediately on LPUSH, stays gentle on serverless Redis quotas when idle
                String orderId = dispatchQueue.dequeue(Duration.ofSeconds(25));
                if (orderId != null && !orderId.isBlank()) {
                    dispatchService.dispatchOrder(orderId);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                log.error("Error in dispatch worker loop", ex);
            }
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void sweepExpiredOffers() {
        if (!sweeperEnabled) {
            return;
        }
        try {
            dispatchService.expireTimedOutOffers();
        } catch (Exception ex) {
            log.error("Error sweeping expired offers", ex);
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void recoverOutbox() {
        if (!sweeperEnabled) {
            return;
        }
        try {
            dispatchService.recoverPendingOutbox();
        } catch (Exception ex) {
            log.error("Error recovering dispatch outbox", ex);
        }
    }

    @Scheduled(fixedDelay = 30000)
    public void evictOfflineRiders() {
        if (!sweeperEnabled) {
            return;
        }
        try {
            Set<String> evicted = dispatchService.evictOfflineRiders();
            riderService.clearSyncCache(evicted);
        } catch (Exception ex) {
            log.error("Error evicting offline riders", ex);
        }
    }
}
