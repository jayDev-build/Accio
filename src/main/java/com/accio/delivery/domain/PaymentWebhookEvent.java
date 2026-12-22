package com.accio.delivery.domain;

import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "payment_webhook_events")
public class PaymentWebhookEvent {

    @Id
    @Column(length = 255)
    private String id;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "order_id", length = 64)
    private String orderId;

    @Column(precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(name = "raw_payload", nullable = false, columnDefinition = "TEXT")
    private String rawPayload;

    @Column(name = "signature_header", nullable = false, length = 512)
    private String signatureHeader;

    @Column(name = "processed_status", nullable = false, length = 32)
    private String processedStatus;

    @Column(name = "received_at", nullable = false)
    private Instant receivedAt;

    public PaymentWebhookEvent() {}

    public PaymentWebhookEvent(String id, String eventType, String orderId, BigDecimal amount,
                               String rawPayload, String signatureHeader, String processedStatus) {
        this.id = id;
        this.eventType = eventType;
        this.orderId = orderId;
        this.amount = amount;
        this.rawPayload = rawPayload;
        this.signatureHeader = signatureHeader;
        this.processedStatus = processedStatus;
        this.receivedAt = Instant.now();
    }

    public String getId() { return id; }
    public String getEventType() { return eventType; }
    public String getOrderId() { return orderId; }
    public BigDecimal getAmount() { return amount; }
    public String getProcessedStatus() { return processedStatus; }
    public void setProcessedStatus(String processedStatus) { this.processedStatus = processedStatus; }
    public Instant getReceivedAt() { return receivedAt; }
}
