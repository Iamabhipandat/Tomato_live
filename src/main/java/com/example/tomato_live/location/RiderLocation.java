package com.example.tomato_live.location;

import java.time.Instant;

public record RiderLocation(
        String riderId,
        double lat,
        double lng,
        Instant updatedAt,
        Double distanceKm
) {
}
