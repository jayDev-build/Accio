package com.accio.delivery.service;

import java.time.Duration;
import java.util.function.Supplier;

public interface DispatchLockService {
    <T> T withLock(String lockKey, Duration ttl, Supplier<T> action);
    boolean tryWithLock(String lockKey, Duration ttl, Runnable action);
}
