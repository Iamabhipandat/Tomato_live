package com.example.tomato_live.location;

import com.example.tomato_live.common.util.GeoUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.geo.*;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * High-throughput rider location store backed by Redis GEO + Sorted Set expiry index + per-rider Hash TTL.
 * Avoids writing 5-second GPS pings directly to PostgreSQL.
 */
@Component
@ConditionalOnProperty(name = "tomato.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisLocationStore implements LocationStore {

    private static final Logger log = LoggerFactory.getLogger(RedisLocationStore.class);
    private static final String GEO_KEY = "riders:geo";
    private static final String SEEN_ZSET_KEY = "riders:last_seen";
    private static final String META_PREFIX = "rider:meta:";

    private final StringRedisTemplate redis;
    private final InMemoryLocationStore fallback = new InMemoryLocationStore();
    private final long offlineSeconds;

    public RedisLocationStore(
            StringRedisTemplate redis,
            @Value("${tomato.dispatch.rider-offline-seconds:60}") long offlineSeconds
    ) {
        this.redis = redis;
        this.offlineSeconds = offlineSeconds;
    }

    @Override
    public void updateLocation(String riderId, double lat, double lng, Instant timestamp) {
        // Keep local mirror minimal? No, use fallback only when Redis is unreachable.
        try {
            long epochMs = timestamp.toEpochMilli();
            redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), riderId);
            redis.opsForZSet().add(SEEN_ZSET_KEY, riderId, epochMs);

            String metaKey = META_PREFIX + riderId;
            Map<String, String> meta = new HashMap<>();
            meta.put("lat", Double.toString(lat));
            meta.put("lng", Double.toString(lng));
            meta.put("ts", Long.toString(epochMs));
            redis.opsForHash().putAll(metaKey, meta);
            redis.expire(metaKey, Duration.ofSeconds(offlineSeconds));
        } catch (Exception ex) {
            log.warn("Redis unavailable for location write; using in-memory fallback: {}", ex.getMessage());
            fallback.updateLocation(riderId, lat, lng, timestamp);
        }
    }

    @Override
    public Optional<RiderLocation> getLocation(String riderId) {
        try {
            Map<Object, Object> meta = redis.opsForHash().entries(META_PREFIX + riderId);
            if (meta == null || meta.isEmpty()) {
                return fallback.getLocation(riderId);
            }
            double lat = Double.parseDouble(String.valueOf(meta.get("lat")));
            double lng = Double.parseDouble(String.valueOf(meta.get("lng")));
            long ts = Long.parseLong(String.valueOf(meta.get("ts")));
            Instant updatedAt = Instant.ofEpochMilli(ts);
            if (updatedAt.isBefore(Instant.now().minusSeconds(offlineSeconds))) {
                return Optional.empty();
            }
            return Optional.of(new RiderLocation(riderId, lat, lng, updatedAt, null));
        } catch (Exception ex) {
            log.warn("Redis unavailable for getLocation; using fallback: {}", ex.getMessage());
            return fallback.getLocation(riderId);
        }
    }

    @Override
    public List<RiderLocation> findNearby(double lat, double lng, double radiusKm, int limit) {
        try {
            Circle area = new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS));
            RedisGeoCommands.GeoRadiusCommandArgs args = RedisGeoCommands.GeoRadiusCommandArgs
                    .newGeoRadiusArgs()
                    .includeCoordinates()
                    .includeDistance()
                    .sortAscending()
                    .limit(limit);

            GeoResults<RedisGeoCommands.GeoLocation<String>> results = redis.opsForGeo().radius(GEO_KEY, area, args);
            if (results == null) {
                return fallback.findNearby(lat, lng, radiusKm, limit);
            }

            Instant cutoff = Instant.now().minusSeconds(offlineSeconds);
            List<RiderLocation> locations = new ArrayList<>();
            for (GeoResult<RedisGeoCommands.GeoLocation<String>> result : results) {
                String riderId = result.getContent().getName();
                Double scoreMs = redis.opsForZSet().score(SEEN_ZSET_KEY, riderId);
                if (scoreMs == null || scoreMs < cutoff.toEpochMilli()) {
                    // Stale rider — prune lazily
                    redis.opsForGeo().remove(GEO_KEY, riderId);
                    redis.opsForZSet().remove(SEEN_ZSET_KEY, riderId);
                    continue;
                }
                Point point = result.getContent().getPoint();
                double rLat = point != null ? point.getY() : lat;
                double rLng = point != null ? point.getX() : lng;
                double dist = result.getDistance() != null
                        ? result.getDistance().getValue()
                        : GeoUtils.haversineKm(lat, lng, rLat, rLng);
                locations.add(new RiderLocation(
                        riderId,
                        rLat,
                        rLng,
                        Instant.ofEpochMilli(scoreMs.longValue()),
                        GeoUtils.roundKm(dist)
                ));
            }
            return locations;
        } catch (Exception ex) {
            log.warn("Redis unavailable for findNearby; using fallback: {}", ex.getMessage());
            return fallback.findNearby(lat, lng, radiusKm, limit);
        }
    }

    @Override
    public Set<String> evictOfflineRiders(long maxSilentSeconds) {
        Set<String> evicted = new HashSet<>(fallback.evictOfflineRiders(maxSilentSeconds));
        try {
            long cutoffMs = Instant.now().minusSeconds(maxSilentSeconds).toEpochMilli();
            Set<String> stale = redis.opsForZSet().rangeByScore(SEEN_ZSET_KEY, Double.NEGATIVE_INFINITY, cutoffMs);
            if (stale != null && !stale.isEmpty()) {
                String[] members = stale.toArray(new String[0]);
                redis.opsForGeo().remove(GEO_KEY, members);
                redis.opsForZSet().remove(SEEN_ZSET_KEY, (Object[]) members);
                for (String riderId : stale) {
                    redis.delete(META_PREFIX + riderId);
                }
                evicted.addAll(stale);
            }
        } catch (Exception ex) {
            log.debug("Redis unavailable during offline eviction: {}", ex.getMessage());
        }
        return evicted;
    }

    @Override
    public long countOnline() {
        try {
            long cutoffMs = Instant.now().minusSeconds(offlineSeconds).toEpochMilli();
            Long count = redis.opsForZSet().count(SEEN_ZSET_KEY, cutoffMs, Double.POSITIVE_INFINITY);
            return (count == null ? 0L : count) + fallback.countOnline();
        } catch (Exception ex) {
            return fallback.countOnline();
        }
    }

    @Override
    public boolean isRedisBacked() {
        return true;
    }
}
