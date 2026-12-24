package com.example.tomato_live.dispatch.service;

import com.example.tomato_live.common.exception.ApiException;
import com.example.tomato_live.common.util.GeoUtils;
import com.example.tomato_live.dispatch.entity.DispatchOffer;
import com.example.tomato_live.dispatch.entity.DispatchOutbox;
import com.example.tomato_live.dispatch.entity.OfferStatus;
import com.example.tomato_live.dispatch.queue.DispatchQueue;
import com.example.tomato_live.dispatch.repository.DispatchOfferRepository;
import com.example.tomato_live.dispatch.repository.DispatchOutboxRepository;
import com.example.tomato_live.location.LocationStore;
import com.example.tomato_live.location.RiderLocation;
import com.example.tomato_live.order.dto.OrderResponse;
import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.entity.OrderStatus;
import com.example.tomato_live.order.repository.OrderRepository;
import com.example.tomato_live.rider.entity.RiderProfile;
import com.example.tomato_live.rider.repository.RiderProfileRepository;
import com.example.tomato_live.tracking.service.EtaService;
import com.example.tomato_live.tracking.service.TrackingHub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);
    private static final Set<OrderStatus> ACTIVE_ORDER_STATUSES = Set.of(OrderStatus.READY, OrderStatus.PICKED_UP);

    private final OrderRepository orderRepository;
    private final RiderProfileRepository riderProfileRepository;
    private final DispatchOfferRepository offerRepository;
    private final DispatchOutboxRepository outboxRepository;
    private final LocationStore locationStore;
    private final DispatchQueue dispatchQueue;
    private final TrackingHub trackingHub;
    private final EtaService etaService;

    private final long offerTimeoutSeconds;
    private final double initialRadiusKm;
    private final double maxRadiusKm;
    private final double batchMaxDistanceKm;
    private final long riderOfflineSeconds;
    private final long retryDelayMs;

    private final ScheduledExecutorService retryScheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "dispatch-retry");
                t.setDaemon(true);
                return t;
            });

    public DispatchService(
            OrderRepository orderRepository,
            RiderProfileRepository riderProfileRepository,
            DispatchOfferRepository offerRepository,
            DispatchOutboxRepository outboxRepository,
            LocationStore locationStore,
            DispatchQueue dispatchQueue,
            TrackingHub trackingHub,
            EtaService etaService,
            @Value("${tomato.dispatch.offer-timeout-seconds:30}") long offerTimeoutSeconds,
            @Value("${tomato.dispatch.initial-radius-km:5.0}") double initialRadiusKm,
            @Value("${tomato.dispatch.max-radius-km:25.0}") double maxRadiusKm,
            @Value("${tomato.dispatch.batch-max-distance-km:2.0}") double batchMaxDistanceKm,
            @Value("${tomato.dispatch.rider-offline-seconds:60}") long riderOfflineSeconds,
            @Value("${tomato.dispatch.retry-delay-ms:1500}") long retryDelayMs
    ) {
        this.orderRepository = orderRepository;
        this.riderProfileRepository = riderProfileRepository;
        this.offerRepository = offerRepository;
        this.outboxRepository = outboxRepository;
        this.locationStore = locationStore;
        this.dispatchQueue = dispatchQueue;
        this.trackingHub = trackingHub;
        this.etaService = etaService;
        this.offerTimeoutSeconds = offerTimeoutSeconds;
        this.initialRadiusKm = initialRadiusKm;
        this.maxRadiusKm = maxRadiusKm;
        this.batchMaxDistanceKm = batchMaxDistanceKm;
        this.riderOfflineSeconds = riderOfflineSeconds;
        this.retryDelayMs = retryDelayMs;
    }

    /**
     * Called by background dispatch worker threads (never inside the HTTP request thread).
     * Creates a single time-boxed offer for the best available nearby rider.
     */
    @Transactional
    public Optional<DispatchOffer> dispatchOrder(String orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            return Optional.empty();
        }

        LocalDateTime now = LocalDateTime.now();
        // Skip if there is already a live PENDING offer for this order
        List<DispatchOffer> activeOffers = offerRepository.findByOrderIdAndStatusAndExpiresAtAfter(
                orderId, OfferStatus.PENDING, now
        );
        if (!activeOffers.isEmpty()) {
            return Optional.of(activeOffers.get(0));
        }

        double pickupLat = order.getPickupLat() != null ? order.getPickupLat() : 12.9716;
        double pickupLng = order.getPickupLng() != null ? order.getPickupLng() : 77.5946;

        // Collect riders who already expired/declined this order so we move to the next rider first
        List<DispatchOffer> pastOffers = offerRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
        Set<String> alreadyTried = pastOffers.stream()
                .filter(o -> o.getStatus() == OfferStatus.EXPIRED || o.getStatus() == OfferStatus.DECLINED)
                .map(DispatchOffer::getRiderId)
                .collect(Collectors.toSet());

        // Surge-aware factor: waiting READY orders / available riders
        long waitingReady = orderRepository.countByStatusAndRiderIdIsNull(OrderStatus.READY);
        long availableRiders = riderProfileRepository.countAvailableRiders();
        double surgeFactor = Math.round(((double) waitingReady / Math.max(1L, availableRiders)) * 100.0) / 100.0;

        CandidateSelection best = findBestCandidate(order, pickupLat, pickupLng, alreadyTried, surgeFactor, false);
        if (best == null && !alreadyTried.isEmpty()) {
            // Everyone nearby was tried once; allow re-offering after full cycle
            best = findBestCandidate(order, pickupLat, pickupLng, Set.of(), surgeFactor, true);
        }

        if (best == null) {
            log.debug("No available rider found for order {} (surge={}); scheduling retry in {}ms",
                    orderId, surgeFactor, retryDelayMs);
            scheduleRetry(orderId);
            return Optional.empty();
        }

        DispatchOffer offer = new DispatchOffer();
        offer.setOrderId(orderId);
        offer.setRiderId(best.riderId);
        offer.setStatus(OfferStatus.PENDING);
        offer.setDistanceKm(GeoUtils.roundKm(best.distanceKm));
        offer.setBatched(best.batched);
        offer.setSurgeFactor(surgeFactor);
        offer.setExpiresAt(now.plusSeconds(offerTimeoutSeconds));

        DispatchOffer saved = offerRepository.save(offer);
        log.info("Created dispatch offer {} for order {} -> rider {} (dist={}km, batched={}, surge={}, expiresIn={}s)",
                saved.getId(), orderId, best.riderId, saved.getDistanceKm(), best.batched, surgeFactor, offerTimeoutSeconds);
        return Optional.of(saved);
    }

    /**
     * Atomic, deadlock-free offer acceptance using consistent lock order:
     * Order -> RiderProfile -> DispatchOffer.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public Map<String, Object> acceptOffer(String riderId, String offerId) {
        DispatchOffer initialOffer = offerRepository.findById(offerId)
                .orElseThrow(() -> ApiException.notFound("Offer not found: " + offerId));

        if (!initialOffer.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("This offer does not belong to rider " + riderId);
        }

        String orderId = initialOffer.getOrderId();

        // Consistent lock ordering prevents deadlocks under concurrent acceptance
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found: " + orderId));
        RiderProfile rider = riderProfileRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> ApiException.notFound("Rider profile not found: " + riderId));
        DispatchOffer offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> ApiException.notFound("Offer not found: " + offerId));

        // Idempotent accept if this exact rider already accepted this exact offer
        if (offer.getStatus() == OfferStatus.ACCEPTED && riderId.equals(order.getRiderId())) {
            return buildAcceptResponse(offer, order);
        }

        LocalDateTime now = LocalDateTime.now();

        // Timeout check: reject late accepts and trigger next rider
        if (offer.getStatus() != OfferStatus.PENDING) {
            throw ApiException.conflict("Offer is no longer active (status: " + offer.getStatus() + ")");
        }
        if (!offer.getExpiresAt().isAfter(now)) {
            offer.setStatus(OfferStatus.EXPIRED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            enqueueAfterCommit(orderId);
            throw ApiException.conflict("Offer has expired; order is being offered to the next rider");
        }

        // Never double-assign an order
        if (order.getStatus() != OrderStatus.READY) {
            offer.setStatus(OfferStatus.CANCELLED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            throw ApiException.conflict("Order is no longer available for assignment (status: " + order.getStatus() + ")");
        }
        if (order.getRiderId() != null) {
            offer.setStatus(OfferStatus.CANCELLED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            throw ApiException.conflict("Order has already been assigned to another rider");
        }

        // Never exceed rider capacity
        if (rider.getActiveOrders() >= rider.getCapacity()) {
            offer.setStatus(OfferStatus.DECLINED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            enqueueAfterCommit(orderId);
            throw ApiException.conflict("Rider is already at full capacity (" + rider.getActiveOrders() + "/" + rider.getCapacity() + ")");
        }

        // Atomic assignment
        offer.setStatus(OfferStatus.ACCEPTED);
        offer.setRespondedAt(now);
        offerRepository.save(offer);

        order.setRiderId(riderId);
        order.setAssignedAt(now);
        order.setBatched(offer.isBatched());

        Optional<RiderLocation> loc = locationStore.getLocation(riderId);
        Double rLat = loc.map(RiderLocation::lat).orElse(rider.getLastLat());
        Double rLng = loc.map(RiderLocation::lng).orElse(rider.getLastLng());
        order.setEtaSeconds(etaService.calculateEtaSeconds(order, rLat, rLng));
        orderRepository.save(order);

        rider.setActiveOrders(rider.getActiveOrders() + 1);
        riderProfileRepository.save(rider);

        // Cancel any other pending offers for this order
        offerRepository.cancelOtherPendingOffers(orderId, offerId, OfferStatus.CANCELLED, now);

        emitOrderAssignedAfterCommit(order, riderId, rLat, rLng);
        log.info("Order {} atomically assigned to rider {} (load {}/{}, batched={})",
                orderId, riderId, rider.getActiveOrders(), rider.getCapacity(), order.isBatched());
        return buildAcceptResponse(offer, order);
    }

    @Transactional
    public Map<String, Object> declineOffer(String riderId, String offerId) {
        DispatchOffer offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> ApiException.notFound("Offer not found: " + offerId));
        if (!offer.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("This offer does not belong to rider " + riderId);
        }
        if (offer.getStatus() == OfferStatus.PENDING) {
            offer.setStatus(OfferStatus.DECLINED);
            offer.setRespondedAt(LocalDateTime.now());
            offerRepository.save(offer);
            enqueueAfterCommit(offer.getOrderId());
        }
        return Map.of(
                "offer_id", offer.getId(),
                "order_id", offer.getOrderId(),
                "status", offer.getStatus().name()
        );
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getActiveOffersForRider(String riderId) {
        List<DispatchOffer> offers = offerRepository
                .findByRiderIdAndStatusAndExpiresAtAfterOrderByCreatedAtAsc(
                        riderId, OfferStatus.PENDING, LocalDateTime.now()
                );

        List<Map<String, Object>> payload = new ArrayList<>();
        for (DispatchOffer offer : offers) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("offer_id", offer.getId());
            item.put("order_id", offer.getOrderId());
            item.put("status", offer.getStatus().name());
            item.put("distance_km", offer.getDistanceKm());
            item.put("batched", offer.isBatched());
            item.put("surge_factor", offer.getSurgeFactor());
            item.put("expires_at", offer.getExpiresAt().toString());
            payload.add(item);
        }
        return Map.of("offers", payload);
    }

    @Transactional
    public int expireTimedOutOffers() {
        LocalDateTime now = LocalDateTime.now();
        List<DispatchOffer> expired = offerRepository.findByStatusAndExpiresAtLessThanEqual(OfferStatus.PENDING, now);
        if (expired.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (DispatchOffer candidate : expired) {
            DispatchOffer offer = offerRepository.findByIdForUpdate(candidate.getId()).orElse(null);
            if (offer != null && offer.getStatus() == OfferStatus.PENDING && !offer.getExpiresAt().isAfter(now)) {
                offer.setStatus(OfferStatus.EXPIRED);
                offer.setRespondedAt(now);
                offerRepository.save(offer);
                enqueueAfterCommit(offer.getOrderId());
                count++;
                log.info("Offer {} for order {} (rider {}) expired; re-enqueueing",
                        offer.getId(), offer.getOrderId(), offer.getRiderId());
            }
        }
        return count;
    }

    @Transactional
    public int recoverPendingOutbox() {
        List<DispatchOutbox> pending = outboxRepository.findTop100ByStatusOrderByCreatedAtAsc("PENDING");
        if (pending.isEmpty()) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        for (DispatchOutbox row : pending) {
            dispatchQueue.enqueue(row.getOrderId());
            row.setStatus("DISPATCHED");
            row.setDispatchedAt(now);
            outboxRepository.save(row);
        }
        return pending.size();
    }

    @Transactional
    public Set<String> evictOfflineRiders() {
        Set<String> evictedFromStore = locationStore.evictOfflineRiders(riderOfflineSeconds);
        LocalDateTime cutoff = LocalDateTime.now().minusSeconds(riderOfflineSeconds);
        int dbUpdated = riderProfileRepository.markOfflineBefore(cutoff);
        if (!evictedFromStore.isEmpty() || dbUpdated > 0) {
            log.debug("Marked riders offline: storeEvicted={}, dbUpdated={}", evictedFromStore.size(), dbUpdated);
        }
        return evictedFromStore;
    }

    private CandidateSelection findBestCandidate(
            Order order,
            double pickupLat,
            double pickupLng,
            Set<String> excludedRiderIds,
            double surgeFactor,
            boolean ignoreHistory
    ) {
        double radius = initialRadiusKm;
        if (surgeFactor > 1.5) {
            radius = Math.min(maxRadiusKm, radius * 1.5);
        }
        LocalDateTime offlineCutoff = LocalDateTime.now().minusSeconds(riderOfflineSeconds);

        while (radius <= maxRadiusKm) {
            List<RiderLocation> nearby = locationStore.findNearby(pickupLat, pickupLng, radius, 50);
            if (!nearby.isEmpty()) {
                List<String> ids = nearby.stream().map(RiderLocation::riderId).toList();
                Map<String, RiderProfile> profiles = riderProfileRepository.findAllById(ids).stream()
                        .collect(Collectors.toMap(RiderProfile::getRiderId, r -> r));

                CandidateSelection best = null;
                for (RiderLocation loc : nearby) {
                    if (!ignoreHistory && excludedRiderIds.contains(loc.riderId())) {
                        continue;
                    }
                    RiderProfile profile = profiles.get(loc.riderId());
                    if (profile == null) {
                        continue;
                    }
                    if (!profile.isOnline() || (profile.getLastSeenAt() != null && profile.getLastSeenAt().isBefore(offlineCutoff))) {
                        continue;
                    }
                    if (profile.getActiveOrders() >= profile.getCapacity()) {
                        continue;
                    }

                    double distKm = loc.distanceKm() != null
                            ? loc.distanceKm()
                            : GeoUtils.haversineKm(pickupLat, pickupLng, loc.lat(), loc.lng());

                    // Bonus: route-compatible batching check
                    boolean batched = false;
                    if (profile.getActiveOrders() > 0) {
                        batched = isRouteBatchCompatible(profile.getRiderId(), order);
                        if (!batched && surgeFactor <= 2.0) {
                            // Prefer unbatched or route-compatible riders unless surge is extreme
                            continue;
                        }
                    }

                    // Surge-aware scoring: lower penalty for loaded riders during surge
                    double loadPenalty = surgeFactor > 1.5 ? 0.25 : 0.9;
                    double batchBonus = batched ? -0.4 : 0.0;
                    double score = distKm + (loadPenalty * profile.getActiveOrders()) + batchBonus;

                    if (best == null || score < best.score) {
                        best = new CandidateSelection(loc.riderId(), distKm, batched, score);
                    }
                }
                if (best != null) {
                    return best;
                }
            }
            if (radius >= maxRadiusKm) {
                break;
            }
            radius = Math.min(maxRadiusKm, radius * 2.0);
        }
        return null;
    }

    private boolean isRouteBatchCompatible(String riderId, Order candidate) {
        if (candidate.getPickupLat() == null || candidate.getDropoffLat() == null) {
            return false;
        }
        List<Order> active = orderRepository.findByRiderIdAndStatusIn(riderId, ACTIVE_ORDER_STATUSES);
        for (Order existing : active) {
            if (existing.getPickupLat() == null || existing.getDropoffLat() == null) {
                continue;
            }
            double pickupDist = GeoUtils.haversineKm(
                    existing.getPickupLat(), existing.getPickupLng(),
                    candidate.getPickupLat(), candidate.getPickupLng()
            );
            double dropoffDist = GeoUtils.haversineKm(
                    existing.getDropoffLat(), existing.getDropoffLng(),
                    candidate.getDropoffLat(), candidate.getDropoffLng()
            );
            if (pickupDist <= batchMaxDistanceKm && dropoffDist <= batchMaxDistanceKm) {
                return true;
            }
        }
        return false;
    }

    private void scheduleRetry(String orderId) {
        retryScheduler.schedule(() -> {
            try {
                dispatchQueue.enqueue(orderId);
            } catch (Exception ex) {
                log.debug("Retry enqueue failed for {}: {}", orderId, ex.getMessage());
            }
        }, retryDelayMs, TimeUnit.MILLISECONDS);
    }

    private void enqueueAfterCommit(String orderId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchQueue.enqueue(orderId);
                }
            });
        } else {
            dispatchQueue.enqueue(orderId);
        }
    }

    private void emitOrderAssignedAfterCommit(Order order, String riderId, Double rLat, Double rLng) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_id", order.getId());
        payload.put("status", order.getStatus().name());
        payload.put("rider_id", riderId);
        payload.put("eta_seconds", order.getEtaSeconds());
        payload.put("batched", order.isBatched());
        if (rLat != null && rLng != null) {
            payload.put("rider_location", Map.of("lat", rLat, "lng", rLng));
        }
        payload.put("ts", Instant.now().toString());

        Runnable emit = () -> trackingHub.publish(order.getId(), "order_assigned", payload);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    emit.run();
                }
            });
        } else {
            emit.run();
        }
    }

    private Map<String, Object> buildAcceptResponse(DispatchOffer offer, Order order) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("offer_id", offer.getId());
        resp.put("order_id", order.getId());
        resp.put("rider_id", offer.getRiderId());
        resp.put("status", offer.getStatus().name());
        resp.put("batched", offer.isBatched());
        resp.put("order", OrderResponse.from(order));
        return resp;
    }

    private record CandidateSelection(String riderId, double distanceKm, boolean batched, double score) {
    }
}
