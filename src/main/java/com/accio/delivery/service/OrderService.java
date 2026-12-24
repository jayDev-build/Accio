package com.accio.delivery.service;

import com.accio.delivery.common.ApiException;
import com.accio.delivery.config.AppProperties;
import com.accio.delivery.domain.*;
import com.accio.delivery.dto.OrderDtos.*;
import com.accio.delivery.repository.*;
import com.accio.delivery.security.AuthPrincipal;
import com.accio.delivery.security.Role;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final DispatchOfferRepository offerRepository;
    private final OrderStateMachine stateMachine;
    private final RiderLocationStore locationStore;
    private final TrackingService trackingService;
    private final DispatchService dispatchService;
    private final AppProperties properties;

    public OrderService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            OrderStatusHistoryRepository historyRepository,
            DispatchOfferRepository offerRepository,
            OrderStateMachine stateMachine,
            RiderLocationStore locationStore,
            TrackingService trackingService,
            DispatchService dispatchService,
            AppProperties properties
    ) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.historyRepository = historyRepository;
        this.offerRepository = offerRepository;
        this.stateMachine = stateMachine;
        this.locationStore = locationStore;
        this.trackingService = trackingService;
        this.dispatchService = dispatchService;
        this.properties = properties;
    }

    public record CreateOrderResult(OrderResponse order, boolean replayed) {}

    @Transactional
    public CreateOrderResult createOrder(AuthPrincipal principal, String idempotencyKey, CreateOrderRequest request) {
        if (principal.role() != Role.CUSTOMER && principal.role() != Role.ADMIN) {
            throw ApiException.forbidden("FORBIDDEN_ROLE", "Only customers or admins can place orders");
        }
        if (!StringUtils.hasText(idempotencyKey)) {
            throw ApiException.badRequest("MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        String trimmedKey = idempotencyKey.trim();
        if (trimmedKey.length() > 255) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 255 characters");
        }

        BigDecimal computedTotal = resolveTotal(request);
        String requestHash = hashRequest(request, computedTotal);

        // Check existing idempotent order first
        Optional<Order> existingOpt = orderRepository.findByCustomerIdAndIdempotencyKey(principal.id(), trimmedKey);
        if (existingOpt.isPresent()) {
            Order existing = existingOpt.get();
            if (!existing.getRequestHash().equals(requestHash)) {
                throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                        "Idempotency-Key was already used with a different request payload");
            }
            return new CreateOrderResult(toResponse(existing), true);
        }

        Restaurant restaurant = restaurantRepository.findById(request.restaurantId())
                .orElseThrow(() -> ApiException.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found"));

        Instant now = Instant.now();
        Order order = new Order();
        order.setId("ord_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        order.setCustomerId(principal.id());
        order.setRestaurantId(restaurant.getId());
        order.setIdempotencyKey(trimmedKey);
        order.setRequestHash(requestHash);
        order.setStatus(OrderStatus.PLACED);
        order.setPaymentStatus(PaymentStatus.PENDING);
        order.setTotal(computedTotal);
        order.setDeliveryAddress(request.deliveryAddress());
        order.setDropoffLat(request.dropoffLat() != null ? request.dropoffLat() : restaurant.getLat() + 0.01);
        order.setDropoffLng(request.dropoffLng() != null ? request.dropoffLng() : restaurant.getLng() + 0.01);
        order.setPlacedAt(now);
        order.setUpdatedAt(now);

        if (request.items() != null) {
            for (OrderItemRequest itemReq : request.items()) {
                BigDecimal unitPrice = itemReq.unitPrice() != null
                        ? itemReq.unitPrice().setScale(2, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
                order.addItem(new OrderItem(itemReq.name(), itemReq.quantity(), unitPrice));
            }
        }

        try {
            order = orderRepository.saveAndFlush(order);
        } catch (DataIntegrityViolationException ex) {
            // Concurrent identical request won the unique constraint race
            Order winner = orderRepository.findByCustomerIdAndIdempotencyKey(principal.id(), trimmedKey)
                    .orElseThrow(() -> ex);
            if (!winner.getRequestHash().equals(requestHash)) {
                throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                        "Idempotency-Key was already used with a different request payload");
            }
            return new CreateOrderResult(toResponse(winner), true);
        }

        historyRepository.save(new OrderStatusHistory(
                order.getId(), null, OrderStatus.PLACED, principal.id(), principal.role().name(), "Order placed"
        ));

        Order savedOrder = order;
        afterCommit(() -> trackingService.publishOrderEvent("status", savedOrder));
        return new CreateOrderResult(toResponse(order), false);
    }

    @Transactional
    public OrderResponse updateStatus(String orderId, AuthPrincipal principal, UpdateOrderStatusRequest request) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));

        OrderStatus current = order.getStatus();
        OrderStatus target = request.status();

        // Ownership & role checks
        verifyStatusActorOwnership(order, principal);
        stateMachine.validateTransition(current, target, principal.role());

        // M6: only accept order after payment succeeds
        if (target == OrderStatus.ACCEPTED && order.getPaymentStatus() != PaymentStatus.PAID) {
            throw ApiException.conflict("PAYMENT_REQUIRED",
                    "Order cannot be accepted before payment succeeds (payment_status=" + order.getPaymentStatus() + ")");
        }

        // Rider must be assigned before PICKED_UP
        if (target == OrderStatus.PICKED_UP && order.getRiderId() == null) {
            throw ApiException.conflict("RIDER_NOT_ASSIGNED",
                    "Cannot mark order PICKED_UP before a rider is assigned");
        }

        Instant now = Instant.now();
        order.setStatus(target);
        order.setUpdatedAt(now);

        switch (target) {
            case ACCEPTED -> order.setAcceptedAt(now);
            case READY -> order.setReadyAt(now);
            case PICKED_UP -> order.setPickedUpAt(now);
            case DELIVERED -> {
                order.setDeliveredAt(now);
                releaseRiderSlot(order.getRiderId());
            }
            case CANCELLED -> {
                order.setCancelledAt(now);
                order.setCancellationReason(request.reason());
                offerRepository.cancelPendingOffersForOrder(order.getId(), now);
                releaseRiderSlot(order.getRiderId());
            }
            default -> {}
        }

        order = orderRepository.save(order);
        historyRepository.save(new OrderStatusHistory(
                order.getId(), current, target, principal.id(), principal.role().name(), request.reason()
        ));

        Order saved = order;
        afterCommit(() -> {
            trackingService.publishOrderEvent("status", saved);
            if (target == OrderStatus.READY) {
                dispatchService.dispatchOrder(saved.getId());
            }
        });

        return toResponse(order);
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(String orderId, AuthPrincipal principal) {
        Order order = getAuthorizedOrder(orderId, principal);
        return toResponse(order);
    }

    @Transactional(readOnly = true)
    public Order getAuthorizedOrder(String orderId, AuthPrincipal principal) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));
        if (principal.role() == Role.ADMIN) {
            return order;
        }
        if (principal.role() == Role.CUSTOMER && order.getCustomerId().equals(principal.id())) {
            return order;
        }
        if (principal.role() == Role.RESTAURANT && isRestaurantOwner(order.getRestaurantId(), principal.id())) {
            return order;
        }
        if (principal.role() == Role.RIDER) {
            if (principal.id().equals(order.getRiderId())) {
                return order;
            }
            boolean hasOffer = offerRepository.findByOrderId(orderId).stream()
                    .anyMatch(o -> o.getRiderId().equals(principal.id()) && o.getStatus() == OfferStatus.PENDING);
            if (hasOffer) {
                return order;
            }
        }
        throw ApiException.forbidden("FORBIDDEN", "You do not have access to this order");
    }

    @Transactional(readOnly = true)
    public List<OrderResponse> listOrders(AuthPrincipal principal) {
        List<Order> orders = switch (principal.role()) {
            case ADMIN -> orderRepository.findAll();
            case CUSTOMER -> orderRepository.findByCustomerIdOrderByPlacedAtDesc(principal.id());
            case RESTAURANT -> {
                List<String> restaurantIds = restaurantRepository.findByOwnerUserId(principal.id())
                        .stream().map(Restaurant::getId).toList();
                yield restaurantIds.isEmpty() ? List.of() : orderRepository.findByRestaurantIdInOrderByPlacedAtDesc(restaurantIds);
            }
            case RIDER -> orderRepository.findByRiderIdOrderByPlacedAtDesc(principal.id());
        };
        return orders.stream().map(this::toResponse).toList();
    }

    public OrderResponse toResponse(Order order) {
        List<OrderItemResponse> itemResponses = order.getItems().stream()
                .map(i -> new OrderItemResponse(i.getName(), i.getQuantity(), i.getUnitPrice()))
                .toList();

        List<StatusHistoryResponse> historyResponses = historyRepository.findByOrderIdOrderByCreatedAtAsc(order.getId())
                .stream()
                .map(h -> new StatusHistoryResponse(
                        h.getFromStatus(), h.getToStatus(), h.getActorId(), h.getActorRole(), h.getReason(), h.getCreatedAt()))
                .toList();

        RiderLocationSnapshot riderLoc = null;
        Double rLat = null;
        Double rLng = null;
        if (order.getRiderId() != null) {
            Optional<RiderLocationStore.RiderLocation> locOpt = locationStore.getLocation(order.getRiderId());
            if (locOpt.isPresent()) {
                var loc = locOpt.get();
                long timeoutMs = properties.rider().offlineTimeoutSeconds() * 1000L;
                boolean online = loc.online() &&
                        loc.lastSeenAt().toEpochMilli() >= System.currentTimeMillis() - timeoutMs;
                riderLoc = new RiderLocationSnapshot(loc.lat(), loc.lng(), loc.lastSeenAt(), online);
                rLat = loc.lat();
                rLng = loc.lng();
            }
        }
        TrackingService.EtaResult eta = trackingService.computeEta(order, rLat, rLng);

        return new OrderResponse(
                order.getId(),
                order.getStatus(),
                order.getTotal(),
                order.getPaymentStatus(),
                order.getCustomerId(),
                order.getRestaurantId(),
                order.getRiderId(),
                order.getDeliveryAddress(),
                order.getDropoffLat(),
                order.getDropoffLng(),
                order.getCancellationReason(),
                eta.etaSeconds(),
                eta.distanceKm(),
                riderLoc,
                itemResponses,
                historyResponses,
                order.getPlacedAt(),
                order.getPaidAt(),
                order.getAcceptedAt(),
                order.getReadyAt(),
                order.getAssignedAt(),
                order.getPickedUpAt(),
                order.getDeliveredAt(),
                order.getCancelledAt(),
                order.getUpdatedAt()
        );
    }

    private void verifyStatusActorOwnership(Order order, AuthPrincipal principal) {
        if (principal.role() == Role.ADMIN) {
            return;
        }
        switch (principal.role()) {
            case CUSTOMER -> {
                if (!order.getCustomerId().equals(principal.id())) {
                    throw ApiException.forbidden("FORBIDDEN", "You do not own this order");
                }
            }
            case RESTAURANT -> {
                if (!isRestaurantOwner(order.getRestaurantId(), principal.id())) {
                    throw ApiException.forbidden("FORBIDDEN", "You do not own the restaurant for this order");
                }
            }
            case RIDER -> {
                if (!principal.id().equals(order.getRiderId())) {
                    throw ApiException.forbidden("FORBIDDEN", "You are not the assigned rider for this order");
                }
            }
        }
    }

    private boolean isRestaurantOwner(String restaurantId, String userId) {
        return restaurantRepository.findById(restaurantId)
                .map(r -> r.getOwnerUserId().equals(userId) || r.getId().equals(userId))
                .orElse(false);
    }

    private void releaseRiderSlot(String riderId) {
        if (riderId == null) {
            return;
        }
        riderRepository.findByIdForUpdate(riderId).ifPresent(rider -> {
            rider.setActiveOrderCount(rider.getActiveOrderCount() - 1);
            riderRepository.save(rider);
        });
    }

    private BigDecimal resolveTotal(CreateOrderRequest request) {
        boolean hasItems = request.items() != null && !request.items().isEmpty();
        if (hasItems) {
            BigDecimal sum = BigDecimal.ZERO;
            boolean anyPrice = false;
            for (OrderItemRequest item : request.items()) {
                if (item.unitPrice() != null) {
                    anyPrice = true;
                    sum = sum.add(item.unitPrice().multiply(BigDecimal.valueOf(item.quantity())));
                }
            }
            if (anyPrice && sum.compareTo(BigDecimal.ZERO) > 0) {
                return sum.setScale(2, RoundingMode.HALF_UP);
            }
        }
        if (request.total() != null && request.total().compareTo(BigDecimal.ZERO) > 0) {
            return request.total().setScale(2, RoundingMode.HALF_UP);
        }
        throw ApiException.badRequest("INVALID_ORDER_TOTAL",
                "Provide items with positive unit_price or a positive total");
    }

    private String hashRequest(CreateOrderRequest request, BigDecimal total) {
        StringBuilder sb = new StringBuilder();
        sb.append(request.restaurantId()).append('|')
                .append(total.toPlainString()).append('|')
                .append(Objects.toString(request.dropoffLat(), "")).append('|')
                .append(Objects.toString(request.dropoffLng(), "")).append('|');
        if (request.items() != null) {
            for (OrderItemRequest i : request.items()) {
                sb.append(i.name()).append(':').append(i.quantity()).append(':')
                        .append(i.unitPrice() != null ? i.unitPrice().toPlainString() : "").append(',');
            }
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private void afterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }
}
