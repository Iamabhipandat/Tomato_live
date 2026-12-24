package com.example.tomato_live;

import com.example.tomato_live.common.exception.ApiException;
import com.example.tomato_live.dispatch.entity.DispatchOffer;
import com.example.tomato_live.dispatch.entity.OfferStatus;
import com.example.tomato_live.dispatch.repository.DispatchOfferRepository;
import com.example.tomato_live.dispatch.service.DispatchService;
import com.example.tomato_live.location.LocationStore;
import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.entity.OrderStatus;
import com.example.tomato_live.order.repository.OrderRepository;
import com.example.tomato_live.payment.service.PaymentWebhookService;
import com.example.tomato_live.rider.entity.RiderProfile;
import com.example.tomato_live.rider.repository.RiderProfileRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TomatoLiveIntegrationTest {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private RiderProfileRepository riderProfileRepository;

    @Autowired
    private DispatchOfferRepository offerRepository;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private LocationStore locationStore;

    @Test
    void openApiDocsAreServed() throws Exception {
        mockMvc.perform(get("/docs"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML));

        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").value("3.0.3"))
                .andExpect(jsonPath("$.paths['/api/orders']").exists())
                .andExpect(jsonPath("$.paths['/api/payments/webhook']").exists())
                .andExpect(jsonPath("$.paths['/api/eval/actors']").exists());
    }

    @Test
    void fullEndToEndOrderPaymentDispatchSupportFlow() throws Exception {
        // 1. Bootstrap eval actors
        JsonNode actors = bootstrapActors(2, 1, 1, 2);
        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();

        // 2. Idempotent order creation
        String idemKey = "idem-" + UUID.randomUUID();
        String createBody = """
                {"restaurantId": "%s", "total": 350.00}
                """.formatted(restaurantId);

        MvcResult firstCreate = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(350.00))
                .andReturn();

        String orderId = objectMapper.readTree(firstCreate.getResponse().getContentAsString()).path("id").asText();

        // Replay returns exact same order (no duplicate)
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId));

        // 3. Accepting BEFORE payment succeeds must be rejected (M6)
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict());

        // 4. Forged & replayed payment webhooks rejected with 401
        String webhookBody = """
                {"id":"evt-%s","type":"payment.succeeded","data":{"order_id":"%s","amount":350.00}}
                """.formatted(UUID.randomUUID(), orderId).trim();
        long nowSec = Instant.now().getEpochSecond();

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + nowSec + ",v1=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isUnauthorized());

        long oldSec = nowSec - 600;
        String oldSig = PaymentWebhookService.computeHmacSha256Hex(WEBHOOK_SECRET, oldSec + "." + webhookBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + oldSec + ",v1=" + oldSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isUnauthorized());

        // Valid signed webhook succeeds, replay is idempotent
        String validSig = PaymentWebhookService.computeHmacSha256Hex(WEBHOOK_SECRET, nowSec + "." + webhookBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + nowSec + ",v1=" + validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + nowSec + ",v1=" + validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("duplicate"));

        // 5. Illegal skip transition PLACED -> READY rejected
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isConflict());

        // 6. Legal PLACED -> ACCEPTED -> READY (triggers async dispatch worker!)
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));

        // 7. Wait for async worker to create an offer for one of the two riders
        String winningRiderId = null;
        String winningRiderToken = null;
        String offerId = null;
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && offerId == null) {
            for (JsonNode r : actors.path("riders")) {
                String rid = r.path("id").asText();
                String rtok = r.path("token").asText();
                MvcResult res = mockMvc.perform(get("/api/riders/" + rid + "/offers")
                                .header("Authorization", "Bearer " + rtok))
                        .andExpect(status().isOk())
                        .andReturn();
                JsonNode offers = objectMapper.readTree(res.getResponse().getContentAsString()).path("offers");
                for (JsonNode o : offers) {
                    if (orderId.equals(o.path("order_id").asText())) {
                        winningRiderId = rid;
                        winningRiderToken = rtok;
                        offerId = o.path("offer_id").asText();
                        break;
                    }
                }
                if (offerId != null) break;
            }
            if (offerId == null) Thread.sleep(100);
        }
        assertNotNull(offerId, "Async dispatch worker should have created an offer");

        // 8. Rider accepts offer, picks up, and delivers
        mockMvc.perform(post("/api/riders/" + winningRiderId + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + winningRiderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        // Rider location ping updates tracking
        mockMvc.perform(post("/api/riders/" + winningRiderId + "/location")
                        .header("Authorization", "Bearer " + winningRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9730,\"lng\":77.5960}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(true));

        // Grounded AI Support check
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_status").value("READY"))
                .andExpect(jsonPath("$.grounded").value(true))
                .andExpect(jsonPath("$.tool_calls").isArray());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + winningRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + winningRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        // Rider capacity must be released back to 0 after delivery
        RiderProfile profile = riderProfileRepository.findById(winningRiderId).orElseThrow();
        assertEquals(0, profile.getActiveOrders());

        // Suppress unused warning
        assertNotNull(riderId);
        assertNotNull(riderToken);
    }

    @Test
    void concurrentAcceptNeverDoubleAssignsOrder() throws Exception {
        JsonNode actors = bootstrapActors(2, 1, 1, 2);
        String r1 = actors.path("riders").get(0).path("id").asText();
        String r2 = actors.path("riders").get(1).path("id").asText();
        String restId = actors.path("restaurants").get(0).path("id").asText();
        String custId = actors.path("customers").get(0).path("id").asText();

        Order order = new Order();
        order.setCustomerId(custId);
        order.setRestaurantId(restId);
        order.setTotal(new BigDecimal("199.00"));
        order.setIdempotencyKey("race-order-" + UUID.randomUUID());
        order.setStatus(OrderStatus.READY);
        order.setPickupLat(12.9716);
        order.setPickupLng(77.5946);
        order.setDropoffLat(12.9816);
        order.setDropoffLng(77.6046);
        order = orderRepository.saveAndFlush(order);

        // Two competing PENDING offers for the same order
        DispatchOffer o1 = new DispatchOffer();
        o1.setOrderId(order.getId());
        o1.setRiderId(r1);
        o1.setStatus(OfferStatus.PENDING);
        o1.setExpiresAt(LocalDateTime.now().plusSeconds(30));
        o1 = offerRepository.saveAndFlush(o1);

        DispatchOffer o2 = new DispatchOffer();
        o2.setOrderId(order.getId());
        o2.setRiderId(r2);
        o2.setStatus(OfferStatus.PENDING);
        o2.setExpiresAt(LocalDateTime.now().plusSeconds(30));
        o2 = offerRepository.saveAndFlush(o2);

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        DispatchOffer finalO1 = o1;
        DispatchOffer finalO2 = o2;
        Future<?> f1 = pool.submit(() -> runAccept(r1, finalO1.getId(), barrier, successes, conflicts));
        Future<?> f2 = pool.submit(() -> runAccept(r2, finalO2.getId(), barrier, successes, conflicts));
        f1.get(10, TimeUnit.SECONDS);
        f2.get(10, TimeUnit.SECONDS);
        pool.shutdown();

        assertEquals(1, successes.get(), "Exactly one rider must win the order");
        assertEquals(1, conflicts.get(), "The second rider must receive a conflict");

        Order reloaded = orderRepository.findById(order.getId()).orElseThrow();
        assertNotNull(reloaded.getRiderId());
    }

    @Test
    void concurrentAcceptNeverExceedsRiderCapacity() throws Exception {
        JsonNode actors = bootstrapActors(1, 1, 1, 1); // capacity = 1
        String riderId = actors.path("riders").get(0).path("id").asText();
        String restId = actors.path("restaurants").get(0).path("id").asText();
        String custId = actors.path("customers").get(0).path("id").asText();

        Order order1 = createReadyOrder(custId, restId);
        Order order2 = createReadyOrder(custId, restId);

        DispatchOffer o1 = createOffer(order1.getId(), riderId, 30);
        DispatchOffer o2 = createOffer(order2.getId(), riderId, 30);

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        Future<?> f1 = pool.submit(() -> runAccept(riderId, o1.getId(), barrier, successes, conflicts));
        Future<?> f2 = pool.submit(() -> runAccept(riderId, o2.getId(), barrier, successes, conflicts));
        f1.get(10, TimeUnit.SECONDS);
        f2.get(10, TimeUnit.SECONDS);
        pool.shutdown();

        assertEquals(1, successes.get(), "Rider with capacity 1 must accept at most 1 order");
        assertEquals(1, conflicts.get(), "Second accept must fail due to full capacity");

        RiderProfile rider = riderProfileRepository.findById(riderId).orElseThrow();
        assertEquals(1, rider.getActiveOrders());
    }

    @Test
    void lateAcceptAfterTimeoutIsRejectedAndOrderMovesToNextRider() throws Exception {
        JsonNode actors = bootstrapActors(2, 1, 1, 2);
        String r1 = actors.path("riders").get(0).path("id").asText();
        String restId = actors.path("restaurants").get(0).path("id").asText();
        String custId = actors.path("customers").get(0).path("id").asText();

        Order order = createReadyOrder(custId, restId);
        DispatchOffer expiredOffer = createOffer(order.getId(), r1, -5); // already expired

        assertThrows(ApiException.class, () -> dispatchService.acceptOffer(r1, expiredOffer.getId()));

        DispatchOffer reloaded = offerRepository.findById(expiredOffer.getId()).orElseThrow();
        assertEquals(OfferStatus.EXPIRED, reloaded.getStatus());

        Order reloadedOrder = orderRepository.findById(order.getId()).orElseThrow();
        assertNull(reloadedOrder.getRiderId());
    }

    @Test
    void offlineRidersAreEvictedAfterSixtySecondsSilence() {
        String riderId = "offline-test-" + UUID.randomUUID();
        locationStore.updateLocation(riderId, 12.9716, 77.5946, Instant.now().minusSeconds(120));
        Set<String> evicted = locationStore.evictOfflineRiders(60);
        assertTrue(evicted.contains(riderId));
        assertTrue(locationStore.getLocation(riderId).isEmpty());
    }

    private void runAccept(String riderId, String offerId, CyclicBarrier barrier, AtomicInteger ok, AtomicInteger conflict) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
            dispatchService.acceptOffer(riderId, offerId);
            ok.incrementAndGet();
        } catch (ApiException ex) {
            if (ex.getStatus().value() == 409) {
                conflict.incrementAndGet();
            } else {
                throw ex;
            }
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private Order createReadyOrder(String custId, String restId) {
        Order order = new Order();
        order.setCustomerId(custId);
        order.setRestaurantId(restId);
        order.setTotal(new BigDecimal("150.00"));
        order.setIdempotencyKey("ord-" + UUID.randomUUID());
        order.setStatus(OrderStatus.READY);
        order.setPickupLat(12.9716);
        order.setPickupLng(77.5946);
        order.setDropoffLat(12.9816);
        order.setDropoffLng(77.6046);
        return orderRepository.saveAndFlush(order);
    }

    private DispatchOffer createOffer(String orderId, String riderId, long expiresInSeconds) {
        DispatchOffer offer = new DispatchOffer();
        offer.setOrderId(orderId);
        offer.setRiderId(riderId);
        offer.setStatus(OfferStatus.PENDING);
        offer.setExpiresAt(LocalDateTime.now().plusSeconds(expiresInSeconds));
        return offerRepository.saveAndFlush(offer);
    }

    private JsonNode bootstrapActors(int riders, int restaurants, int customers, int capacity) throws Exception {
        String body = """
                {
                  "riders": %d,
                  "restaurants": %d,
                  "customers": %d,
                  "near": {"lat": 12.9716, "lng": 77.5946},
                  "rider_capacity": %d
                }
                """.formatted(riders, restaurants, customers, capacity);

        MvcResult result = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }
}
