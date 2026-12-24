package com.accio.delivery.controller;

import com.accio.delivery.dto.RiderDtos.*;
import com.accio.delivery.security.AuthPrincipal;
import com.accio.delivery.service.DispatchService;
import com.accio.delivery.service.RiderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Rider GPS pings, active dispatch offers, and offer acceptance")
public class RiderController {

    private final RiderService riderService;
    private final DispatchService dispatchService;

    public RiderController(RiderService riderService, DispatchService dispatchService) {
        this.riderService = riderService;
        this.dispatchService = dispatchService;
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Record a rider location ping (stored in Redis GEO with 60s offline TTL)")
    public ResponseEntity<LocationPingResponse> updateLocation(
            @PathVariable String id,
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody LocationPingRequest request
    ) {
        return ResponseEntity.ok(riderService.updateLocation(id, principal, request));
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "List active pending dispatch offers for a rider")
    public ResponseEntity<OffersResponse> getOffers(
            @PathVariable String id,
            @AuthenticationPrincipal AuthPrincipal principal
    ) {
        return ResponseEntity.ok(riderService.getOffers(id, principal));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Accept a pending dispatch offer (concurrency-safe, respects rider capacity)")
    public ResponseEntity<AcceptOfferResponse> acceptOffer(
            @PathVariable String id,
            @PathVariable String offerId,
            @AuthenticationPrincipal AuthPrincipal principal
    ) {
        riderService.assertRiderAccess(id, principal);
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId));
    }
}
