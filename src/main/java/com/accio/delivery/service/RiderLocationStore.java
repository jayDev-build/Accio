package com.accio.delivery.service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RiderLocationStore {

    record RiderLocation(double lat, double lng, Instant lastSeenAt, boolean online) {}

    record NearbyRider(String riderId, double distanceKm, double lat, double lng) {}

    void updateLocation(String riderId, double lat, double lng, Instant timestamp);

    Optional<RiderLocation> getLocation(String riderId);

    List<NearbyRider> findNearbyOnlineRiders(double lat, double lng, double radiusKm, int maxResults, long offlineTimeoutSeconds);

    List<String> evictOfflineRiders(long offlineTimeoutSeconds);

    void removeRider(String riderId);
}
