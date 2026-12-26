package com.accio.delivery.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisRateLimiterService implements RateLimiterService {

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimiterService.class);
    private static final String KEY_PREFIX = "ratelimit:";

    // Atomic fixed-window INCR + PEXPIRE Lua script returning {currentCount, ttlMs}
    private static final DefaultRedisScript<List> RATE_LIMIT_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('INCR', KEYS[1]) " +
                    "if current == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end " +
                    "local ttl = redis.call('PTTL', KEYS[1]) " +
                    "if ttl < 0 then redis.call('PEXPIRE', KEYS[1], ARGV[1]); ttl = tonumber(ARGV[1]) end " +
                    "return {current, ttl}",
            List.class
    );

    private final StringRedisTemplate redis;

    public RedisRateLimiterService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    @SuppressWarnings("unchecked")
    public RateLimitResult tryConsume(String bucketKey, int limit, long windowSeconds) {
        String key = KEY_PREFIX + bucketKey;
        long windowMs = windowSeconds * 1000L;
        List<Number> result;
        try {
            result = redis.execute(RATE_LIMIT_SCRIPT, List.of(key), Long.toString(windowMs));
        } catch (RuntimeException ex) {
            log.warn("Redis rate limiter unavailable (failing open for {}): {}", bucketKey, ex.getMessage());
            long resetEpoch = Instant.now().getEpochSecond() + windowSeconds;
            return new RateLimitResult(true, limit, limit, resetEpoch, 0L);
        }

        long current = (result != null && !result.isEmpty()) ? result.get(0).longValue() : 1L;
        long ttlMs = (result != null && result.size() > 1) ? result.get(1).longValue() : windowMs;
        long retryAfter = Math.max(1L, (long) Math.ceil(ttlMs / 1000.0));
        long resetEpoch = Instant.now().getEpochSecond() + retryAfter;
        boolean allowed = current <= limit;
        int remaining = (int) Math.max(0, limit - current);

        return new RateLimitResult(allowed, limit, remaining, resetEpoch, allowed ? 0L : retryAfter);
    }
}
