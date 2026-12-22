package com.accio.delivery.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "false")
public class InMemoryRateLimiterService implements RateLimiterService {

    private static final class Window {
        volatile long startEpochMs;
        final AtomicInteger count = new AtomicInteger(0);

        Window(long startEpochMs) {
            this.startEpochMs = startEpochMs;
        }
    }

    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    @Override
    public RateLimitResult tryConsume(String bucketKey, int limit, long windowSeconds) {
        long nowMs = System.currentTimeMillis();
        long windowMs = windowSeconds * 1000L;

        Window window = windows.compute(bucketKey, (k, existing) -> {
            if (existing == null || (nowMs - existing.startEpochMs) >= windowMs) {
                return new Window(nowMs);
            }
            return existing;
        });

        int current;
        long start;
        synchronized (window) {
            if ((nowMs - window.startEpochMs) >= windowMs) {
                window.startEpochMs = nowMs;
                window.count.set(0);
            }
            start = window.startEpochMs;
            current = window.count.incrementAndGet();
        }

        long elapsedMs = nowMs - start;
        long remainingMs = Math.max(0L, windowMs - elapsedMs);
        long retryAfter = Math.max(1L, (long) Math.ceil(remainingMs / 1000.0));
        long resetEpoch = Instant.now().getEpochSecond() + retryAfter;
        boolean allowed = current <= limit;
        int remaining = Math.max(0, limit - current);

        // Occasional opportunistic cleanup if map grows large
        if (windows.size() > 10_000) {
            long cutoff = nowMs - (windowMs * 2);
            windows.entrySet().removeIf(e -> e.getValue().startEpochMs < cutoff);
        }

        return new RateLimitResult(allowed, limit, remaining, resetEpoch, allowed ? 0L : retryAfter);
    }

    public void clearAll() {
        windows.clear();
    }
}
