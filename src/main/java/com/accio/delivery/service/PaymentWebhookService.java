package com.accio.delivery.service;

import com.accio.delivery.common.ApiException;
import com.accio.delivery.config.AppProperties;
import com.accio.delivery.domain.Order;
import com.accio.delivery.domain.PaymentStatus;
import com.accio.delivery.domain.PaymentWebhookEvent;
import com.accio.delivery.dto.PaymentDtos.PaymentWebhookEventPayload;
import com.accio.delivery.dto.PaymentDtos.PaymentWebhookResponse;
import com.accio.delivery.repository.OrderRepository;
import com.accio.delivery.repository.PaymentWebhookEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

@Service
public class PaymentWebhookService {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookService.class);
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final PaymentWebhookEventRepository eventRepository;
    private final OrderRepository orderRepository;
    private final TrackingService trackingService;
    private final ObjectMapper objectMapper;
    private final AppProperties properties;

    public PaymentWebhookService(
            PaymentWebhookEventRepository eventRepository,
            OrderRepository orderRepository,
            TrackingService trackingService,
            ObjectMapper objectMapper,
            AppProperties properties
    ) {
        this.eventRepository = eventRepository;
        this.orderRepository = orderRepository;
        this.trackingService = trackingService;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    @Transactional
    public PaymentWebhookResponse processWebhook(byte[] rawBody, String signatureHeader) {
        verifySignature(rawBody, signatureHeader);

        String rawPayload = new String(rawBody, StandardCharsets.UTF_8);
        PaymentWebhookEventPayload payload;
        try {
            payload = objectMapper.readValue(rawPayload, PaymentWebhookEventPayload.class);
        } catch (Exception ex) {
            throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Webhook body is not valid JSON");
        }

        if (!StringUtils.hasText(payload.id()) || !StringUtils.hasText(payload.type())) {
            throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Webhook event must include id and type");
        }

        // Idempotency check
        if (eventRepository.existsById(payload.id())) {
            return new PaymentWebhookResponse("duplicate", payload.id(),
                    payload.data() != null ? payload.data().orderId() : null);
        }

        String orderId = payload.data() != null ? payload.data().orderId() : null;
        BigDecimal amount = payload.data() != null ? payload.data().amount() : null;

        PaymentWebhookEvent eventRecord = new PaymentWebhookEvent(
                payload.id(), payload.type(), orderId, amount, rawPayload, signatureHeader, "PROCESSING"
        );
        try {
            eventRepository.saveAndFlush(eventRecord);
        } catch (DataIntegrityViolationException ex) {
            return new PaymentWebhookResponse("duplicate", payload.id(), orderId);
        }

        switch (payload.type()) {
            case "payment.succeeded" -> handlePaymentSucceeded(eventRecord, orderId, amount);
            case "payment.failed" -> handlePaymentFailed(eventRecord, orderId);
            default -> {
                eventRecord.setProcessedStatus("IGNORED");
                eventRepository.save(eventRecord);
                return new PaymentWebhookResponse("ignored", payload.id(), orderId);
            }
        }

        return new PaymentWebhookResponse("processed", payload.id(), orderId);
    }

    private void handlePaymentSucceeded(PaymentWebhookEvent eventRecord, String orderId, BigDecimal amount) {
        if (!StringUtils.hasText(orderId)) {
            throw ApiException.badRequest("MISSING_ORDER_ID", "payment.succeeded event requires data.order_id");
        }
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

        if (amount != null && amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw ApiException.badRequest("INVALID_AMOUNT", "Payment amount must be positive");
        }
        if (amount != null && order.getTotal().compareTo(amount) != 0) {
            throw ApiException.conflict("AMOUNT_MISMATCH",
                    "Payment amount " + amount + " does not match order total " + order.getTotal());
        }

        if (order.getPaymentStatus() != PaymentStatus.PAID) {
            Instant now = Instant.now();
            order.setPaymentStatus(PaymentStatus.PAID);
            order.setPaymentEventId(eventRecord.getId());
            order.setPaidAt(now);
            order.setUpdatedAt(now);
            orderRepository.save(order);
            trackingService.publishOrderEvent("payment_succeeded", order);
        }

        eventRecord.setProcessedStatus("PROCESSED");
        eventRepository.save(eventRecord);
        log.info("Processed payment.succeeded event {} for order {}", eventRecord.getId(), orderId);
    }

    private void handlePaymentFailed(PaymentWebhookEvent eventRecord, String orderId) {
        if (StringUtils.hasText(orderId)) {
            orderRepository.findByIdForUpdate(orderId).ifPresent(order -> {
                if (order.getPaymentStatus() == PaymentStatus.PENDING) {
                    order.setPaymentStatus(PaymentStatus.FAILED);
                    order.setUpdatedAt(Instant.now());
                    orderRepository.save(order);
                    trackingService.publishOrderEvent("payment_failed", order);
                }
            });
        }
        eventRecord.setProcessedStatus("PROCESSED");
        eventRepository.save(eventRecord);
    }

    public void verifySignature(byte[] rawBody, String signatureHeader) {
        if (!StringUtils.hasText(signatureHeader)) {
            throw ApiException.unauthorized("MISSING_SIGNATURE", "Missing X-Signature header");
        }
        String timestampStr = null;
        String providedSig = null;
        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                timestampStr = trimmed.substring(2).trim();
            } else if (trimmed.startsWith("v1=")) {
                providedSig = trimmed.substring(3).trim();
            }
        }
        if (!StringUtils.hasText(timestampStr) || !StringUtils.hasText(providedSig)) {
            throw ApiException.unauthorized("INVALID_SIGNATURE_FORMAT",
                    "X-Signature header must be formatted as t=<unix_seconds>,v1=<hex_hmac_sha256>");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampStr);
        } catch (NumberFormatException ex) {
            throw ApiException.unauthorized("INVALID_SIGNATURE_TIMESTAMP", "Invalid timestamp in X-Signature header");
        }

        long tolerance = properties.webhook().toleranceSeconds();
        long now = Instant.now().getEpochSecond();
        if (tolerance > 0 && Math.abs(now - timestamp) > tolerance) {
            throw ApiException.unauthorized("SIGNATURE_EXPIRED", "Webhook signature timestamp is outside tolerance window");
        }

        String secret = properties.webhook().secret();
        if (!StringUtils.hasText(secret)) {
            throw new IllegalStateException("Webhook secret is not configured");
        }

        String signedPayload = timestampStr + "." + new String(rawBody, StandardCharsets.UTF_8);
        String expectedSig = computeHmacSha256Hex(secret, signedPayload);

        boolean valid = MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                providedSig.toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
        if (!valid) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Webhook signature verification failed");
        }
    }

    public static String computeHmacSha256Hex(String secret, String message) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            byte[] hash = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", ex);
        }
    }
}
