package com.accio.delivery.service;

public interface RateLimiterService {

    record RateLimitResult(boolean allowed, int limit, int remaining, long resetEpochSeconds, long retryAfterSeconds) {}

    RateLimitResult tryConsume(String bucketKey, int limit, long windowSeconds);
}
