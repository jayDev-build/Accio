package com.accio.delivery.service;

import com.accio.delivery.config.AppProperties;
import com.accio.delivery.domain.*;
import com.accio.delivery.dto.SupportDtos.OpsDelayEntry;
import com.accio.delivery.dto.SupportDtos.OpsDelaysResponse;
import com.accio.delivery.repository.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Component
public class SupportTools {

    public record DelayClassification(boolean isDelayed, String reasonCode, String summary, long elapsedSeconds) {}

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final DispatchOfferRepository offerRepository;
    private final RiderLocationStore locationStore;
    private final TrackingService trackingService;
    private final AppProperties properties;

    public SupportTools(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            OrderStatusHistoryRepository historyRepository,
            DispatchOfferRepository offerRepository,
            RiderLocationStore locationStore,
            TrackingService trackingService,
            AppProperties properties
    ) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.historyRepository = historyRepository;
        this.offerRepository = offerRepository;
        this.locationStore = locationStore;
        this.trackingService = trackingService;
        this.properties = properties;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> executeTool(String toolName, String orderId) {
        return switch (toolName) {
            case "get_order_status" -> getOrderStatus(orderId);
            case "get_rider_location_and_eta" -> getRiderLocationAndEta(orderId);
            case "get_order_timeline" -> getOrderTimeline(orderId);
            case "classify_delay_reason" -> classifyDelayReasonMap(orderId);
            default -> Map.of("error", "Unknown tool: " + toolName);
        };
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getOrderStatus(String orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("found", false, "order_id", orderId);
        }
        String restaurantName = restaurantRepository.findById(order.getRestaurantId())
                .map(Restaurant::getName).orElse("Unknown Restaurant");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("found", true);
        result.put("order_id", order.getId());
        result.put("status", order.getStatus().name());
        result.put("payment_status", order.getPaymentStatus().name());
        result.put("total", order.getTotal());
        result.put("restaurant_id", order.getRestaurantId());
        result.put("restaurant_name", restaurantName);
        result.put("rider_assigned", order.getRiderId() != null);
        if (order.getRiderId() != null) {
            result.put("rider_id", order.getRiderId());
        }
        result.put("placed_at", order.getPlacedAt().toString());
        if (order.getCancellationReason() != null) {
            result.put("cancellation_reason", order.getCancellationReason());
        }
        result.put("item_count", order.getItems().size());
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getRiderLocationAndEta(String orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("found", false, "order_id", orderId);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", order.getId());
        result.put("status", order.getStatus().name());

        if (order.getRiderId() == null) {
            TrackingService.EtaResult eta = trackingService.computeEta(order, null, null);
            result.put("rider_assigned", false);
            if (eta.etaSeconds() != null) {
                result.put("eta_seconds", eta.etaSeconds());
                result.put("distance_km", eta.distanceKm());
            }
            List<DispatchOffer> offers = offerRepository.findByOrderId(orderId);
            long pending = offers.stream().filter(o -> o.getStatus() == OfferStatus.PENDING).count();
            long expired = offers.stream().filter(o -> o.getStatus() == OfferStatus.EXPIRED).count();
            result.put("pending_offers", pending);
            result.put("expired_offers", expired);
            return result;
        }

        result.put("rider_assigned", true);
        result.put("rider_id", order.getRiderId());
        Optional<RiderLocationStore.RiderLocation> locOpt = locationStore.getLocation(order.getRiderId());
        if (locOpt.isPresent()) {
            var loc = locOpt.get();
            long ageSeconds = Math.max(0, Duration.between(loc.lastSeenAt(), Instant.now()).getSeconds());
            boolean online = loc.online() && ageSeconds <= properties.rider().offlineTimeoutSeconds();
            TrackingService.EtaResult eta = trackingService.computeEta(order, loc.lat(), loc.lng());
            result.put("rider_online", online);
            result.put("lat", loc.lat());
            result.put("lng", loc.lng());
            result.put("last_ping_age_seconds", ageSeconds);
            result.put("distance_km", eta.distanceKm());
            result.put("eta_seconds", eta.etaSeconds());
        } else {
            boolean dbOnline = riderRepository.findById(order.getRiderId()).map(Rider::isOnline).orElse(false);
            result.put("rider_online", dbOnline);
            result.put("location_available", false);
        }
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getOrderTimeline(String orderId) {
        List<OrderStatusHistory> history = historyRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
        List<Map<String, Object>> events = new ArrayList<>();
        for (OrderStatusHistory h : history) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("from_status", h.getFromStatus() != null ? h.getFromStatus().name() : null);
            entry.put("to_status", h.getToStatus().name());
            entry.put("actor_role", h.getActorRole());
            if (h.getReason() != null) {
                entry.put("reason", h.getReason());
            }
            entry.put("timestamp", h.getCreatedAt().toString());
            events.add(entry);
        }
        return Map.of("order_id", orderId, "events", events);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> classifyDelayReasonMap(String orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("found", false, "order_id", orderId);
        }
        DelayClassification c = classifyDelay(order);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", orderId);
        result.put("is_delayed", c.isDelayed());
        result.put("delay_reason", c.reasonCode());
        result.put("summary", c.summary());
        result.put("elapsed_seconds", c.elapsedSeconds());
        return result;
    }

    public DelayClassification classifyDelay(Order order) {
        Instant now = Instant.now();
        long elapsedSeconds = Math.max(0, Duration.between(order.getPlacedAt(), now).getSeconds());

        if (order.getStatus() == OrderStatus.DELIVERED) {
            long total = order.getDeliveredAt() != null
                    ? Duration.between(order.getPlacedAt(), order.getDeliveredAt()).getSeconds()
                    : elapsedSeconds;
            return new DelayClassification(false, "DELIVERED",
                    "Order was delivered in " + formatDuration(total) + ".", total);
        }
        if (order.getStatus() == OrderStatus.CANCELLED) {
            String reason = order.getCancellationReason() != null ? " Reason: " + order.getCancellationReason() : "";
            return new DelayClassification(false, "CANCELLED",
                    "Order has been cancelled." + reason, elapsedSeconds);
        }

        // Check assigned rider offline status first if active
        if (order.getRiderId() != null && (order.getStatus() == OrderStatus.READY || order.getStatus() == OrderStatus.PICKED_UP)) {
            Optional<RiderLocationStore.RiderLocation> locOpt = locationStore.getLocation(order.getRiderId());
            boolean offline = locOpt.map(loc -> {
                long age = Duration.between(loc.lastSeenAt(), now).getSeconds();
                return !loc.online() || age > properties.rider().offlineTimeoutSeconds();
            }).orElseGet(() -> riderRepository.findById(order.getRiderId()).map(r -> !r.isOnline()).orElse(false));
            if (offline) {
                return new DelayClassification(true, "RIDER_OFFLINE",
                        "Assigned rider " + order.getRiderId() + " has not sent a location update in over "
                                + properties.rider().offlineTimeoutSeconds() + " seconds.",
                        elapsedSeconds);
            }
        }

        return switch (order.getStatus()) {
            case PLACED -> {
                if (order.getPaymentStatus() != PaymentStatus.PAID) {
                    boolean delayed = elapsedSeconds > 300;
                    yield new DelayClassification(delayed,
                            delayed ? "AWAITING_PAYMENT" : "ON_TIME",
                            delayed
                                    ? "Order is waiting for payment confirmation for " + formatDuration(elapsedSeconds) + "."
                                    : "Order was placed " + formatDuration(elapsedSeconds) + " ago and is awaiting payment.",
                            elapsedSeconds);
                }
                long sincePaid = order.getPaidAt() != null
                        ? Duration.between(order.getPaidAt(), now).getSeconds()
                        : elapsedSeconds;
                boolean delayed = sincePaid > 300;
                yield new DelayClassification(delayed,
                        delayed ? "RESTAURANT_ACCEPTANCE_DELAY" : "ON_TIME",
                        delayed
                                ? "Payment succeeded, but the restaurant has not accepted the order for " + formatDuration(sincePaid) + "."
                                : "Payment succeeded; waiting for the restaurant to accept (" + formatDuration(sincePaid) + ").",
                        elapsedSeconds);
            }
            case ACCEPTED -> {
                long sinceAccepted = order.getAcceptedAt() != null
                        ? Duration.between(order.getAcceptedAt(), now).getSeconds()
                        : elapsedSeconds;
                boolean delayed = sinceAccepted > 900;
                yield new DelayClassification(delayed,
                        delayed ? "RESTAURANT_PREP_DELAY" : "ON_TIME",
                        delayed
                                ? "Restaurant has been preparing the order for " + formatDuration(sinceAccepted) + ", longer than the 15-minute target."
                                : "Restaurant is preparing your order (" + formatDuration(sinceAccepted) + " elapsed since acceptance).",
                        elapsedSeconds);
            }
            case READY -> {
                long sinceReady = order.getReadyAt() != null
                        ? Duration.between(order.getReadyAt(), now).getSeconds()
                        : elapsedSeconds;
                if (order.getRiderId() == null) {
                    List<DispatchOffer> offers = offerRepository.findByOrderId(order.getId());
                    long expired = offers.stream().filter(o -> o.getStatus() == OfferStatus.EXPIRED).count();
                    long pending = offers.stream().filter(o -> o.getStatus() == OfferStatus.PENDING).count();
                    boolean delayed = sinceReady > 120 || expired > 0 || order.getDispatchAttempts() > 1;
                    String summary;
                    if (pending > 0) {
                        summary = "Order is ready and currently offered to a nearby rider (waiting " + formatDuration(sinceReady) + ").";
                    } else if (expired > 0) {
                        summary = "Order is ready, but " + expired + " rider offer(s) expired without acceptance; searching for another rider.";
                    } else {
                        summary = "Order is ready, but no available online rider has been assigned yet (waiting " + formatDuration(sinceReady) + ").";
                    }
                    yield new DelayClassification(delayed,
                            delayed ? "DISPATCH_NO_RIDER_FOUND" : "ON_TIME",
                            summary, elapsedSeconds);
                }
                long sinceAssigned = order.getAssignedAt() != null
                        ? Duration.between(order.getAssignedAt(), now).getSeconds()
                        : sinceReady;
                boolean delayed = sinceAssigned > 600;
                yield new DelayClassification(delayed,
                        delayed ? "RIDER_PICKUP_DELAY" : "ON_TIME",
                        delayed
                                ? "Rider " + order.getRiderId() + " was assigned " + formatDuration(sinceAssigned) + " ago and has not picked up the order yet."
                                : "Rider " + order.getRiderId() + " is assigned and heading to pick up the order.",
                        elapsedSeconds);
            }
            case PICKED_UP -> {
                long sincePickup = order.getPickedUpAt() != null
                        ? Duration.between(order.getPickedUpAt(), now).getSeconds()
                        : elapsedSeconds;
                boolean delayed = sincePickup > 1800;
                yield new DelayClassification(delayed,
                        delayed ? "RIDER_IN_TRANSIT_DELAY" : "ON_TIME",
                        delayed
                                ? "Order has been in transit for " + formatDuration(sincePickup) + ", longer than the 30-minute delivery target."
                                : "Rider " + order.getRiderId() + " has picked up the order and is on the way (" + formatDuration(sincePickup) + " in transit).",
                        elapsedSeconds);
            }
            default -> new DelayClassification(false, "ON_TIME", "Order is progressing normally.", elapsedSeconds);
        };
    }

    @Transactional(readOnly = true)
    public OpsDelaysResponse getOpsDelaysSummary() {
        List<Order> active = orderRepository.findByStatusNotInOrderByPlacedAtDesc(
                List.of(OrderStatus.DELIVERED, OrderStatus.CANCELLED));
        List<OpsDelayEntry> entries = new ArrayList<>();
        int delayedCount = 0;
        for (Order order : active) {
            DelayClassification c = classifyDelay(order);
            if (c.isDelayed()) {
                delayedCount++;
            }
            entries.add(new OpsDelayEntry(
                    order.getId(),
                    order.getStatus(),
                    order.getCustomerId(),
                    order.getRestaurantId(),
                    order.getRiderId(),
                    c.isDelayed(),
                    c.reasonCode(),
                    c.summary(),
                    c.elapsedSeconds()
            ));
        }
        Map<String, Long> counts = entries.stream()
                .collect(Collectors.groupingBy(OpsDelayEntry::delayReason, LinkedHashMap::new, Collectors.counting()));
        return new OpsDelaysResponse(active.size(), delayedCount, counts, entries);
    }

    private String formatDuration(long seconds) {
        if (seconds < 60) {
            return seconds + "s";
        }
        long mins = seconds / 60;
        long rem = seconds % 60;
        return rem == 0 ? mins + "m" : mins + "m " + rem + "s";
    }
}
