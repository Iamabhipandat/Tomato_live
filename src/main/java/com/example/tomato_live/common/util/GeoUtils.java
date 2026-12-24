package com.example.tomato_live.common.util;

public final class GeoUtils {

    private static final double EARTH_RADIUS_KM = 6371.0;

    private GeoUtils() {
    }

    /**
     * Great-circle distance between two lat/lng points using the Haversine formula.
     */
    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    /**
     * Estimates ETA in seconds given distance in km and average speed in km/h, plus optional pickup buffer.
     */
    public static int estimateEtaSeconds(double distanceKm, double avgSpeedKmh, int bufferSeconds) {
        double safeSpeed = Math.max(5.0, avgSpeedKmh);
        double hours = Math.max(0.0, distanceKm) / safeSpeed;
        return (int) Math.round(hours * 3600.0) + Math.max(0, bufferSeconds);
    }

    public static double roundKm(double km) {
        return Math.round(km * 1000.0) / 1000.0;
    }
}
