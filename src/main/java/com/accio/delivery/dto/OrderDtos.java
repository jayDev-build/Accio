package com.accio.delivery.dto;

import com.accio.delivery.domain.OrderStatus;
import com.accio.delivery.domain.PaymentStatus;
import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public final class OrderDtos {

    private OrderDtos() {}

    public record OrderItemRequest(
            @NotBlank @Size(max = 255) String name,
            @JsonAlias({"qty"}) @Min(1) @Max(100) int quantity,
            @JsonAlias({"price", "unitPrice"}) @DecimalMin("0.00") BigDecimal unitPrice
    ) {}

    public record CreateOrderRequest(
            @JsonAlias({"restaurantId"}) @NotBlank String restaurantId,
            @Valid List<OrderItemRequest> items,
            @DecimalMin("0.01") BigDecimal total,
            @JsonAlias({"deliveryAddress"}) @Size(max = 500) String deliveryAddress,
            @JsonAlias({"dropoffLat", "delivery_lat", "deliveryLat"}) @DecimalMin("-90.0") @DecimalMax("90.0") Double dropoffLat,
            @JsonAlias({"dropoffLng", "delivery_lng", "deliveryLng"}) @DecimalMin("-180.0") @DecimalMax("180.0") Double dropoffLng
    ) {}

    public record UpdateOrderStatusRequest(
            @NotNull OrderStatus status,
            @Size(max = 500) String reason
    ) {}

    public record OrderItemResponse(
            String name,
            int quantity,
            BigDecimal unitPrice
    ) {}

    public record StatusHistoryResponse(
            OrderStatus fromStatus,
            OrderStatus toStatus,
            String actorId,
            String actorRole,
            String reason,
            Instant createdAt
    ) {}

    public record RiderLocationSnapshot(
            double lat,
            double lng,
            Instant updatedAt,
            boolean online
    ) {}

    public record OrderResponse(
            String id,
            OrderStatus status,
            BigDecimal total,
            PaymentStatus paymentStatus,
            String customerId,
            String restaurantId,
            String riderId,
            String deliveryAddress,
            double dropoffLat,
            double dropoffLng,
            String cancellationReason,
            Integer etaSeconds,
            Double distanceKm,
            RiderLocationSnapshot riderLocation,
            List<OrderItemResponse> items,
            List<StatusHistoryResponse> statusHistory,
            Instant placedAt,
            Instant paidAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant assignedAt,
            Instant pickedUpAt,
            Instant deliveredAt,
            Instant cancelledAt,
            Instant updatedAt
    ) {}

    public record RestaurantResponse(
            String id,
            String name,
            double lat,
            double lng,
            String address,
            boolean active
    ) {}
}
