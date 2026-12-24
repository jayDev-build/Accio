package com.accio.delivery.controller;

import com.accio.delivery.dto.PaymentDtos.PaymentWebhookResponse;
import com.accio.delivery.service.PaymentWebhookService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "HMAC-SHA256 signed payment webhook processing")
public class PaymentWebhookController {

    private final PaymentWebhookService webhookService;

    public PaymentWebhookController(PaymentWebhookService webhookService) {
        this.webhookService = webhookService;
    }

    @PostMapping("/webhook")
    @Operation(summary = "Receive signed payment webhook events (idempotent)")
    public ResponseEntity<PaymentWebhookResponse> handleWebhook(
            @RequestBody byte[] rawBody,
            @RequestHeader(value = "X-Signature", required = false) String signatureHeader
    ) {
        return ResponseEntity.ok(webhookService.processWebhook(rawBody, signatureHeader));
    }
}
