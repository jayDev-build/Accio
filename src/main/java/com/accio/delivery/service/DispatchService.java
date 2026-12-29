package com.accio.delivery.service;

import com.accio.delivery.common.ApiException;
import com.accio.delivery.common.GeoUtils;
import com.accio.delivery.config.AppProperties;
import com.accio.delivery.domain.*;
import com.accio.delivery.dto.RiderDtos.AcceptOfferResponse;
import com.accio.delivery.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final RiderLocationStore locationStore;
    private final DispatchLockService lockService;
    private final TrackingService trackingService;
    private final DispatchScoringService scoringService;
    private final SurgeService surgeService;
    private final TransactionTemplate transactionTemplate;
    private final AppProperties properties;
    private final ConcurrentHashMap<String, Instant> nextRetryAtByOrder = new ConcurrentHashMap<>();
    private static final long EMPTY_SEARCH_BACKOFF_SECONDS = 120L;

    public DispatchService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            DispatchOfferRepository offerRepository,
            RiderLocationStore locationStore,
            DispatchLockService lockService,
            TrackingService trackingService,
            DispatchScoringService scoringService,
            SurgeService surgeService,
            PlatformTransactionManager transactionManager,
            AppProperties properties
    ) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.locationStore = locationStore;
        this.lockService = lockService;
        this.trackingService = trackingService;
        this.scoringService = scoringService;
        this.surgeService = surgeService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.properties = properties;
    }

    /**
     * Attempts to offer a READY, unassigned order to the best eligible online rider within the
     * surge-adjusted radius, supporting route-aware batching for riders with spare capacity.
     * Safe under parallel execution: acquires distributed lock per order AND DB pessimistic lock.
     */
    public Optional<DispatchOffer> dispatchOrder(String orderId) {
        if (!properties.dispatch().enabled()) {
            return Optional.empty();
        }
        List<Optional<DispatchOffer>> holder = new ArrayList<>(1);
        lockService.tryWithLock("order:" + orderId, Duration.ofSeconds(5), () -> {
            Optional<DispatchOffer> created = transactionTemplate.execute(status -> tryCreateOfferLocked(orderId));
            holder.add(created != null ? created : Optional.empty());
        });
        return holder.isEmpty() ? Optional.empty() : holder.get(0);
    }

    private Optional<DispatchOffer> tryCreateOfferLocked(String orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            return Optional.empty();
        }

        Instant now = Instant.now();
        List<DispatchOffer> existingOffers = offerRepository.findByOrderId(orderId);
        for (DispatchOffer offer : existingOffers) {
            if (offer.getStatus() == OfferStatus.PENDING && !offer.getExpiresAt().isAfter(now)) {
                offer.setStatus(OfferStatus.EXPIRED);
                offer.setRespondedAt(now);
                offerRepository.save(offer);
            }
        }

        boolean hasActiveOffer = existingOffers.stream()
                .anyMatch(o -> o.getStatus() == OfferStatus.PENDING && o.getExpiresAt().isAfter(now));
        if (hasActiveOffer) {
            return Optional.empty();
        }

        Restaurant restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        if (restaurant == null) {
            return Optional.empty();
        }

        // Fast-path: probe base radius first so we skip SurgeService full-table scans when no riders are online.
        List<RiderLocationStore.NearbyRider> nearby = locationStore.findNearbyOnlineRiders(
                restaurant.getLat(),
                restaurant.getLng(),
                properties.dispatch().radiusKm(),
                properties.dispatch().maxCandidates(),
                properties.rider().offlineTimeoutSeconds()
        );
        if (nearby.isEmpty()) {
            order.incrementDispatchAttempts();
            order.setUpdatedAt(now);
            orderRepository.save(order);
            return Optional.empty();
        }

        SurgeService.SurgeSnapshot surge = surgeService.evaluateArea(restaurant.getLat(), restaurant.getLng());

        if (surge.effectiveRadiusKm() > properties.dispatch().radiusKm()) {
            nearby = locationStore.findNearbyOnlineRiders(
                    restaurant.getLat(),
                    restaurant.getLng(),
                    surge.effectiveRadiusKm(),
                    properties.dispatch().maxCandidates(),
                    properties.rider().offlineTimeoutSeconds()
            );
        }

        Set<String> alreadyOfferedRiderIds = existingOffers.stream()
                .map(DispatchOffer::getRiderId)
                .collect(Collectors.toSet());

        Map<String, Instant> lastExpiredAtByRider = new HashMap<>();
        for (DispatchOffer o : existingOffers) {
            if (o.getStatus() == OfferStatus.EXPIRED) {
                Instant expiredAt = o.getRespondedAt() != null ? o.getRespondedAt() : o.getExpiresAt();
                lastExpiredAtByRider.merge(o.getRiderId(), expiredAt, (a, b) -> a.isAfter(b) ? a : b);
            }
        }

        order.incrementDispatchAttempts();
        order.setUpdatedAt(now);

        long reofferCooldownSeconds = properties.dispatch().offerTimeoutSeconds();

        // Pass 1: strictly prefer eligible online riders who have NOT yet been offered this order (M4 failover).
        CandidateSelection selection = selectBestCandidate(
                nearby, order, restaurant, surge, now, alreadyOfferedRiderIds, false, lastExpiredAtByRider, reofferCooldownSeconds
        );
        boolean isReofferWave = false;

        // Pass 2 (fallback wave): if no un-offered riders are available, allow re-offering eligible online
        // riders whose previous offer expired (either after cooldown OR after returning online with a fresh ping).
        if (selection == null && !lastExpiredAtByRider.isEmpty()) {
            selection = selectBestCandidate(
                    nearby, order, restaurant, surge, now, alreadyOfferedRiderIds, true, lastExpiredAtByRider, reofferCooldownSeconds
            );
            isReofferWave = selection != null;
        }

        if (selection != null) {
            Instant expiresAt = now.plusSeconds(properties.dispatch().offerTimeoutSeconds());
            DispatchOffer offer = new DispatchOffer(
                    "off_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                    orderId,
                    selection.candidate().riderId(),
                    GeoUtils.roundKm(selection.candidate().distanceKm()),
                    now,
                    expiresAt
            );
            offerRepository.save(offer);
            orderRepository.save(order);
            log.info("Dispatched offer {} for order {} to rider {} (distance={} km, batched={}, detour={} km, reoffer={}, surge={}x [{}])",
                    offer.getId(), orderId, selection.candidate().riderId(), offer.getDistanceKm(),
                    selection.eval().batched(), selection.eval().detourKm(), isReofferWave,
                    surge.surgeMultiplier(), surge.surgeLevel());
            return Optional.of(offer);
        }

        orderRepository.save(order);
        return Optional.empty();
    }

    private record CandidateSelection(
            RiderLocationStore.NearbyRider candidate,
            DispatchScoringService.CandidateEvaluation eval
    ) {}

    private CandidateSelection selectBestCandidate(
            List<RiderLocationStore.NearbyRider> nearby,
            Order order,
            Restaurant restaurant,
            SurgeService.SurgeSnapshot surge,
            Instant now,
            Set<String> alreadyOfferedRiderIds,
            boolean reofferMode,
            Map<String, Instant> lastExpiredAtByRider,
            long reofferCooldownSeconds
    ) {
        RiderLocationStore.NearbyRider bestCandidate = null;
        DispatchScoringService.CandidateEvaluation bestEval = null;
        double bestScore = Double.MAX_VALUE;
        Instant cutoff = now.minusSeconds(properties.rider().offlineTimeoutSeconds());

        for (RiderLocationStore.NearbyRider candidate : nearby) {
            boolean wasOffered = alreadyOfferedRiderIds.contains(candidate.riderId());
            if (!reofferMode && wasOffered) {
                continue;
            }
            if (reofferMode) {
                if (!wasOffered) {
                    continue;
                }
                Instant lastExpired = lastExpiredAtByRider.get(candidate.riderId());
                if (lastExpired == null) {
                    continue;
                }
            }

            Rider rider = riderRepository.findByIdForUpdate(candidate.riderId()).orElse(null);
            if (rider == null || !rider.isOnline()) {
                continue;
            }
            if (rider.getLastSeenAt() == null || rider.getLastSeenAt().isBefore(cutoff)) {
                continue;
            }
            if (rider.getActiveOrderCount() >= rider.getCapacity()) {
                continue;
            }

            if (reofferMode) {
                Instant lastExpired = lastExpiredAtByRider.get(candidate.riderId());
                boolean cooldownElapsed = !lastExpired.plusSeconds(reofferCooldownSeconds).isAfter(now);
                boolean cameBackOnline = rider.getLastSeenAt().isAfter(lastExpired);
                if (!cooldownElapsed && !cameBackOnline) {
                    continue;
                }
            }

            DispatchScoringService.CandidateEvaluation eval = scoringService.evaluate(
                    rider.getId(),
                    rider.getActiveOrderCount(),
                    candidate.distanceKm(),
                    order,
                    restaurant,
                    surge.surgeMultiplier()
            );
            if (eval.eligible() && eval.score() < bestScore) {
                bestScore = eval.score();
                bestCandidate = candidate;
                bestEval = eval;
            }
        }

        return (bestCandidate != null && bestEval != null)
                ? new CandidateSelection(bestCandidate, bestEval)
                : null;
    }

    /**
     * Concurrency-safe offer acceptance.
     * Guarantees:
     *   1) Never two riders assigned to the same order.
     *   2) Never more active orders than capacity for one rider.
     */
    public AcceptOfferResponse acceptOffer(String riderId, String offerId) {
        DispatchOffer lookup = offerRepository.findByIdAndRiderId(offerId, riderId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found for this rider"));

        String orderId = lookup.getOrderId();

        // Always acquire order lock first, then rider lock inside transaction (deadlock-free order)
        return lockService.withLock("order:" + orderId, Duration.ofSeconds(5), () ->
                lockService.withLock("rider:" + riderId, Duration.ofSeconds(5), () ->
                        transactionTemplate.execute(status -> acceptOfferLocked(riderId, offerId, orderId))
                )
        );
    }

    private AcceptOfferResponse acceptOfferLocked(String riderId, String offerId, String orderId) {
        Instant now = Instant.now();
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));
        Rider rider = riderRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found"));
        DispatchOffer offer = offerRepository.findByIdAndRiderId(offerId, riderId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found for this rider"));

        if (offer.getStatus() != OfferStatus.PENDING) {
            throw ApiException.conflict("OFFER_NOT_PENDING", "Offer is no longer pending (status: " + offer.getStatus() + ")");
        }
        if (!offer.getExpiresAt().isAfter(now)) {
            offer.setStatus(OfferStatus.EXPIRED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            throw ApiException.conflict("OFFER_EXPIRED", "Offer has expired");
        }
        if (order.getStatus() != OrderStatus.READY) {
            offer.setStatus(OfferStatus.CANCELLED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            throw ApiException.conflict("ORDER_NOT_READY", "Order is no longer READY (status: " + order.getStatus() + ")");
        }
        if (order.getRiderId() != null) {
            offer.setStatus(OfferStatus.SUPERSEDED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            throw ApiException.conflict("ORDER_ALREADY_ASSIGNED", "Order has already been assigned to another rider");
        }
        if (rider.getActiveOrderCount() >= rider.getCapacity()) {
            throw ApiException.conflict("RIDER_AT_CAPACITY",
                    "Rider is already at maximum capacity (" + rider.getCapacity() + ")");
        }

        offer.setStatus(OfferStatus.ACCEPTED);
        offer.setRespondedAt(now);
        offerRepository.save(offer);
        offerRepository.supersedeOtherPendingOffers(orderId, offerId, OfferStatus.SUPERSEDED, now);

        order.setRiderId(riderId);
        order.setAssignedAt(now);
        order.setUpdatedAt(now);
        orderRepository.save(order);

        rider.setActiveOrderCount(rider.getActiveOrderCount() + 1);
        riderRepository.save(rider);

        trackingService.publishOrderEvent("rider_assigned", order);
        log.info("Rider {} accepted offer {} for order {} (load {}/{})",
                riderId, offerId, orderId, rider.getActiveOrderCount(), rider.getCapacity());

        return new AcceptOfferResponse(
                offer.getId(),
                order.getId(),
                rider.getId(),
                offer.getStatus().name(),
                rider.getActiveOrderCount(),
                rider.getCapacity()
        );
    }

    /**
     * Periodic dispatch loop:
     *   1) Expires offers past the 30-second window.
     *   2) Re-dispatches READY unassigned orders oldest-first (fair priority under surge).
     */
    public void clearBackoff() {
        nextRetryAtByOrder.clear();
    }

    @Scheduled(fixedDelayString = "${app.dispatch.scheduler-interval-ms:30000}")
    public void processExpiredOffersAndDispatch() {
        if (!properties.dispatch().enabled()) {
            return;
        }
        try {
            if (expireTimedOutOffers() > 0) {
                nextRetryAtByOrder.clear();
            }
            Instant now = Instant.now();
            List<Order> unassignedReady = new ArrayList<>(orderRepository.findByStatusAndRiderIdIsNull(OrderStatus.READY));
            Set<String> activeIds = unassignedReady.stream().map(Order::getId).collect(Collectors.toSet());
            nextRetryAtByOrder.keySet().retainAll(activeIds);
            unassignedReady.sort(Comparator.comparing(
                    o -> o.getReadyAt() != null ? o.getReadyAt() : o.getPlacedAt()
            ));
            for (Order order : unassignedReady) {
                Instant retryAt = nextRetryAtByOrder.get(order.getId());
                if (retryAt != null && retryAt.isAfter(now)) {
                    continue;
                }
                Optional<DispatchOffer> offer = dispatchOrder(order.getId());
                if (offer.isPresent()) {
                    nextRetryAtByOrder.remove(order.getId());
                } else {
                    nextRetryAtByOrder.put(order.getId(), now.plusSeconds(EMPTY_SEARCH_BACKOFF_SECONDS));
                }
            }
        } catch (Exception ex) {
            log.warn("Dispatch scheduler iteration error: {}", ex.getMessage());
        }
    }

    public int expireTimedOutOffers() {
        Integer count = transactionTemplate.execute(status -> {
            Instant now = Instant.now();
            List<DispatchOffer> expired = offerRepository.findByStatusAndExpiresAtLessThanEqual(OfferStatus.PENDING, now);
            for (DispatchOffer offer : expired) {
                offer.setStatus(OfferStatus.EXPIRED);
                offer.setRespondedAt(now);
                offerRepository.save(offer);
                log.debug("Offer {} for order {} expired (rider {})",
                        offer.getId(), offer.getOrderId(), offer.getRiderId());
            }
            return expired.size();
        });
        return count != null ? count : 0;
    }
}
