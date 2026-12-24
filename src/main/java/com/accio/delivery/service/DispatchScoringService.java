package com.accio.delivery.service;

import com.accio.delivery.common.GeoUtils;
import com.accio.delivery.config.AppProperties;
import com.accio.delivery.domain.Order;
import com.accio.delivery.domain.OrderStatus;
import com.accio.delivery.domain.Restaurant;
import com.accio.delivery.repository.OrderRepository;
import com.accio.delivery.repository.RestaurantRepository;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

@Service
public class DispatchScoringService {

    public record CandidateEvaluation(
            boolean eligible,
            boolean batched,
            double score,
            double detourKm,
            String reason
    ) {}

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final AppProperties properties;

    public DispatchScoringService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            AppProperties properties
    ) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.properties = properties;
    }

    /**
     * Scores a candidate rider for a new READY order.
     * - Idle riders (0 active orders): score = pickup distance in km.
     * - Busy riders (activeOrderCount > 0): eligible only when route-aware batching criteria pass
     *   (nearby pickup, nearby dropoff OR similar direction bearing, and bounded detour).
     * Lower score is better.
     */
    public CandidateEvaluation evaluate(
            String riderId,
            int activeOrderCount,
            double pickupDistanceKm,
            Order newOrder,
            Restaurant newRestaurant,
            double surgeMultiplier
    ) {
        if (activeOrderCount <= 0) {
            return new CandidateEvaluation(true, false, pickupDistanceKm, 0.0, "idle_nearest");
        }

        if (!properties.dispatch().batchingEnabled()) {
            return new CandidateEvaluation(false, false, Double.MAX_VALUE, 0.0, "batching_disabled");
        }

        List<Order> activeOrders = orderRepository.findByRiderIdAndStatusIn(
                riderId, List.of(OrderStatus.READY, OrderStatus.PICKED_UP));
        if (activeOrders.isEmpty()) {
            return new CandidateEvaluation(true, false, pickupDistanceKm, 0.0, "idle_no_active_orders");
        }

        // During surge, slightly relax batching limits (up to +25%) to absorb spikes
        double surgeRelax = surgeMultiplier > 1.0 ? Math.min(1.25, 1.0 + (surgeMultiplier - 1.0) * 0.25) : 1.0;
        double maxPickupKm = properties.dispatch().maxBatchPickupDistanceKm() * surgeRelax;
        double maxDropoffKm = properties.dispatch().maxBatchDropoffDistanceKm() * surgeRelax;
        double maxBearingDiff = properties.dispatch().maxBatchBearingDiffDegrees() * surgeRelax;
        double maxDetourKm = properties.dispatch().maxBatchDetourKm() * surgeRelax;

        double newBearing = GeoUtils.bearingDegrees(
                newRestaurant.getLat(), newRestaurant.getLng(),
                newOrder.getDropoffLat(), newOrder.getDropoffLng()
        );
        double worstDetourKm = 0.0;

        for (Order existing : activeOrders) {
            Optional<Restaurant> existingRestOpt = restaurantRepository.findById(existing.getRestaurantId());
            double pickupGapKm = existingRestOpt
                    .map(r -> GeoUtils.haversineKm(r.getLat(), r.getLng(), newRestaurant.getLat(), newRestaurant.getLng()))
                    .orElse(0.0);
            if (pickupGapKm > maxPickupKm) {
                return new CandidateEvaluation(false, false, Double.MAX_VALUE, pickupGapKm, "pickup_too_far");
            }

            double dropoffGapKm = GeoUtils.haversineKm(
                    existing.getDropoffLat(), existing.getDropoffLng(),
                    newOrder.getDropoffLat(), newOrder.getDropoffLng()
            );

            double existingRefLat = existingRestOpt.map(Restaurant::getLat).orElse(newRestaurant.getLat());
            double existingRefLng = existingRestOpt.map(Restaurant::getLng).orElse(newRestaurant.getLng());
            double existingBearing = GeoUtils.bearingDegrees(
                    existingRefLat, existingRefLng,
                    existing.getDropoffLat(), existing.getDropoffLng()
            );
            double bearingDiff = GeoUtils.angleDiffDegrees(existingBearing, newBearing);

            boolean alignedDirection = bearingDiff <= maxBearingDiff;
            boolean closeDropoffs = dropoffGapKm <= maxDropoffKm;
            if (!alignedDirection && !closeDropoffs) {
                return new CandidateEvaluation(false, false, Double.MAX_VALUE, dropoffGapKm, "dropoff_route_mismatch");
            }

            double existingTripKm = GeoUtils.haversineKm(
                    existingRefLat, existingRefLng,
                    existing.getDropoffLat(), existing.getDropoffLng()
            );
            double newLegKm = GeoUtils.haversineKm(
                    newRestaurant.getLat(), newRestaurant.getLng(),
                    newOrder.getDropoffLat(), newOrder.getDropoffLng()
            );
            double batchedRouteKm = pickupGapKm + Math.min(existingTripKm, newLegKm) + dropoffGapKm;
            double detourKm = Math.max(0.0, batchedRouteKm - Math.max(existingTripKm, newLegKm));
            if (detourKm > maxDetourKm) {
                return new CandidateEvaluation(false, false, Double.MAX_VALUE, detourKm, "detour_too_large");
            }
            worstDetourKm = Math.max(worstDetourKm, detourKm);
        }

        // Small penalty per detour km so an idle rider at the exact same distance is preferred,
        // while a busy rider right at the restaurant heading the same way batches smoothly.
        double score = pickupDistanceKm + (worstDetourKm * 0.35);
        return new CandidateEvaluation(true, true, score, GeoUtils.roundKm(worstDetourKm), "route_batch_compatible");
    }
}
