package com.accio.delivery.controller;

import com.accio.delivery.dto.SupportDtos.AskSupportRequest;
import com.accio.delivery.dto.SupportDtos.AskSupportResponse;
import com.accio.delivery.security.AuthPrincipal;
import com.accio.delivery.service.SupportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/support")
@Tag(name = "AI Support", description = "Tool-grounded order support Q&A and delay classification")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @Operation(summary = "Ask 'where is my order?' or 'why is it late?' grounded in live tool calls")
    public ResponseEntity<AskSupportResponse> ask(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody AskSupportRequest request
    ) {
        return ResponseEntity.ok(supportService.ask(principal, request));
    }
}
