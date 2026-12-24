package com.example.tomato_live.eval.controller;

import com.example.tomato_live.auth.service.AuthService;
import com.example.tomato_live.common.exception.ApiException;
import com.example.tomato_live.eval.dto.EvalActorsRequest;
import com.example.tomato_live.rider.service.RiderService;
import com.example.tomato_live.user.entity.User;
import com.example.tomato_live.user.entity.UserRole;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private final boolean evalEnabled;
    private final AuthService authService;
    private final RiderService riderService;
    private final double defaultLat;
    private final double defaultLng;

    public EvalController(
            @Value("${tomato.eval.enabled:false}") boolean evalEnabled,
            AuthService authService,
            RiderService riderService,
            @Value("${tomato.defaults.lat:12.9716}") double defaultLat,
            @Value("${tomato.defaults.lng:77.5946}") double defaultLng
    ) {
        this.evalEnabled = evalEnabled;
        this.authService = authService;
        this.riderService = riderService;
        this.defaultLat = defaultLat;
        this.defaultLng = defaultLng;
    }

    /**
     * Automated evaluation actor bootstrap endpoint.
     * Exact response contract:
     * {
     *   "riders": [{"id", "token", "capacity"}],
     *   "restaurants": [{"id", "token"}],
     *   "customers": [{"id", "token"}]
     * }
     */
    @PostMapping("/actors")
    public ResponseEntity<Map<String, Object>> createActors(@Valid @RequestBody EvalActorsRequest request) {
        if (!evalEnabled) {
            throw ApiException.forbidden("Eval endpoint is disabled (set EVAL_ENABLED=true)");
        }

        String batchId = UUID.randomUUID().toString().substring(0, 8);
        double baseLat = request.near() != null ? request.near().lat() : defaultLat;
        double baseLng = request.near() != null ? request.near().lng() : defaultLng;
        int capacity = request.rider_capacity() != null ? request.rider_capacity() : 2;
        String password = "Eval!" + batchId;

        List<Map<String, Object>> riders = new ArrayList<>();
        for (int i = 0; i < request.riders(); i++) {
            double lat = baseLat + ((i % 10) - 5) * 0.0012;
            double lng = baseLng + ((i / 10 % 10) - 5) * 0.0012;
            User user = authService.createActorUser(
                    "Eval Rider " + batchId + "-" + i,
                    "rider-" + batchId + "-" + i + "@eval.tomato.local",
                    password,
                    UserRole.RIDER,
                    lat,
                    lng
            );
            String id = String.valueOf(user.getId());
            riderService.ensureRiderProfile(id, capacity, lat, lng);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("token", authService.issueToken(user));
            item.put("capacity", capacity);
            riders.add(item);
        }

        List<Map<String, Object>> restaurants = new ArrayList<>();
        for (int i = 0; i < request.restaurants(); i++) {
            double lat = baseLat + ((i % 5) - 2) * 0.0015;
            double lng = baseLng + ((i / 5 % 5) - 2) * 0.0015;
            User user = authService.createActorUser(
                    "Eval Restaurant " + batchId + "-" + i,
                    "restaurant-" + batchId + "-" + i + "@eval.tomato.local",
                    password,
                    UserRole.RESTAURANT,
                    lat,
                    lng
            );
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", String.valueOf(user.getId()));
            item.put("token", authService.issueToken(user));
            restaurants.add(item);
        }

        List<Map<String, Object>> customers = new ArrayList<>();
        for (int i = 0; i < request.customers(); i++) {
            double lat = baseLat + 0.008 + ((i % 10) * 0.0008);
            double lng = baseLng + 0.008 + ((i / 10 % 10) * 0.0008);
            User user = authService.createActorUser(
                    "Eval Customer " + batchId + "-" + i,
                    "customer-" + batchId + "-" + i + "@eval.tomato.local",
                    password,
                    UserRole.CUSTOMER,
                    lat,
                    lng
            );
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", String.valueOf(user.getId()));
            item.put("token", authService.issueToken(user));
            customers.add(item);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("riders", riders);
        response.put("restaurants", restaurants);
        response.put("customers", customers);
        return ResponseEntity.ok(response);
    }
}
