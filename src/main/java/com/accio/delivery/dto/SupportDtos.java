package com.accio.delivery.dto;

import com.accio.delivery.domain.OrderStatus;
import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;

public final class SupportDtos {

    private SupportDtos() {}

    public record AskSupportRequest(
            @JsonAlias({"orderId"}) String orderId,
            @NotBlank @Size(max = 1000) String question
    ) {}

    public record ToolCallRecord(
            String tool,
            Map<String, Object> arguments,
            Map<String, Object> result
    ) {}

    public record AskSupportResponse(
            String orderId,
            String answer,
            OrderStatus orderStatus,
            boolean isDelayed,
            String delayReason,
            String delaySummary,
            List<ToolCallRecord> toolCalls,
            String mode
    ) {}

    public record OpsDelayEntry(
            String orderId,
            OrderStatus status,
            String customerId,
            String restaurantId,
            String riderId,
            boolean isDelayed,
            String delayReason,
            String delaySummary,
            long elapsedSeconds
    ) {}

    public record OpsDelaysResponse(
            int totalActiveOrders,
            int delayedCount,
            Map<String, Long> countsByReason,
            List<OpsDelayEntry> orders
    ) {}
}
