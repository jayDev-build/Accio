package com.accio.delivery.service;

import com.accio.delivery.common.GeoUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "false")
public class InMemoryRiderLocationStore implements RiderLocationStore {

    private final ConcurrentHashMap<String, RiderLocation> locations = new ConcurrentHashMap<>();

    @Override
    public void updateLocation(String riderId, double lat, double lng, Instant timestamp) {
        locations.put(riderId, new RiderLocation(lat, lng, timestamp, true));
    }

    @Override
    public Optional<RiderLocation> getLocation(String riderId) {
        return Optional.ofNullable(locations.get(riderId));
    }

    @Override
    public List<NearbyRider> findNearbyOnlineRiders(
            double lat, double lng, double radiusKm, int maxResults, long offlineTimeoutSeconds
    ) {
        Instant cutoff = Instant.now().minusSeconds(offlineTimeoutSeconds);
        return locations.entrySet().stream()
                .filter(e -> e.getValue().online() && !e.getValue().lastSeenAt().isBefore(cutoff))
                .map(e -> {
                    RiderLocation loc = e.getValue();
                    double dist = GeoUtils.haversineKm(lat, lng, loc.lat(), loc.lng());
                    return new NearbyRider(e.getKey(), dist, loc.lat(), loc.lng());
                })
                .filter(n -> n.distanceKm() <= radiusKm)
                .sorted(Comparator.comparingDouble(NearbyRider::distanceKm))
                .limit(maxResults)
                .toList();
    }

    @Override
    public List<String> evictOfflineRiders(long offlineTimeoutSeconds) {
        Instant cutoff = Instant.now().minusSeconds(offlineTimeoutSeconds);
        List<String> evicted = new ArrayList<>();
        locations.forEach((riderId, loc) -> {
            if (loc.online() && loc.lastSeenAt().isBefore(cutoff)) {
                locations.put(riderId, new RiderLocation(loc.lat(), loc.lng(), loc.lastSeenAt(), false));
                evicted.add(riderId);
            }
        });
        return evicted;
    }

    @Override
    public void removeRider(String riderId) {
        locations.computeIfPresent(riderId, (id, loc) -> new RiderLocation(loc.lat(), loc.lng(), loc.lastSeenAt(), false));
    }
}
