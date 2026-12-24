package com.example.tomato_live.rider.service;

import com.example.tomato_live.location.LocationStore;
import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.entity.OrderStatus;
import com.example.tomato_live.order.repository.OrderRepository;
import com.example.tomato_live.rider.dto.RiderLocationRequest;
import com.example.tomato_live.rider.entity.RiderProfile;
import com.example.tomato_live.rider.repository.RiderProfileRepository;
import com.example.tomato_live.tracking.service.EtaService;
import com.example.tomato_live.tracking.service.TrackingHub;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class RiderService {

    private static final Set<OrderStatus> TRACKED_STATUSES = Set.of(OrderStatus.READY, OrderStatus.PICKED_UP);
    private static final Duration DB_SYNC_INTERVAL = Duration.ofSeconds(20);

    private final LocationStore locationStore;
    private final RiderProfileRepository riderProfileRepository;
    private final OrderRepository orderRepository;
    private final EtaService etaService;
    private final TrackingHub trackingHub;

    // Throttles Postgres writes so 5-second GPS pings stay in Redis GEO
    private final Map<String, Instant> lastDbSync = new ConcurrentHashMap<>();

    public RiderService(
            LocationStore locationStore,
            RiderProfileRepository riderProfileRepository,
            OrderRepository orderRepository,
            EtaService etaService,
            TrackingHub trackingHub
    ) {
        this.locationStore = locationStore;
        this.riderProfileRepository = riderProfileRepository;
        this.orderRepository = orderRepository;
        this.etaService = etaService;
        this.trackingHub = trackingHub;
    }

    public Map<String, Object> recordLocation(String riderId, RiderLocationRequest request) {
        Instant now = request.timestamp() != null
                ? Instant.ofEpochSecond(request.timestamp() > 10_000_000_000L ? request.timestamp() / 1000 : request.timestamp())
                : Instant.now();

        // 1. Hot path: write directly to Redis GEO (O(log N), zero DB write on every ping)
        locationStore.updateLocation(riderId, request.lat(), request.lng(), now);

        // 2. Throttled cold-path sync to PostgreSQL (only when new/offline or every 20s)
        Instant prevSync = lastDbSync.get(riderId);
        if (prevSync == null || Duration.between(prevSync, now).compareTo(DB_SYNC_INTERVAL) >= 0) {
            syncRiderProfile(riderId, request.lat(), request.lng(), now);
            lastDbSync.put(riderId, now);
        }

        // 3. Push realtime location + updated ETA to customers tracking active orders on this rider
        List<Order> activeOrders = orderRepository.findByRiderIdAndStatusIn(riderId, TRACKED_STATUSES);
        for (Order order : activeOrders) {
            Integer etaSeconds = etaService.calculateEtaSeconds(order, request.lat(), request.lng());
            Double distanceKm = etaService.distanceToTargetKm(order, request.lat(), request.lng());

            Map<String, Object> event = new LinkedHashMap<>();
            event.put("order_id", order.getId());
            event.put("rider_id", riderId);
            event.put("status", order.getStatus().name());
            event.put("lat", request.lat());
            event.put("lng", request.lng());
            event.put("distance_km", distanceKm);
            event.put("eta_seconds", etaSeconds);
            event.put("updated_at", now.toString());
            trackingHub.publish(order.getId(), "rider_location", event);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("rider_id", riderId);
        response.put("lat", request.lat());
        response.put("lng", request.lng());
        response.put("online", true);
        response.put("last_seen_at", now.toString());
        response.put("storage", locationStore.isRedisBacked() ? "redis_geo" : "in_memory");
        return response;
    }

    @Transactional
    public RiderProfile ensureRiderProfile(String riderId, int capacity, Double lat, Double lng) {
        RiderProfile profile = riderProfileRepository.findById(riderId).orElseGet(() -> {
            RiderProfile p = new RiderProfile();
            p.setRiderId(riderId);
            p.setCapacity(Math.max(1, capacity));
            p.setActiveOrders(0);
            return p;
        });
        profile.setCapacity(Math.max(1, capacity));
        profile.setOnline(true);
        profile.setLastLat(lat);
        profile.setLastLng(lng);
        profile.setLastSeenAt(LocalDateTime.now());
        RiderProfile saved = riderProfileRepository.save(profile);
        lastDbSync.put(riderId, Instant.now());
        if (lat != null && lng != null) {
            locationStore.updateLocation(riderId, lat, lng, Instant.now());
        }
        return saved;
    }

    public void clearSyncCache(Set<String> riderIds) {
        if (riderIds != null) {
            riderIds.forEach(lastDbSync::remove);
        }
    }

    private void syncRiderProfile(String riderId, double lat, double lng, Instant seenAt) {
        RiderProfile profile = riderProfileRepository.findById(riderId).orElseGet(() -> {
            RiderProfile p = new RiderProfile();
            p.setRiderId(riderId);
            p.setCapacity(2);
            p.setActiveOrders(0);
            return p;
        });
        profile.setOnline(true);
        profile.setLastLat(lat);
        profile.setLastLng(lng);
        profile.setLastSeenAt(LocalDateTime.ofInstant(seenAt, java.time.ZoneId.systemDefault()));
        riderProfileRepository.save(profile);
    }
}
