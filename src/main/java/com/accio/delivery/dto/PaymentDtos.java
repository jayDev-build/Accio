package com.accio.delivery.dto;

import java.math.BigDecimal;

public final class PaymentDtos {

    private PaymentDtos() {}

    public record PaymentWebhookData(
            String orderId,
            BigDecimal amount
    ) {}

    public record PaymentWebhookEventPayload(
            String id,
            String type,
            PaymentWebhookData data
    ) {}

    public record PaymentWebhookResponse(
            String status,
            String eventId,
            String orderId
    ) {}
}
