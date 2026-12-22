package com.accio.delivery.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.List;

public final class RiderDtos {

    private RiderDtos() {}

    public record LocationPingRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng,
            Double heading,
            Double speedKmh
    ) {}

    public record LocationPingResponse(
            String riderId,
            double lat,
            double lng,
            boolean online,
            Instant recordedAt
    ) {}

    public record OfferSummary(
            String offerId,
            String orderId
    ) {}

    public record OffersResponse(
            List<OfferSummary> offers
    ) {}

    public record AcceptOfferResponse(
            String offerId,
            String orderId,
            String riderId,
            String status,
            int activeOrderCount,
            int capacity
    ) {}
}
