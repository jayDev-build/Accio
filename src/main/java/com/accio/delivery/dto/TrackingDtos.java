package com.accio.delivery.dto;

import com.accio.delivery.domain.OrderStatus;
import com.accio.delivery.domain.PaymentStatus;

import java.time.Instant;

public final class TrackingDtos {

    private TrackingDtos() {}

    public record TrackingEvent(
            String eventType,
            String orderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            String riderId,
            Double riderLat,
            Double riderLng,
            Boolean riderOnline,
            Double distanceKm,
            Integer etaSeconds,
            Instant timestamp
    ) {}
}
