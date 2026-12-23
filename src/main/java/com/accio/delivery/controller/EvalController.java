package com.accio.delivery.controller;

import com.accio.delivery.dto.EvalDtos.ActorsRequest;
import com.accio.delivery.dto.EvalDtos.ActorsResponse;
import com.accio.delivery.service.EvalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval", description = "Automated evaluation test hooks (enabled via EVAL_ENABLED=true)")
public class EvalController {

    private final EvalService evalService;

    public EvalController(EvalService evalService) {
        this.evalService = evalService;
    }

    @PostMapping("/actors")
    @Operation(summary = "Provision test riders, restaurants, and customers with JWT tokens")
    public ResponseEntity<ActorsResponse> createActors(@Valid @RequestBody ActorsRequest request) {
        return ResponseEntity.ok(evalService.createActors(request));
    }
}
