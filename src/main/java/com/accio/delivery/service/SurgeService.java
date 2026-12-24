package com.accio.delivery.service;

import com.accio.delivery.common.GeoUtils;
import com.accio.delivery.config.AppProperties;
import com.accio.delivery.domain.Order;
import com.accio.delivery.domain.OrderStatus;
import com.accio.delivery.domain.Restaurant;
import com.accio.delivery.repository.OrderRepository;
import com.accio.delivery.repository.RestaurantRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class SurgeService {

    public record SurgeSnapshot(
            double lat,
            double lng,
            double radiusKm,
            double effectiveRadiusKm,
            int readyUnassignedOrders,
            int acceptedOrders,
            int availableRiders,
            double demandSupplyRatio,
            double surgeMultiplier,
            String surgeLevel
    ) {}

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderLocationStore locationStore;
    private final AppProperties properties;

    public SurgeService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            RiderLocationStore locationStore,
            AppProperties properties
    ) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.locationStore = locationStore;
        this.properties = properties;
    }

    @Transactional(readOnly = true)
    public SurgeSnapshot evaluateArea(double lat, double lng) {
        double baseRadius = properties.dispatch().radiusKm();
        if (!properties.surge().enabled()) {
            return new SurgeSnapshot(lat, lng, baseRadius, baseRadius, 0, 0, 0, 0.0, 1.0, "NORMAL");
        }

        List<Order> activeOrders = orderRepository.findByStatusNotInOrderByPlacedAtDesc(
                List.of(OrderStatus.DELIVERED, OrderStatus.CANCELLED));
        Map<String, Restaurant> restaurants = restaurantRepository.findAll().stream()
                .collect(Collectors.toMap(Restaurant::getId, r -> r, (a, b) -> a));

        int readyUnassigned = 0;
        int accepted = 0;
        for (Order order : activeOrders) {
            Restaurant rest = restaurants.get(order.getRestaurantId());
            if (rest == null) {
                continue;
            }
            double distKm = GeoUtils.haversineKm(lat, lng, rest.getLat(), rest.getLng());
            if (distKm > baseRadius) {
                continue;
            }
            if (order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
                readyUnassigned++;
            } else if (order.getStatus() == OrderStatus.ACCEPTED) {
                accepted++;
            }
        }

        int availableRiders = locationStore.findNearbyOnlineRiders(
                lat,
                lng,
                baseRadius,
                Math.max(properties.dispatch().maxCandidates(), 200),
                properties.rider().offlineTimeoutSeconds()
        ).size();

        double effectiveDemand = readyUnassigned + (accepted * properties.surge().acceptedDemandWeight());
        double supply = Math.max(availableRiders, 0.5);
        double ratio = effectiveDemand / supply;

        double multiplier = 1.0;
        if (ratio > 1.0) {
            double raw = 1.0 + (ratio - 1.0) * 0.5;
            multiplier = Math.min(properties.surge().maxMultiplier(), raw);
        }
        multiplier = GeoUtils.round2(multiplier);

        double expandFactor = 1.0 + ((multiplier - 1.0) * properties.surge().radiusExpandFactor());
        double effectiveRadius = GeoUtils.roundKm(baseRadius * Math.min(1.75, expandFactor));

        String level;
        if (multiplier <= 1.0) {
            level = "NORMAL";
        } else if (multiplier <= 1.4) {
            level = "MODERATE";
        } else if (multiplier <= 1.9) {
            level = "HIGH";
        } else {
            level = "CRITICAL";
        }

        return new SurgeSnapshot(
                lat,
                lng,
                baseRadius,
                effectiveRadius,
                readyUnassigned,
                accepted,
                availableRiders,
                GeoUtils.round2(ratio),
                multiplier,
                level
        );
    }

    @Transactional(readOnly = true)
    public SurgeSnapshot evaluateGlobalOrArea(Double lat, Double lng) {
        if (lat != null && lng != null) {
            return evaluateArea(lat, lng);
        }
        List<Restaurant> all = restaurantRepository.findByActiveTrue();
        if (all.isEmpty()) {
            return evaluateArea(0.0, 0.0);
        }
        double avgLat = all.stream().mapToDouble(Restaurant::getLat).average().orElse(0.0);
        double avgLng = all.stream().mapToDouble(Restaurant::getLng).average().orElse(0.0);
        return evaluateArea(avgLat, avgLng);
    }
}
