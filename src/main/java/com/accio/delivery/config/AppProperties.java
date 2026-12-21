package com.accio.delivery.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Jwt jwt,
        Webhook webhook,
        Eval eval,
        RedisProps redis,
        RiderProps rider,
        DispatchProps dispatch,
        SurgeProps surge,
        RateLimitProps rateLimit,
        LlmProps llm,
        TrackingProps tracking
) {
    public record Jwt(String secret, long expirationSeconds) {}
    public record Webhook(String secret, long toleranceSeconds) {}
    public record Eval(boolean enabled, boolean seedRidersOnline) {}
    public record RedisProps(boolean enabled) {}
    public record RiderProps(long offlineTimeoutSeconds, long cleanupIntervalMs, double averageSpeedKmh) {}
    public record DispatchProps(
            boolean enabled,
            double radiusKm,
            long offerTimeoutSeconds,
            long schedulerIntervalMs,
            int maxCandidates,
            boolean batchingEnabled,
            double maxBatchPickupDistanceKm,
            double maxBatchDropoffDistanceKm,
            double maxBatchBearingDiffDegrees,
            double maxBatchDetourKm
    ) {}
    public record SurgeProps(
            boolean enabled,
            double maxMultiplier,
            double radiusExpandFactor,
            double acceptedDemandWeight
    ) {}
    public record RateLimitProps(
            boolean enabled,
            int defaultPerMinute,
            int authPerMinute,
            int riderLocationPerMinute,
            int webhookPerMinute,
            int supportPerMinute
    ) {}
    public record LlmProps(String apiKey, String baseUrl, String model, long timeoutSeconds) {}
    public record TrackingProps(long sseTimeoutMs) {}
}
