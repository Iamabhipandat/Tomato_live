package com.example.tomato_live.order.service;

import com.example.tomato_live.auth.security.UserPrincipal;
import com.example.tomato_live.common.exception.ApiException;
import com.example.tomato_live.dispatch.entity.DispatchOutbox;
import com.example.tomato_live.dispatch.entity.OfferStatus;
import com.example.tomato_live.dispatch.queue.DispatchQueue;
import com.example.tomato_live.dispatch.repository.DispatchOfferRepository;
import com.example.tomato_live.dispatch.repository.DispatchOutboxRepository;
import com.example.tomato_live.location.LocationStore;
import com.example.tomato_live.location.RiderLocation;
import com.example.tomato_live.order.dto.CreateOrderRequest;
import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.entity.OrderStatus;
import com.example.tomato_live.order.entity.PaymentStatus;
import com.example.tomato_live.order.repository.OrderRepository;
import com.example.tomato_live.rider.repository.RiderProfileRepository;
import com.example.tomato_live.tracking.service.EtaService;
import com.example.tomato_live.tracking.service.TrackingHub;
import com.example.tomato_live.user.entity.User;
import com.example.tomato_live.user.entity.UserRole;
import com.example.tomato_live.user.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = Map.of(
            OrderStatus.PLACED, Set.of(OrderStatus.ACCEPTED, OrderStatus.CANCELLED),
            OrderStatus.ACCEPTED, Set.of(OrderStatus.READY, OrderStatus.CANCELLED),
            OrderStatus.READY, Set.of(OrderStatus.PICKED_UP, OrderStatus.CANCELLED),
            OrderStatus.PICKED_UP, Set.of(OrderStatus.DELIVERED),
            OrderStatus.DELIVERED, Set.of(),
            OrderStatus.CANCELLED, Set.of()
    );

    private final OrderRepository orderRepository;
    private final UserRepository userRepository;
    private final RiderProfileRepository riderProfileRepository;
    private final DispatchOfferRepository dispatchOfferRepository;
    private final DispatchOutboxRepository dispatchOutboxRepository;
    private final DispatchQueue dispatchQueue;
    private final LocationStore locationStore;
    private final TrackingHub trackingHub;
    private final EtaService etaService;
    private final TransactionTemplate readNewTx;
    private final double defaultLat;
    private final double defaultLng;

    public OrderService(
            OrderRepository orderRepository,
            UserRepository userRepository,
            RiderProfileRepository riderProfileRepository,
            DispatchOfferRepository dispatchOfferRepository,
            DispatchOutboxRepository dispatchOutboxRepository,
            DispatchQueue dispatchQueue,
            LocationStore locationStore,
            TrackingHub trackingHub,
            EtaService etaService,
            PlatformTransactionManager txManager,
            @Value("${tomato.defaults.lat:12.9716}") double defaultLat,
            @Value("${tomato.defaults.lng:77.5946}") double defaultLng
    ) {
        this.orderRepository = orderRepository;
        this.userRepository = userRepository;
        this.riderProfileRepository = riderProfileRepository;
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.dispatchOutboxRepository = dispatchOutboxRepository;
        this.dispatchQueue = dispatchQueue;
        this.locationStore = locationStore;
        this.trackingHub = trackingHub;
        this.etaService = etaService;
        this.readNewTx = new TransactionTemplate(txManager);
        this.readNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.defaultLat = defaultLat;
        this.defaultLng = defaultLng;
    }

    public record CreateOrderResult(Order order, boolean created) {
    }

    public CreateOrderResult createOrder(String customerId, CreateOrderRequest request, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
        String trimmedKey = idempotencyKey.trim();

        // Fast idempotency lookup
        Optional<Order> existing = orderRepository.findByIdempotencyKey(trimmedKey);
        if (existing.isPresent()) {
            return new CreateOrderResult(validateIdempotentReplay(existing.get(), customerId, request), false);
        }

        try {
            Order saved = readNewTx.execute(status -> {
                Order order = new Order();
                order.setCustomerId(customerId);
                order.setRestaurantId(request.restaurantId().trim());
                order.setTotal(request.total());
                order.setIdempotencyKey(trimmedKey);
                order.setStatus(OrderStatus.PLACED);
                order.setPaymentStatus(PaymentStatus.PENDING);

                // Resolve pickup/dropoff coordinates from request, restaurant/customer profiles, or defaults
                double[] pickup = resolvePickupCoords(request);
                double[] dropoff = resolveDropoffCoords(request, customerId, pickup);
                order.setPickupLat(pickup[0]);
                order.setPickupLng(pickup[1]);
                order.setDropoffLat(dropoff[0]);
                order.setDropoffLng(dropoff[1]);
                order.setEtaSeconds(etaService.calculateEtaSeconds(order, null, null));

                return orderRepository.saveAndFlush(order);
            });
            return new CreateOrderResult(saved, true);
        } catch (DataIntegrityViolationException ex) {
            // Concurrent duplicate request hit the unique idempotency_key constraint: fetch winning order
            Order winner = readNewTx.execute(status ->
                    orderRepository.findByIdempotencyKey(trimmedKey)
                            .orElseThrow(() -> ApiException.conflict("Order creation conflict; please retry"))
            );
            return new CreateOrderResult(validateIdempotentReplay(winner, customerId, request), false);
        }
    }

    private Order validateIdempotentReplay(Order existing, String customerId, CreateOrderRequest request) {
        if (!Objects.equals(existing.getCustomerId(), customerId)) {
            throw ApiException.conflict("Idempotency-Key already used by a different customer");
        }
        if (!Objects.equals(existing.getRestaurantId(), request.restaurantId().trim())
                || existing.getTotal().compareTo(request.total()) != 0) {
            throw ApiException.conflict("Idempotency-Key already used with a different request payload");
        }
        return existing;
    }

    @Transactional(readOnly = true)
    public Order getOrderForPrincipal(String orderId, UserPrincipal principal) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found: " + orderId));
        assertCanViewOrder(order, principal);
        return order;
    }

    @Transactional(readOnly = true)
    public Order getOrder(String orderId) {
        return orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found: " + orderId));
    }

    @Transactional
    public Order updateStatus(String orderId, OrderStatus targetStatus, String reason, UserPrincipal principal) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found: " + orderId));

        OrderStatus current = order.getStatus();
        if (current == targetStatus) {
            return order;
        }

        // 1. Validate state machine transition
        Set<OrderStatus> allowed = ALLOWED_TRANSITIONS.getOrDefault(current, Set.of());
        if (!allowed.contains(targetStatus)) {
            throw ApiException.conflict(
                    "Illegal status transition from " + current + " to " + targetStatus
            );
        }

        // 2. Role and ownership checks
        authorizeStatusChange(order, targetStatus, principal);

        // 3. Business invariants
        LocalDateTime now = LocalDateTime.now();
        switch (targetStatus) {
            case ACCEPTED -> {
                if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                    throw ApiException.conflict("Order cannot be accepted until payment succeeds");
                }
                order.setAcceptedAt(now);
            }
            case READY -> {
                order.setReadyAt(now);
                // Queue async dispatch via transactional outbox + afterCommit push (NEVER inside HTTP request!)
                DispatchOutbox outbox = new DispatchOutbox();
                outbox.setOrderId(order.getId());
                outbox.setStatus("PENDING");
                DispatchOutbox savedOutbox = dispatchOutboxRepository.save(outbox);
                enqueueAfterCommit(order.getId(), savedOutbox.getId());
            }
            case PICKED_UP -> {
                if (order.getRiderId() == null) {
                    throw ApiException.conflict("Order cannot be picked up before a rider is assigned");
                }
                order.setPickedUpAt(now);
            }
            case DELIVERED -> {
                if (order.getRiderId() == null) {
                    throw ApiException.conflict("Order cannot be delivered without an assigned rider");
                }
                order.setDeliveredAt(now);
                order.setEtaSeconds(0);
                releaseRiderCapacity(order.getRiderId());
            }
            case CANCELLED -> {
                order.setCancelledAt(now);
                order.setCancellationReason(reason);
                order.setEtaSeconds(0);
                dispatchOfferRepository.cancelAllPendingForOrder(order.getId(), now);
                if (order.getRiderId() != null) {
                    releaseRiderCapacity(order.getRiderId());
                }
            }
            default -> throw ApiException.badRequest("Unsupported target status: " + targetStatus);
        }

        order.setStatus(targetStatus);
        if (order.getRiderId() != null && targetStatus != OrderStatus.DELIVERED && targetStatus != OrderStatus.CANCELLED) {
            Optional<RiderLocation> loc = locationStore.getLocation(order.getRiderId());
            order.setEtaSeconds(etaService.calculateEtaSeconds(
                    order,
                    loc.map(RiderLocation::lat).orElse(null),
                    loc.map(RiderLocation::lng).orElse(null)
            ));
        }

        Order saved = orderRepository.save(order);
        publishStatusEventAfterCommit(saved, current, targetStatus);
        return saved;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> buildTrackingSnapshot(Order order) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("order_id", order.getId());
        snapshot.put("status", order.getStatus().name());
        snapshot.put("payment_status", order.getPaymentStatus().name());
        snapshot.put("rider_id", order.getRiderId());
        snapshot.put("eta_seconds", order.getEtaSeconds());
        snapshot.put("pickup", coordMap(order.getPickupLat(), order.getPickupLng()));
        snapshot.put("dropoff", coordMap(order.getDropoffLat(), order.getDropoffLng()));
        if (order.getRiderId() != null) {
            locationStore.getLocation(order.getRiderId()).ifPresent(loc -> {
                snapshot.put("rider_location", Map.of(
                        "lat", loc.lat(),
                        "lng", loc.lng(),
                        "updated_at", loc.updatedAt().toString()
                ));
            });
        }
        snapshot.put("ts", Instant.now().toString());
        return snapshot;
    }

    public void assertCanViewOrder(Order order, UserPrincipal principal) {
        if (principal.hasRole(UserRole.ADMIN)) {
            return;
        }
        String uid = principal.userIdAsString();
        if (principal.hasRole(UserRole.CUSTOMER) && uid.equals(order.getCustomerId())) {
            return;
        }
        if (principal.hasRole(UserRole.RESTAURANT) && uid.equals(order.getRestaurantId())) {
            return;
        }
        if (principal.hasRole(UserRole.RIDER)) {
            if (uid.equals(order.getRiderId())) {
                return;
            }
            boolean hasOffer = dispatchOfferRepository.existsByOrderIdAndRiderIdAndStatus(
                    order.getId(), uid, OfferStatus.PENDING
            );
            if (hasOffer) {
                return;
            }
        }
        throw ApiException.forbidden("You do not have permission to access this order");
    }

    private void authorizeStatusChange(Order order, OrderStatus targetStatus, UserPrincipal principal) {
        if (principal.hasRole(UserRole.ADMIN)) {
            return;
        }
        String uid = principal.userIdAsString();
        System.out.println("DEBUG userId = " + uid);
        System.out.println("DEBUG restaurantId = " + order.getRestaurantId());
        System.out.println("DEBUG hasRestaurantRole = " + principal.hasRole(UserRole.RESTAURANT));
        switch (targetStatus) {
            case ACCEPTED, READY -> {
                if (!principal.hasRole(UserRole.RESTAURANT) || !uid.equals(order.getRestaurantId())) {
                    throw ApiException.forbidden("Only the restaurant owning this order can mark it " + targetStatus);
                }
            }
            case PICKED_UP, DELIVERED -> {
                if (!principal.hasRole(UserRole.RIDER) || !uid.equals(order.getRiderId())) {
                    throw ApiException.forbidden("Only the assigned rider can mark this order " + targetStatus);
                }
            }
            case CANCELLED -> {
                boolean isCustomerOwner = principal.hasRole(UserRole.CUSTOMER)
                        && uid.equals(order.getCustomerId())
                        && (order.getStatus() == OrderStatus.PLACED || order.getStatus() == OrderStatus.ACCEPTED);
                boolean isRestaurantOwner = principal.hasRole(UserRole.RESTAURANT)
                        && uid.equals(order.getRestaurantId());
                if (!isCustomerOwner && !isRestaurantOwner) {
                    throw ApiException.forbidden("You do not have permission to cancel this order in status " + order.getStatus());
                }
            }
            default -> throw ApiException.forbidden("Not authorized for status transition to " + targetStatus);
        }
    }

    private void releaseRiderCapacity(String riderId) {
        riderProfileRepository.findByIdForUpdate(riderId).ifPresent(rider -> {
            if (rider.getActiveOrders() > 0) {
                rider.setActiveOrders(rider.getActiveOrders() - 1);
                riderProfileRepository.save(rider);
            }
        });
    }

    private void enqueueAfterCommit(String orderId, String outboxId) {
        Runnable task = () -> {
            try {
                dispatchQueue.enqueue(orderId);
                dispatchOutboxRepository.findById(outboxId).ifPresent(row -> {
                    row.setStatus("DISPATCHED");
                    row.setDispatchedAt(LocalDateTime.now());
                    dispatchOutboxRepository.save(row);
                });
            } catch (Exception ex) {
                // Outbox row stays PENDING so DispatchWorker recovery job will re-enqueue it
                log.warn("Immediate dispatch enqueue failed for order {}; outbox {} will recover: {}",
                        orderId, outboxId, ex.getMessage());
            }
        };

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private void publishStatusEventAfterCommit(Order order, OrderStatus previous, OrderStatus current) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_id", order.getId());
        payload.put("previous_status", previous.name());
        payload.put("status", current.name());
        payload.put("payment_status", order.getPaymentStatus().name());
        payload.put("rider_id", order.getRiderId());
        payload.put("eta_seconds", order.getEtaSeconds());
        payload.put("ts", Instant.now().toString());

        Runnable emit = () -> trackingHub.publish(order.getId(), "status_changed", payload);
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

    private double[] resolvePickupCoords(CreateOrderRequest request) {
        if (request.pickupLat() != null && request.pickupLng() != null) {
            return new double[]{request.pickupLat(), request.pickupLng()};
        }
        try {
            Long restUserId = Long.parseLong(request.restaurantId().trim());
            Optional<User> restUser = userRepository.findById(restUserId);
            if (restUser.isPresent() && restUser.get().getLat() != null && restUser.get().getLng() != null) {
                return new double[]{restUser.get().getLat(), restUser.get().getLng()};
            }
        } catch (NumberFormatException ignored) {
            // Non-numeric restaurantId: use city default coords
        }
        return new double[]{defaultLat, defaultLng};
    }

    private double[] resolveDropoffCoords(CreateOrderRequest request, String customerId, double[] pickup) {
        if (request.dropoffLat() != null && request.dropoffLng() != null) {
            return new double[]{request.dropoffLat(), request.dropoffLng()};
        }
        try {
            Long custUserId = Long.parseLong(customerId);
            Optional<User> custUser = userRepository.findById(custUserId);
            if (custUser.isPresent() && custUser.get().getLat() != null && custUser.get().getLng() != null) {
                return new double[]{custUser.get().getLat(), custUser.get().getLng()};
            }
        } catch (NumberFormatException ignored) {
        }
        // Default dropoff ~1.5 km northeast of pickup
        return new double[]{pickup[0] + 0.01, pickup[1] + 0.01};
    }

    private Map<String, Double> coordMap(Double lat, Double lng) {
        if (lat == null || lng == null) {
            return null;
        }
        return Map.of("lat", lat, "lng", lng);
    }
}
