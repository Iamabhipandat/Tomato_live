package com.example.tomato_live.location;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface LocationStore {

    void updateLocation(String riderId, double lat, double lng, Instant timestamp);

    Optional<RiderLocation> getLocation(String riderId);

    List<RiderLocation> findNearby(double lat, double lng, double radiusKm, int limit);

    /**
     * Removes and returns rider IDs whose last ping is older than offlineSeconds.
     */
    Set<String> evictOfflineRiders(long offlineSeconds);

    long countOnline();

    boolean isRedisBacked();
}
