package com.accio.delivery.service;

import com.accio.delivery.common.ApiException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisDispatchLockService implements DispatchLockService {

    private static final String LOCK_PREFIX = "lock:dispatch:";
    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final StringRedisTemplate redis;

    public RedisDispatchLockService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public <T> T withLock(String lockKey, Duration ttl, Supplier<T> action) {
        String fullKey = LOCK_PREFIX + lockKey;
        String token = UUID.randomUUID().toString();
        long deadline = System.currentTimeMillis() + 3000L;
        while (true) {
            Boolean acquired = redis.opsForValue().setIfAbsent(fullKey, token, ttl);
            if (Boolean.TRUE.equals(acquired)) {
                try {
                    return action.get();
                } finally {
                    redis.execute(UNLOCK_SCRIPT, List.of(fullKey), token);
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                throw ApiException.conflict("LOCK_TIMEOUT", "Resource is busy; please retry");
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw ApiException.conflict("LOCK_INTERRUPTED", "Lock wait interrupted");
            }
        }
    }

    @Override
    public boolean tryWithLock(String lockKey, Duration ttl, Runnable action) {
        String fullKey = LOCK_PREFIX + lockKey;
        String token = UUID.randomUUID().toString();
        Boolean acquired = redis.opsForValue().setIfAbsent(fullKey, token, ttl);
        if (!Boolean.TRUE.equals(acquired)) {
            return false;
        }
        try {
            action.run();
            return true;
        } finally {
            redis.execute(UNLOCK_SCRIPT, List.of(fullKey), token);
        }
    }
}
