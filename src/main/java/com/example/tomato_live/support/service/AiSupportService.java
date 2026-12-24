package com.example.tomato_live.support.service;

import com.example.tomato_live.auth.security.UserPrincipal;
import com.example.tomato_live.common.exception.ApiException;
import com.example.tomato_live.dispatch.entity.DispatchOffer;
import com.example.tomato_live.dispatch.entity.OfferStatus;
import com.example.tomato_live.dispatch.repository.DispatchOfferRepository;
import com.example.tomato_live.location.LocationStore;
import com.example.tomato_live.location.RiderLocation;
import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.entity.OrderStatus;
import com.example.tomato_live.order.entity.PaymentStatus;
import com.example.tomato_live.order.repository.OrderRepository;
import com.example.tomato_live.tracking.service.EtaService;
import com.example.tomato_live.user.entity.UserRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Grounded AI customer support powered by Google Gemini function calling (tool use).
 * Executes real order, location, dispatch, and delay-classification tools against live data
 * and never invents an order status. Falls back to deterministic tool execution when
 * GEMINI_API_KEY is absent or the Gemini API is unavailable.
 */
@Service
public class AiSupportService {

    private static final Logger log = LoggerFactory.getLogger(AiSupportService.class);
    private static final int MAX_TOOL_ROUNDS = 5;

    private final OrderRepository orderRepository;
    private final DispatchOfferRepository offerRepository;
    private final LocationStore locationStore;
    private final EtaService etaService;
    private final ObjectMapper objectMapper;
    private final String aiApiKey;
    private final String aiBaseUrl;
    private final String aiModel;
    private final HttpClient httpClient;

    public AiSupportService(
            OrderRepository orderRepository,
            DispatchOfferRepository offerRepository,
            LocationStore locationStore,
            EtaService etaService,
            ObjectMapper objectMapper,
            @Value("${tomato.ai.api-key:}") String aiApiKey,
            @Value("${tomato.ai.base-url:https://generativelanguage.googleapis.com/v1beta}") String aiBaseUrl,
            @Value("${tomato.ai.model:gemini-2.5-flash}") String aiModel
    ) {
        this.orderRepository = orderRepository;
        this.offerRepository = offerRepository;
        this.locationStore = locationStore;
        this.etaService = etaService;
        this.objectMapper = objectMapper;
        this.aiApiKey = aiApiKey;
        this.aiBaseUrl = aiBaseUrl;
        this.aiModel = aiModel;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Transactional
    public Map<String, Object> ask(String orderId, String question, UserPrincipal principal) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found: " + orderId));

        if (!principal.hasRole(UserRole.ADMIN) && !principal.userIdAsString().equals(order.getCustomerId())) {
            throw ApiException.forbidden("You can only ask support about your own orders");
        }

        List<Map<String, Object>> toolTrace = new ArrayList<>();
        Map<String, Map<String, Object>> cachedResults = new HashMap<>();

        String mode = "deterministic_tool_calling";
        String answer = null;

        if (aiApiKey != null && !aiApiKey.isBlank()) {
            answer = runGeminiFunctionCallingLoop(order, question, toolTrace, cachedResults);
            if (answer != null && !answer.isBlank()) {
                mode = "gemini_function_calling";
            }
        }

        // Ensure core verified data and delay classification always exist (for ops + fallback)
        Map<String, Object> statusData = cachedResults.computeIfAbsent("get_order_status", k -> {
            Map<String, Object> res = toolGetOrderStatus(order);
            toolTrace.add(Map.of("tool", k, "result", res));
            return res;
        });
        Map<String, Object> riderData = cachedResults.computeIfAbsent("get_rider_location_and_eta", k -> {
            Map<String, Object> res = toolGetRiderLocationAndEta(order);
            toolTrace.add(Map.of("tool", k, "result", res));
            return res;
        });
        Map<String, Object> dispatchData = cachedResults.computeIfAbsent("get_dispatch_history", k -> {
            Map<String, Object> res = toolGetDispatchHistory(order);
            toolTrace.add(Map.of("tool", k, "result", res));
            return res;
        });
        Map<String, Object> delayData = cachedResults.computeIfAbsent("classify_delay_reason", k -> {
            Map<String, Object> res = toolClassifyDelayReason(order, riderData, dispatchData);
            toolTrace.add(Map.of("tool", k, "result", res));
            return res;
        });

        String delayReason = String.valueOf(delayData.get("delay_reason"));
        order.setDelayReason(delayReason);
        orderRepository.save(order);

        if (answer == null || answer.isBlank()) {
            answer = buildDeterministicAnswer(order, question, statusData, riderData, dispatchData, delayData);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("order_id", order.getId());
        response.put("order_status", order.getStatus().name());
        response.put("payment_status", order.getPaymentStatus().name());
        response.put("delay_reason", delayReason);
        response.put("eta_seconds", riderData.get("eta_seconds"));
        response.put("answer", answer);
        response.put("grounded", true);
        response.put("mode", mode);
        response.put("tool_calls", toolTrace);
        return response;
    }

    /**
     * Real Gemini generateContent function-calling loop.
     * Tools are always executed against the authorization-verified Order instance.
     */
    private String runGeminiFunctionCallingLoop(
            Order order,
            String question,
            List<Map<String, Object>> toolTrace,
            Map<String, Map<String, Object>> cachedResults
    ) {
        try {
            String endpoint = aiBaseUrl.replaceAll("/$", "") + "/models/" + aiModel + ":generateContent";
            String systemPrompt = "You are Tomato Live customer support. "
                    + "For order ID \"" + order.getId() + "\", call the provided tools to inspect live status, rider location/ETA, dispatch history, and delay classification before answering. "
                    + "NEVER invent an order status, rider location, ETA, or delay reason that is not returned by the tools. "
                    + "Always include the exact order status and delay_reason in a concise, helpful response.";

            List<Object> contents = new ArrayList<>();
            contents.add(Map.of(
                    "role", "user",
                    "parts", List.of(Map.of(
                            "text", "Order ID: " + order.getId() + "\nCustomer question: " + question
                    ))
            ));

            List<Map<String, Object>> tools = buildGeminiTools();

            for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("system_instruction", Map.of(
                        "parts", List.of(Map.of("text", systemPrompt))
                ));
                body.put("contents", contents);
                body.put("tools", tools);
                body.put("generationConfig", Map.of("temperature", 0.0));

                String payload = objectMapper.writeValueAsString(body);
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .header("x-goog-api-key", aiApiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    log.warn("Gemini API returned HTTP {}: {}", response.statusCode(), response.body());
                    return null;
                }

                JsonNode root = objectMapper.readTree(response.body());
                JsonNode contentNode = root.path("candidates").path(0).path("content");
                JsonNode partsNode = contentNode.path("parts");
                if (!partsNode.isArray() || partsNode.isEmpty()) {
                    return null;
                }

                List<Map<String, Object>> functionResponseParts = new ArrayList<>();
                StringBuilder textBuilder = new StringBuilder();

                for (JsonNode part : partsNode) {
                    if (part.has("functionCall")) {
                        JsonNode fc = part.path("functionCall");
                        String toolName = fc.path("name").asText("");
                        Map<String, Object> toolResult = executeTool(toolName, order, cachedResults);
                        toolTrace.add(Map.of("tool", toolName, "result", toolResult));

                        Map<String, Object> fnResp = new LinkedHashMap<>();
                        fnResp.put("name", toolName);
                        fnResp.put("response", toolResult);
                        functionResponseParts.add(Map.of("functionResponse", fnResp));
                    } else if (part.has("text")) {
                        if (textBuilder.length() > 0) {
                            textBuilder.append('\n');
                        }
                        textBuilder.append(part.path("text").asText(""));
                    }
                }

                if (functionResponseParts.isEmpty()) {
                    String finalAnswer = textBuilder.toString().trim();
                    return finalAnswer.isEmpty() ? null : finalAnswer;
                }

                // Echo model turn verbatim so any thoughtSignature / metadata is preserved
                Object echoedModelContent = objectMapper.treeToValue(contentNode, Object.class);
                contents.add(echoedModelContent);
                contents.add(Map.of(
                        "role", "user",
                        "parts", functionResponseParts
                ));
            }
            log.warn("Gemini function calling exceeded max tool rounds ({})", MAX_TOOL_ROUNDS);
        } catch (Exception ex) {
            log.warn("Gemini call failed; falling back to deterministic answer: {}", ex.getMessage());
        }
        return null;
    }

    private Map<String, Object> executeTool(
            String toolName,
            Order order,
            Map<String, Map<String, Object>> cachedResults
    ) {
        return switch (toolName) {
            case "get_order_status" ->
                    cachedResults.computeIfAbsent(toolName, k -> toolGetOrderStatus(order));
            case "get_rider_location_and_eta" ->
                    cachedResults.computeIfAbsent(toolName, k -> toolGetRiderLocationAndEta(order));
            case "get_dispatch_history" ->
                    cachedResults.computeIfAbsent(toolName, k -> toolGetDispatchHistory(order));
            case "classify_delay_reason" -> {
                Map<String, Object> r = cachedResults.computeIfAbsent(
                        "get_rider_location_and_eta", k -> toolGetRiderLocationAndEta(order));
                Map<String, Object> d = cachedResults.computeIfAbsent(
                        "get_dispatch_history", k -> toolGetDispatchHistory(order));
                yield cachedResults.computeIfAbsent(toolName, k -> toolClassifyDelayReason(order, r, d));
            }
            default -> Map.of("error", "Unknown tool: " + toolName);
        };
    }

    private List<Map<String, Object>> buildGeminiTools() {
        Map<String, Object> orderIdParam = Map.of(
                "type", "OBJECT",
                "properties", Map.of(
                        "order_id", Map.of(
                                "type", "STRING",
                                "description", "The order ID to inspect"
                        )
                ),
                "required", List.of("order_id")
        );

        List<Map<String, Object>> declarations = List.of(
                Map.of(
                        "name", "get_order_status",
                        "description", "Fetch the authoritative order status, payment status, total, rider ID, and lifecycle timestamps.",
                        "parameters", orderIdParam
                ),
                Map.of(
                        "name", "get_rider_location_and_eta",
                        "description", "Fetch the assigned rider's online state, live GPS coordinates, remaining distance in km, and ETA in seconds.",
                        "parameters", orderIdParam
                ),
                Map.of(
                        "name", "get_dispatch_history",
                        "description", "Fetch dispatch offer statistics including total, pending, expired, declined offers and rider wait time.",
                        "parameters", orderIdParam
                ),
                Map.of(
                        "name", "classify_delay_reason",
                        "description", "Classify the operational delay reason (e.g., ON_TRACK, AWAITING_PAYMENT, RESTAURANT_PREP_DELAY, RIDER_OFFER_TIMEOUT, NO_RIDER_AVAILABLE, RIDER_OFFLINE, TRAFFIC_OR_DISTANCE_DELAY).",
                        "parameters", orderIdParam
                )
        );

        return List.of(Map.of("functionDeclarations", declarations));
    }

    public Map<String, Object> toolGetOrderStatus(Order order) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("order_id", order.getId());
        data.put("status", order.getStatus().name());
        data.put("payment_status", order.getPaymentStatus().name());
        data.put("total", order.getTotal());
        data.put("rider_id", order.getRiderId());
        data.put("created_at", str(order.getCreatedAt()));
        data.put("paid_at", str(order.getPaidAt()));
        data.put("accepted_at", str(order.getAcceptedAt()));
        data.put("ready_at", str(order.getReadyAt()));
        data.put("assigned_at", str(order.getAssignedAt()));
        data.put("picked_up_at", str(order.getPickedUpAt()));
        data.put("delivered_at", str(order.getDeliveredAt()));
        return data;
    }

    public Map<String, Object> toolGetRiderLocationAndEta(Order order) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (order.getRiderId() == null) {
            data.put("rider_assigned", false);
            data.put("rider_online", false);
            data.put("eta_seconds", order.getEtaSeconds());
            return data;
        }
        Optional<RiderLocation> locOpt = locationStore.getLocation(order.getRiderId());
        if (locOpt.isPresent()) {
            RiderLocation loc = locOpt.get();
            Integer eta = etaService.calculateEtaSeconds(order, loc.lat(), loc.lng());
            Double distKm = etaService.distanceToTargetKm(order, loc.lat(), loc.lng());
            data.put("rider_assigned", true);
            data.put("rider_id", order.getRiderId());
            data.put("rider_online", true);
            data.put("lat", loc.lat());
            data.put("lng", loc.lng());
            data.put("distance_km", distKm);
            data.put("eta_seconds", eta);
            data.put("last_ping_at", loc.updatedAt().toString());
        } else {
            data.put("rider_assigned", true);
            data.put("rider_id", order.getRiderId());
            data.put("rider_online", false);
            data.put("eta_seconds", order.getEtaSeconds());
        }
        return data;
    }

    public Map<String, Object> toolGetDispatchHistory(Order order) {
        List<DispatchOffer> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
        long expired = offers.stream().filter(o -> o.getStatus() == OfferStatus.EXPIRED).count();
        long declined = offers.stream().filter(o -> o.getStatus() == OfferStatus.DECLINED).count();
        long pending = offers.stream().filter(o -> o.getStatus() == OfferStatus.PENDING).count();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total_offers", offers.size());
        data.put("pending_offers", pending);
        data.put("expired_offers", expired);
        data.put("declined_offers", declined);
        if (order.getReadyAt() != null && order.getRiderId() == null) {
            long waitSec = Duration.between(order.getReadyAt(), LocalDateTime.now()).getSeconds();
            data.put("waiting_for_rider_seconds", Math.max(0, waitSec));
        } else {
            data.put("waiting_for_rider_seconds", 0);
        }
        return data;
    }

    public Map<String, Object> toolClassifyDelayReason(
            Order order,
            Map<String, Object> riderData,
            Map<String, Object> dispatchData
    ) {
        LocalDateTime now = LocalDateTime.now();
        String reason = "ON_TRACK";
        String detail = "Order is progressing normally.";

        OrderStatus status = order.getStatus();
        long expiredOffers = ((Number) dispatchData.getOrDefault("expired_offers", 0)).longValue();
        long totalOffers = ((Number) dispatchData.getOrDefault("total_offers", 0)).longValue();
        boolean riderOnline = Boolean.TRUE.equals(riderData.get("rider_online"));

        if (status == OrderStatus.CANCELLED) {
            reason = "CANCELLED";
            detail = order.getCancellationReason() != null ? order.getCancellationReason() : "Order was cancelled.";
        } else if (status == OrderStatus.DELIVERED) {
            reason = "DELIVERED";
            detail = "Order has been delivered.";
        } else if (status == OrderStatus.PLACED && order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            reason = "AWAITING_PAYMENT";
            detail = "Order cannot be accepted by the restaurant until payment succeeds.";
        } else if (status == OrderStatus.ACCEPTED && order.getAcceptedAt() != null
                && Duration.between(order.getAcceptedAt(), now).toMinutes() >= 20) {
            reason = "RESTAURANT_PREP_DELAY";
            detail = "Restaurant has been preparing the order for over 20 minutes.";
        } else if (status == OrderStatus.READY && order.getRiderId() == null) {
            if (expiredOffers > 0) {
                reason = "RIDER_OFFER_TIMEOUT";
                detail = expiredOffers + " rider offer(s) timed out; dispatch is searching for the next nearest rider.";
            } else if (totalOffers == 0) {
                reason = "NO_RIDER_AVAILABLE";
                detail = "Food is ready, waiting for an available nearby rider.";
            } else {
                reason = "AWAITING_RIDER_ACCEPTANCE";
                detail = "Food is ready and currently offered to a nearby rider.";
            }
        } else if ((status == OrderStatus.READY || status == OrderStatus.PICKED_UP)
                && order.getRiderId() != null && !riderOnline) {
            reason = "RIDER_OFFLINE";
            detail = "Assigned rider has not sent a location update in over 60 seconds.";
        } else if (status == OrderStatus.PICKED_UP && order.getPickedUpAt() != null
                && Duration.between(order.getPickedUpAt(), now).toMinutes() >= 30) {
            reason = "TRAFFIC_OR_DISTANCE_DELAY";
            detail = "Delivery leg has exceeded 30 minutes since pickup.";
        }

        return Map.of("delay_reason", reason, "detail", detail);
    }

    private String buildDeterministicAnswer(
            Order order,
            String question,
            Map<String, Object> statusData,
            Map<String, Object> riderData,
            Map<String, Object> dispatchData,
            Map<String, Object> delayData
    ) {
        String status = order.getStatus().name();
        String delayReason = String.valueOf(delayData.get("delay_reason"));
        String detail = String.valueOf(delayData.get("detail"));
        Integer etaSec = riderData.get("eta_seconds") instanceof Number n ? n.intValue() : null;
        String etaText = etaSec != null && etaSec > 0
                ? " Estimated arrival is about " + Math.max(1, (int) Math.ceil(etaSec / 60.0)) + " minute(s) (" + etaSec + "s)."
                : "";

        String q = question.toLowerCase();
        boolean askingWhyLate = q.contains("late") || q.contains("delay") || q.contains("why") || q.contains("slow");

        if (askingWhyLate) {
            return String.format(
                    "Your order %s is currently %s (payment: %s). Delay classification: %s — %s%s",
                    order.getId(), status, order.getPaymentStatus().name(), delayReason, detail, etaText
            );
        }

        String riderPart = order.getRiderId() != null
                ? " Rider " + order.getRiderId() + " is assigned ("
                + (Boolean.TRUE.equals(riderData.get("rider_online")) ? "online" : "offline") + ")."
                : " No rider is assigned yet.";

        return String.format(
                "Your order %s is currently %s (payment: %s).%s%s Status note: %s (%s).",
                order.getId(), status, order.getPaymentStatus().name(), riderPart, etaText, delayReason, detail
        );
    }

    private String str(Object obj) {
        return obj == null ? null : obj.toString();
    }
}
