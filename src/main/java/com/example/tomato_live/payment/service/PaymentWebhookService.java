package com.example.tomato_live.payment.service;

import com.example.tomato_live.common.exception.ApiException;
import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.entity.PaymentStatus;
import com.example.tomato_live.order.repository.OrderRepository;
import com.example.tomato_live.payment.entity.PaymentEvent;
import com.example.tomato_live.payment.repository.PaymentEventRepository;
import com.example.tomato_live.tracking.service.TrackingHub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class PaymentWebhookService {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookService.class);
    private static final String HMAC_SHA256 = "HmacSHA256";

    private final String webhookSecret;
    private final long toleranceSeconds;
    private final PaymentEventRepository paymentEventRepository;
    private final OrderRepository orderRepository;
    private final TrackingHub trackingHub;
    private final ObjectMapper objectMapper;

    public PaymentWebhookService(
            @Value("${tomato.payments.webhook-secret}") String webhookSecret,
            @Value("${tomato.payments.webhook-tolerance-seconds:300}") long toleranceSeconds,
            PaymentEventRepository paymentEventRepository,
            OrderRepository orderRepository,
            TrackingHub trackingHub,
            ObjectMapper objectMapper
    ) {
        this.webhookSecret = webhookSecret;
        this.toleranceSeconds = toleranceSeconds;
        this.paymentEventRepository = paymentEventRepository;
        this.orderRepository = orderRepository;
        this.trackingHub = trackingHub;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public Map<String, Object> processWebhook(byte[] rawBodyBytes, String signatureHeader) {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            throw ApiException.unauthorized("Webhook secret is not configured");
        }
        String rawBody = new String(rawBodyBytes, StandardCharsets.UTF_8);

        // 1. Parse and verify X-Signature header: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
        long signatureTimestamp = verifySignatureAndTimestamp(rawBody, signatureHeader);

        // 2. Parse JSON payload
        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (Exception ex) {
            throw ApiException.badRequest("Invalid JSON webhook payload");
        }

        String eventId = textOrNull(root, "id");
        String eventType = textOrNull(root, "type");
        JsonNode data = root.path("data");
        String rawOrderId = textOrNull(data, "order_id");
        if (rawOrderId == null) {
            rawOrderId = textOrNull(data, "orderId");
        }
        final String orderId = rawOrderId;
        JsonNode amountNode = data.path("amount");

        if (eventId == null || eventType == null || orderId == null || amountNode.isMissingNode() || !amountNode.isNumber()) {
            throw ApiException.badRequest("Webhook payload must include id, type, data.order_id, and numeric data.amount");
        }

        BigDecimal amount = amountNode.decimalValue();

        // 3. Idempotency check on event_id
        if (paymentEventRepository.existsByEventId(eventId)) {
            log.info("Duplicate payment webhook ignored: eventId={}", eventId);
            return Map.of(
                    "status", "duplicate",
                    "event_id", eventId,
                    "order_id", orderId
            );
        }

        // 4. Lock order and validate
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found: " + orderId));

        if (amount.compareTo(order.getTotal()) != 0) {
            throw ApiException.badRequest("Payment amount " + amount + " does not match order total " + order.getTotal());
        }

        // 5. Persist event row first (unique constraint defends against concurrent duplicate webhook deliveries)
        PaymentEvent event = new PaymentEvent();
        event.setEventId(eventId);
        event.setEventType(eventType);
        event.setOrderId(orderId);
        event.setAmount(amount);
        event.setSignatureTimestamp(signatureTimestamp);
        try {
            paymentEventRepository.saveAndFlush(event);
        } catch (DataIntegrityViolationException ex) {
            log.info("Concurrent duplicate payment webhook ignored: eventId={}", eventId);
            return Map.of(
                    "status", "duplicate",
                    "event_id", eventId,
                    "order_id", orderId
            );
        }

        // 6. Apply payment state change
        if ("payment.succeeded".equals(eventType)) {
            order.setPaymentStatus(PaymentStatus.SUCCEEDED);
            if (order.getPaidAt() == null) {
                order.setPaidAt(LocalDateTime.now());
            }
            orderRepository.save(order);

            Map<String, Object> ssePayload = new LinkedHashMap<>();
            ssePayload.put("order_id", order.getId());
            ssePayload.put("payment_status", order.getPaymentStatus().name());
            ssePayload.put("status", order.getStatus().name());
            ssePayload.put("amount", amount);
            ssePayload.put("ts", Instant.now().toString());
            trackingHub.publish(order.getId(), "payment_succeeded", ssePayload);
        } else if ("payment.failed".equals(eventType)) {
            if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                order.setPaymentStatus(PaymentStatus.FAILED);
                orderRepository.save(order);
            }
        }

        return Map.of(
                "status", "processed",
                "event_id", eventId,
                "order_id", orderId,
                "payment_status", order.getPaymentStatus().name()
        );
    }

    public long verifySignatureAndTimestamp(String rawBody, String signatureHeader) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw ApiException.unauthorized("Missing X-Signature header");
        }

        String timestampStr = null;
        String providedSig = null;

        String[] parts = signatureHeader.split(",");
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                timestampStr = trimmed.substring(2).trim();
            } else if (trimmed.startsWith("v1=")) {
                providedSig = trimmed.substring(3).trim();
            }
        }

        if (timestampStr == null || providedSig == null || timestampStr.isEmpty() || providedSig.isEmpty()) {
            throw ApiException.unauthorized("Malformed X-Signature header");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampStr);
        } catch (NumberFormatException ex) {
            throw ApiException.unauthorized("Invalid timestamp in X-Signature header");
        }

        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - timestamp) > toleranceSeconds) {
            throw ApiException.unauthorized("Webhook signature timestamp expired (replay protection)");
        }

        String signedPayload = timestamp + "." + rawBody;
        String expectedSig = computeHmacSha256Hex(webhookSecret, signedPayload);

        byte[] expectedBytes = expectedSig.getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = providedSig.toLowerCase().getBytes(StandardCharsets.UTF_8);

        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw ApiException.unauthorized("Invalid webhook signature");
        }

        return timestamp;
    }

    public static String computeHmacSha256Hex(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256));
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 signature", ex);
        }
    }

    private String textOrNull(JsonNode node, String field) {
        if (node == null || node.isMissingNode()) {
            return null;
        }
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text.isBlank() ? null : text;
    }
}
