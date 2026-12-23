package com.accio.delivery.service;

import com.accio.delivery.common.GeoUtils;
import com.accio.delivery.config.AppProperties;
import com.accio.delivery.domain.Order;
import com.accio.delivery.domain.OrderStatus;
import com.accio.delivery.domain.Restaurant;
import com.accio.delivery.dto.TrackingDtos.TrackingEvent;
import com.accio.delivery.repository.OrderRepository;
import com.accio.delivery.repository.RestaurantRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();
    private final SimpMessagingTemplate messagingTemplate;
    private final RiderLocationStore locationStore;
    private final RestaurantRepository restaurantRepository;
    private final OrderRepository orderRepository;
    private final AppProperties properties;

    public TrackingService(
            SimpMessagingTemplate messagingTemplate,
            RiderLocationStore locationStore,
            RestaurantRepository restaurantRepository,
            OrderRepository orderRepository,
            AppProperties properties
    ) {
        this.messagingTemplate = messagingTemplate;
        this.locationStore = locationStore;
        this.restaurantRepository = restaurantRepository;
        this.orderRepository = orderRepository;
        this.properties = properties;
    }

    public SseEmitter subscribe(Order order) {
        SseEmitter emitter = new SseEmitter(properties.tracking().sseTimeoutMs());
        String orderId = order.getId();
        emittersByOrder.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        emitter.onCompletion(() -> removeEmitter(orderId, emitter));
        emitter.onTimeout(() -> removeEmitter(orderId, emitter));
        emitter.onError(ex -> removeEmitter(orderId, emitter));

        TrackingEvent snapshot = buildEvent("snapshot", order);
        try {
            emitter.send(SseEmitter.event().name("snapshot").data(snapshot));
        } catch (IOException ex) {
            removeEmitter(orderId, emitter);
        }
        return emitter;
    }

    public void publishOrderEvent(String eventType, Order order) {
        TrackingEvent event = buildEvent(eventType, order);
        broadcast(event);
    }

    public void publishRiderLocation(String riderId, double lat, double lng, Instant timestamp) {
        List<Order> activeOrders = orderRepository.findByRiderIdAndStatusIn(
                riderId, List.of(OrderStatus.READY, OrderStatus.PICKED_UP));
        for (Order order : activeOrders) {
            EtaResult eta = computeEta(order, lat, lng);
            TrackingEvent event = new TrackingEvent(
                    "location",
                    order.getId(),
                    order.getStatus(),
                    order.getPaymentStatus(),
                    riderId,
                    lat,
                    lng,
                    true,
                    eta.distanceKm(),
                    eta.etaSeconds(),
                    timestamp
            );
            broadcast(event);
        }
    }

    public record EtaResult(Double distanceKm, Integer etaSeconds) {}

    public EtaResult computeEta(Order order, Double riderLat, Double riderLng) {
        if (order.getStatus() == OrderStatus.DELIVERED || order.getStatus() == OrderStatus.CANCELLED) {
            return new EtaResult(0.0, 0);
        }
        double speedKmh = properties.rider().averageSpeedKmh();
        double dropoffLat = order.getDropoffLat();
        double dropoffLng = order.getDropoffLng();

        if (riderLat != null && riderLng != null) {
            if (order.getStatus() == OrderStatus.PICKED_UP) {
                double km = GeoUtils.haversineKm(riderLat, riderLng, dropoffLat, dropoffLng);
                return new EtaResult(GeoUtils.roundKm(km), GeoUtils.estimateEtaSeconds(km, speedKmh));
            }
            // Rider heading to restaurant first, then to customer
            Optional<Restaurant> restOpt = restaurantRepository.findById(order.getRestaurantId());
            if (restOpt.isPresent()) {
                Restaurant r = restOpt.get();
                double leg1 = GeoUtils.haversineKm(riderLat, riderLng, r.getLat(), r.getLng());
                double leg2 = GeoUtils.haversineKm(r.getLat(), r.getLng(), dropoffLat, dropoffLng);
                double totalKm = leg1 + leg2;
                return new EtaResult(GeoUtils.roundKm(totalKm), GeoUtils.estimateEtaSeconds(totalKm, speedKmh));
            }
            double km = GeoUtils.haversineKm(riderLat, riderLng, dropoffLat, dropoffLng);
            return new EtaResult(GeoUtils.roundKm(km), GeoUtils.estimateEtaSeconds(km, speedKmh));
        }

        // No rider yet: estimate restaurant -> dropoff plus prep/dispatch buffer
        Optional<Restaurant> restOpt = restaurantRepository.findById(order.getRestaurantId());
        if (restOpt.isPresent()) {
            Restaurant r = restOpt.get();
            double km = GeoUtils.haversineKm(r.getLat(), r.getLng(), dropoffLat, dropoffLng);
            int travelSec = GeoUtils.estimateEtaSeconds(km, speedKmh);
            int bufferSec = switch (order.getStatus()) {
                case PLACED -> 900;
                case ACCEPTED -> 600;
                case READY -> 240;
                default -> 0;
            };
            return new EtaResult(GeoUtils.roundKm(km), travelSec + bufferSec);
        }
        return new EtaResult(null, null);
    }

    public TrackingEvent buildEvent(String eventType, Order order) {
        Double rLat = null;
        Double rLng = null;
        Boolean rOnline = null;
        if (order.getRiderId() != null) {
            Optional<RiderLocationStore.RiderLocation> locOpt = locationStore.getLocation(order.getRiderId());
            if (locOpt.isPresent()) {
                rLat = locOpt.get().lat();
                rLng = locOpt.get().lng();
                long timeoutMs = properties.rider().offlineTimeoutSeconds() * 1000L;
                rOnline = locOpt.get().online() &&
                        locOpt.get().lastSeenAt().toEpochMilli() >= System.currentTimeMillis() - timeoutMs;
            }
        }
        EtaResult eta = computeEta(order, rLat, rLng);
        return new TrackingEvent(
                eventType,
                order.getId(),
                order.getStatus(),
                order.getPaymentStatus(),
                order.getRiderId(),
                rLat,
                rLng,
                rOnline,
                eta.distanceKm(),
                eta.etaSeconds(),
                Instant.now()
        );
    }

    private void broadcast(TrackingEvent event) {
        // 1. WebSocket STOMP broadcast
        try {
            messagingTemplate.convertAndSend("/topic/orders/" + event.orderId(), event);
        } catch (Exception ex) {
            log.warn("WebSocket broadcast failed for order {}: {}", event.orderId(), ex.getMessage());
        }

        // 2. SSE fan-out
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(event.orderId());
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(event.eventType()).data(event));
            } catch (IOException | IllegalStateException ex) {
                removeEmitter(event.orderId(), emitter);
            }
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void sendHeartbeats() {
        emittersByOrder.forEach((orderId, list) -> {
            for (SseEmitter emitter : list) {
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                } catch (IOException | IllegalStateException ex) {
                    removeEmitter(orderId, emitter);
                }
            }
        });
    }

    private void removeEmitter(String orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emittersByOrder.remove(orderId, list);
            }
        }
    }
}
