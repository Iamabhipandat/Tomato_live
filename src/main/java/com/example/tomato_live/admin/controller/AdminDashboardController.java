package com.example.tomato_live.admin.controller;

import com.example.tomato_live.dispatch.entity.OfferStatus;
import com.example.tomato_live.dispatch.queue.DispatchQueue;
import com.example.tomato_live.dispatch.repository.DispatchOfferRepository;
import com.example.tomato_live.location.LocationStore;
import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.entity.OrderStatus;
import com.example.tomato_live.order.repository.OrderRepository;
import com.example.tomato_live.rider.repository.RiderProfileRepository;
import com.example.tomato_live.tracking.service.TrackingHub;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/admin")
public class AdminDashboardController {

    private final OrderRepository orderRepository;
    private final RiderProfileRepository riderProfileRepository;
    private final DispatchOfferRepository offerRepository;
    private final LocationStore locationStore;
    private final DispatchQueue dispatchQueue;
    private final TrackingHub trackingHub;

    public AdminDashboardController(
            OrderRepository orderRepository,
            RiderProfileRepository riderProfileRepository,
            DispatchOfferRepository offerRepository,
            LocationStore locationStore,
            DispatchQueue dispatchQueue,
            TrackingHub trackingHub
    ) {
        this.orderRepository = orderRepository;
        this.riderProfileRepository = riderProfileRepository;
        this.offerRepository = offerRepository;
        this.locationStore = locationStore;
        this.dispatchQueue = dispatchQueue;
        this.trackingHub = trackingHub;
    }

    @GetMapping("/dashboard")
    public ResponseEntity<Map<String, Object>> dashboard() {
        Map<String, Long> ordersByStatus = new LinkedHashMap<>();
        for (OrderStatus status : OrderStatus.values()) {
            ordersByStatus.put(status.name(), orderRepository.countByStatus(status));
        }

        long waitingReady = orderRepository.countByStatusAndRiderIdIsNull(OrderStatus.READY);
        long onlineRiders = riderProfileRepository.countByOnlineTrue();
        long availableRiders = riderProfileRepository.countAvailableRiders();
        long totalCapacity = riderProfileRepository.sumOnlineCapacity();
        long activeLoad = riderProfileRepository.sumOnlineActiveOrders();
        double surgeFactor = Math.round(((double) waitingReady / Math.max(1L, availableRiders)) * 100.0) / 100.0;

        Map<String, Long> offersByStatus = new LinkedHashMap<>();
        for (OfferStatus status : OfferStatus.values()) {
            offersByStatus.put(status.name(), offerRepository.countByStatus(status));
        }

        Map<String, Long> delayReasons = orderRepository.findAll().stream()
                .filter(o -> o.getDelayReason() != null && !o.getDelayReason().isBlank())
                .collect(Collectors.groupingBy(Order::getDelayReason, Collectors.counting()));

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("timestamp", Instant.now().toString());
        response.put("orders_by_status", ordersByStatus);
        response.put("waiting_ready_orders", waitingReady);
        response.put("online_riders_db", onlineRiders);
        response.put("online_riders_location_store", locationStore.countOnline());
        response.put("available_riders", availableRiders);
        response.put("total_capacity", totalCapacity);
        response.put("active_rider_load", activeLoad);
        response.put("surge_factor", surgeFactor);
        response.put("dispatch_queue_depth", dispatchQueue.size());
        response.put("offers_by_status", offersByStatus);
        response.put("delay_reasons", delayReasons);
        response.put("active_sse_subscribers", trackingHub.totalSubscribers());
        response.put("location_backend", locationStore.isRedisBacked() ? "redis_geo" : "in_memory");
        return ResponseEntity.ok(response);
    }
}
