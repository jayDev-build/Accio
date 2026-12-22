package com.accio.delivery.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import java.util.List;

public final class EvalDtos {

    private EvalDtos() {}

    public record GeoPoint(
            @DecimalMin("-90.0") @DecimalMax("90.0") double lat,
            @DecimalMin("-180.0") @DecimalMax("180.0") double lng
    ) {}

    public record ActorsRequest(
            @Min(0) @Max(100) int riders,
            @Min(0) @Max(100) int restaurants,
            @Min(0) @Max(100) int customers,
            @Valid GeoPoint near,
            @Min(1) @Max(20) Integer riderCapacity
    ) {}

    public record RiderActor(String id, String token, int capacity) {}

    public record BasicActor(String id, String token) {}

    public record ActorsResponse(
            List<RiderActor> riders,
            List<BasicActor> restaurants,
            List<BasicActor> customers
    ) {}
}
