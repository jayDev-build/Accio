package com.accio.delivery.security;

import com.accio.delivery.common.ErrorResponse;
import com.accio.delivery.config.AppProperties;
import com.accio.delivery.service.RateLimiterService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;

/**
 * Registered explicitly inside SecurityConfig after JwtAuthenticationFilter so authenticated
 * user IDs are available for per-user rate limit buckets.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final long WINDOW_SECONDS = 60L;

    private final RateLimiterService rateLimiterService;
    private final AppProperties properties;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(
            RateLimiterService rateLimiterService,
            AppProperties properties,
            ObjectMapper objectMapper
    ) {
        this.rateLimiterService = rateLimiterService;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.rateLimit().enabled()) {
            return true;
        }
        String path = request.getRequestURI();
        return path == null
                || path.startsWith("/api/health")
                || path.startsWith("/actuator")
                || path.startsWith("/docs")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/v3/api-docs")
                || path.startsWith("/ws")
                || path.startsWith("/api/eval");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String path = request.getRequestURI();
        String method = request.getMethod();
        BucketConfig bucket = resolveBucket(method, path);
        String subject = resolveSubject(request, bucket.preferIp());

        String key = bucket.name() + ":" + subject;
        RateLimiterService.RateLimitResult result = rateLimiterService.tryConsume(key, bucket.limit(), WINDOW_SECONDS);

        response.setHeader("X-RateLimit-Limit", String.valueOf(result.limit()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(result.remaining()));
        response.setHeader("X-RateLimit-Reset", String.valueOf(result.resetEpochSeconds()));

        if (!result.allowed()) {
            response.setHeader("Retry-After", String.valueOf(result.retryAfterSeconds()));
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            ErrorResponse body = ErrorResponse.of(
                    HttpStatus.TOO_MANY_REQUESTS.value(),
                    HttpStatus.TOO_MANY_REQUESTS.getReasonPhrase(),
                    "RATE_LIMITED",
                    "Too many requests. Please retry after " + result.retryAfterSeconds() + " second(s).",
                    path,
                    Map.of("bucket", bucket.name(), "retry_after_seconds", result.retryAfterSeconds())
            );
            objectMapper.writeValue(response.getOutputStream(), body);
            return;
        }

        filterChain.doFilter(request, response);
    }

    private record BucketConfig(String name, int limit, boolean preferIp) {}

    private BucketConfig resolveBucket(String method, String path) {
        var cfg = properties.rateLimit();
        if ("POST".equalsIgnoreCase(method) && path.matches("^/api/riders/[^/]+/location$")) {
            return new BucketConfig("rider_location", cfg.riderLocationPerMinute(), false);
        }
        if ("POST".equalsIgnoreCase(method) && path.equals("/api/support/ask")) {
            return new BucketConfig("support_ask", cfg.supportPerMinute(), false);
        }
        if ("POST".equalsIgnoreCase(method) && path.equals("/api/payments/webhook")) {
            return new BucketConfig("payment_webhook", cfg.webhookPerMinute(), true);
        }
        if (path.startsWith("/api/auth/")) {
            return new BucketConfig("auth", cfg.authPerMinute(), true);
        }
        return new BucketConfig("default", cfg.defaultPerMinute(), false);
    }

    private String resolveSubject(HttpServletRequest request, boolean preferIp) {
        if (!preferIp) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.getPrincipal() instanceof AuthPrincipal principal) {
                return "u:" + principal.id();
            }
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return "ip:" + forwarded.split(",")[0].trim();
        }
        String addr = request.getRemoteAddr();
        return "ip:" + (addr != null ? addr : "unknown");
    }
}
