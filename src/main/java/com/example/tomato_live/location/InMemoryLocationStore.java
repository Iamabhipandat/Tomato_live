package com.example.tomato_live.location;

import com.example.tomato_live.common.util.GeoUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
@ConditionalOnProperty(name = "tomato.redis.enabled", havingValue = "false")
public class InMemoryLocationStore implements LocationStore {

    private final Map<String, RiderLocation> locations = new ConcurrentHashMap<>();

    @Override
    public void updateLocation(String riderId, double lat, double lng, Instant timestamp) {
        locations.put(riderId, new RiderLocation(riderId, lat, lng, timestamp, null));
    }

    @Override
    public Optional<RiderLocation> getLocation(String riderId) {
        return Optional.ofNullable(locations.get(riderId));
    }

    @Override
    public List<RiderLocation> findNearby(double lat, double lng, double radiusKm, int limit) {
        List<RiderLocation> matches = new ArrayList<>();
        for (RiderLocation loc : locations.values()) {
            double dist = GeoUtils.haversineKm(lat, lng, loc.lat(), loc.lng());
            if (dist <= radiusKm) {
                matches.add(new RiderLocation(
                        loc.riderId(),
                        loc.lat(),
                        loc.lng(),
                        loc.updatedAt(),
                        GeoUtils.roundKm(dist)
                ));
            }
        }
        matches.sort(Comparator.comparingDouble(l -> l.distanceKm() == null ? Double.MAX_VALUE : l.distanceKm()));
        if (matches.size() > limit) {
            return matches.subList(0, limit);
        }
        return matches;
    }

    @Override
    public Set<String> evictOfflineRiders(long offlineSeconds) {
        Instant cutoff = Instant.now().minusSeconds(offlineSeconds);
        Set<String> evicted = new HashSet<>();
        locations.entrySet().removeIf(entry -> {
            if (entry.getValue().updatedAt().isBefore(cutoff)) {
                evicted.add(entry.getKey());
                return true;
            }
            return false;
        });
        return evicted;
    }

    @Override
    public long countOnline() {
        return locations.size();
    }

    @Override
    public boolean isRedisBacked() {
        return false;
    }
}
