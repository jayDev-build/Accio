package com.accio.delivery.service;

import com.accio.delivery.common.ApiException;
import com.accio.delivery.config.AppProperties;
import com.accio.delivery.domain.DispatchOffer;
import com.accio.delivery.domain.OfferStatus;
import com.accio.delivery.domain.Rider;
import com.accio.delivery.dto.RiderDtos.LocationPingRequest;
import com.accio.delivery.dto.RiderDtos.LocationPingResponse;
import com.accio.delivery.dto.RiderDtos.OfferSummary;
import com.accio.delivery.dto.RiderDtos.OffersResponse;
import com.accio.delivery.repository.DispatchOfferRepository;
import com.accio.delivery.repository.RiderRepository;
import com.accio.delivery.security.AuthPrincipal;
import com.accio.delivery.security.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
public class RiderService {

    private static final Logger log = LoggerFactory.getLogger(RiderService.class);

    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final RiderLocationStore locationStore;
    private final TrackingService trackingService;
    private final DispatchService dispatchService;
    private final AppProperties properties;

    public RiderService(
            RiderRepository riderRepository,
            DispatchOfferRepository offerRepository,
            RiderLocationStore locationStore,
            TrackingService trackingService,
            DispatchService dispatchService,
            AppProperties properties) {
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.locationStore = locationStore;
        this.trackingService = trackingService;
        this.dispatchService = dispatchService;
        this.properties = properties;
    }

    @Transactional
    public LocationPingResponse updateLocation(String riderId, AuthPrincipal principal, LocationPingRequest request) {
        assertRiderAccess(riderId, principal);
        Rider rider = riderRepository.findById(riderId)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found"));

        boolean wasOffline = !rider.isOnline();
        Instant now = Instant.now();
        rider.recordPing(request.lat(), request.lng(), now);
        riderRepository.save(rider);

        locationStore.updateLocation(riderId, request.lat(), request.lng(), now);
        if (wasOffline) {
            dispatchService.clearBackoff();
        }
        trackingService.publishRiderLocation(riderId, request.lat(), request.lng(), now);

        return new LocationPingResponse(riderId, request.lat(), request.lng(), true, now);
    }

    @Transactional
    public OffersResponse getOffers(String riderId, AuthPrincipal principal) {
        assertRiderAccess(riderId, principal);
        if (!riderRepository.existsById(riderId)) {
            throw ApiException.notFound("RIDER_NOT_FOUND", "Rider not found");
        }
        Instant now = Instant.now();
        List<DispatchOffer> active = offerRepository
                .findByRiderIdAndStatusAndExpiresAtAfterOrderByOfferedAtAsc(riderId, OfferStatus.PENDING, now);
        List<OfferSummary> summaries = active.stream()
                .map(o -> new OfferSummary(o.getId(), o.getOrderId()))
                .toList();
        return new OffersResponse(summaries);
    }

    public void assertRiderAccess(String riderId, AuthPrincipal principal) {
        if (principal.role() == Role.ADMIN) {
            return;
        }
        if (principal.role() == Role.RIDER && principal.id().equals(riderId)) {
            return;
        }
        throw ApiException.forbidden("FORBIDDEN", "You can only access your own rider resources");
    }

    /**
     * Marks riders silent for more than offlineTimeoutSeconds (default 60s) offline
     * and removes them from Redis GEO so they will not receive new dispatch offers.
     */
    @Scheduled(fixedDelayString = "${app.rider.cleanup-interval-ms:60000}")
    @Transactional
    public void evictStaleRiders() {
        long timeoutSeconds = properties.rider().offlineTimeoutSeconds();
        Instant cutoff = Instant.now().minusSeconds(timeoutSeconds);

        List<String> evictedFromStore = locationStore.evictOfflineRiders(timeoutSeconds);
        List<Rider> staleInDb = riderRepository.findStaleOnlineRiders(cutoff);

        Instant now = Instant.now();
        for (Rider rider : staleInDb) {
            rider.setOnline(false);
            riderRepository.save(rider);
            locationStore.removeRider(rider.getId());
            offerRepository.expirePendingOffersForRider(rider.getId(), now);
            log.info("Rider {} marked offline (silent > {}s)", rider.getId(), timeoutSeconds);
        }

        for (String riderId : evictedFromStore) {
            riderRepository.findById(riderId).ifPresent(r -> {
                if (r.isOnline() && (r.getLastSeenAt() == null || r.getLastSeenAt().isBefore(cutoff))) {
                    r.setOnline(false);
                    riderRepository.save(r);
                    offerRepository.expirePendingOffersForRider(riderId, now);
                }
            });
        }
    }
}
