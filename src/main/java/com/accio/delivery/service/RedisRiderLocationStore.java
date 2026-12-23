package com.accio.delivery.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.geo.*;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisRiderLocationStore implements RiderLocationStore {

    private static final String GEO_KEY = "riders:geo";
    private static final String HEARTBEAT_KEY = "riders:heartbeat";
    private static final String META_PREFIX = "riders:meta:";

    private final StringRedisTemplate redis;

    public RedisRiderLocationStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public void updateLocation(String riderId, double lat, double lng, Instant timestamp) {
        long epochMs = timestamp.toEpochMilli();
        // Redis GEO uses (longitude, latitude)
        redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), riderId);
        redis.opsForZSet().add(HEARTBEAT_KEY, riderId, epochMs);
        String metaKey = META_PREFIX + riderId;
        redis.opsForHash().putAll(metaKey, Map.of(
                "lat", Double.toString(lat),
                "lng", Double.toString(lng),
                "last_seen_ms", Long.toString(epochMs)
        ));
    }

    @Override
    public Optional<RiderLocation> getLocation(String riderId) {
        String metaKey = META_PREFIX + riderId;
        Map<Object, Object> entries = redis.opsForHash().entries(metaKey);
        if (entries.isEmpty()) {
            return Optional.empty();
        }
        try {
            double lat = Double.parseDouble(String.valueOf(entries.get("lat")));
            double lng = Double.parseDouble(String.valueOf(entries.get("lng")));
            long lastSeenMs = Long.parseLong(String.valueOf(entries.get("last_seen_ms")));
            Double score = redis.opsForZSet().score(HEARTBEAT_KEY, riderId);
            boolean online = score != null;
            return Optional.of(new RiderLocation(lat, lng, Instant.ofEpochMilli(lastSeenMs), online));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    @Override
    public List<NearbyRider> findNearbyOnlineRiders(
            double lat, double lng, double radiusKm, int maxResults, long offlineTimeoutSeconds
    ) {
        long cutoffMs = Instant.now().toEpochMilli() - (offlineTimeoutSeconds * 1000L);
        Circle circle = new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS));
        RedisGeoCommands.GeoRadiusCommandArgs args = RedisGeoCommands.GeoRadiusCommandArgs
                .newGeoRadiusArgs()
                .includeDistance()
                .includeCoordinates()
                .sortAscending()
                .limit(maxResults);

        GeoResults<RedisGeoCommands.GeoLocation<String>> results = redis.opsForGeo().radius(GEO_KEY, circle, args);
        if (results == null) {
            return List.of();
        }

        List<NearbyRider> candidates = new ArrayList<>();
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> res : results.getContent()) {
            String riderId = res.getContent().getName();
            Double lastSeenMs = redis.opsForZSet().score(HEARTBEAT_KEY, riderId);
            if (lastSeenMs == null || lastSeenMs < cutoffMs) {
                continue;
            }
            Point p = res.getContent().getPoint();
            double distanceKm = res.getDistance() != null ? res.getDistance().getValue() : 0.0;
            candidates.add(new NearbyRider(riderId, distanceKm, p.getY(), p.getX()));
        }
        return candidates;
    }

    @Override
    public List<String> evictOfflineRiders(long offlineTimeoutSeconds) {
        long cutoffMs = Instant.now().toEpochMilli() - (offlineTimeoutSeconds * 1000L);
        Set<String> stale = redis.opsForZSet().rangeByScore(HEARTBEAT_KEY, Double.NEGATIVE_INFINITY, cutoffMs);
        if (stale == null || stale.isEmpty()) {
            return List.of();
        }
        List<String> evicted = new ArrayList<>(stale);
        String[] geoMembers = evicted.toArray(new String[0]);
        Object[] zsetMembers = evicted.toArray(new Object[0]);
        redis.opsForGeo().remove(GEO_KEY, geoMembers);
        redis.opsForZSet().remove(HEARTBEAT_KEY, zsetMembers);
        return evicted;
    }

    @Override
    public void removeRider(String riderId) {
        redis.opsForGeo().remove(GEO_KEY, riderId);
        redis.opsForZSet().remove(HEARTBEAT_KEY, riderId);
    }
}
