package com.accio.delivery.controller;

import com.accio.delivery.dto.SupportDtos.OpsDelaysResponse;
import com.accio.delivery.service.SupportTools;
import com.accio.delivery.service.SurgeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ops")
@Tag(name = "Ops", description = "Operational delay classification & surge dashboard (ADMIN only)")
public class OpsController {

    private final SupportTools supportTools;
    private final SurgeService surgeService;

    public OpsController(SupportTools supportTools, SurgeService surgeService) {
        this.supportTools = supportTools;
        this.surgeService = surgeService;
    }

    @GetMapping("/delays")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Get active orders grouped by classified delay reason")
    public ResponseEntity<OpsDelaysResponse> getDelays() {
        return ResponseEntity.ok(supportTools.getOpsDelaysSummary());
    }

    @GetMapping("/surge")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Get live surge multiplier and demand/supply metrics for a coordinate or globally")
    public ResponseEntity<SurgeService.SurgeSnapshot> getSurge(
            @RequestParam(required = false) Double lat,
            @RequestParam(required = false) Double lng
    ) {
        return ResponseEntity.ok(surgeService.evaluateGlobalOrArea(lat, lng));
    }
}
