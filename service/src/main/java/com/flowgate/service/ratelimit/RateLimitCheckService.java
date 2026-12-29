package com.flowgate.service.ratelimit;

import com.flowgate.core.RateLimiter;
import com.flowgate.core.RateLimiterConfig;
import com.flowgate.core.model.RateLimitResult;
import com.flowgate.core.redis.RedisLeakyBucketRateLimiter;
import com.flowgate.core.redis.RedisSlidingWindowCounterRateLimiter;
import com.flowgate.core.redis.RedisSlidingWindowLogRateLimiter;
import com.flowgate.core.redis.RedisTokenBucketRateLimiter;
import com.flowgate.core.redis.SharedRedisConnection;
import org.springframework.stereotype.Component;

import com.flowgate.core.FailurePolicy;
import com.flowgate.core.FailSafeRateLimiter;
import org.springframework.beans.factory.annotation.Value;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Single source of truth for "is this key allowed to proceed" — shared by
 * {@link com.flowgate.service.grpc.GrpcRateLimitService} and the REST fallback
 * controller. Both transports decode their own wire format into a
 * {@link RateLimitCheckRequest} and delegate here, so the limiter cache,
 * algorithm dispatch, and validation rules exist in exactly one place.
 *
 * <h3>Limiter caching</h3>
 * Mirrors {@code RateLimitAspect}'s pattern: a {@link RateLimiter} is cheap to
 * reuse because all mutable state lives in Redis, so instances are cached by
 * {@code (algorithm, limit, windowMillis)}. They all use one {@link SharedRedisConnection}:
 * callers choose the limit and window, so a connection per rule would let any caller
 * open as many as they liked.
 */
@Component
public class RateLimitCheckService {

    private final SharedRedisConnection redis;

    private final ConcurrentHashMap<String, RateLimiter> limiterCache = new ConcurrentHashMap<>();


    private final FailurePolicy failurePolicy;
    private final MeterRegistry meterRegistry;

    public RateLimitCheckService(
            SharedRedisConnection redis,
            @Value("${flowgate.failure-policy:FAIL_OPEN}") FailurePolicy failurePolicy,
            MeterRegistry meterRegistry) {
        this.redis = redis;
        this.failurePolicy = failurePolicy;
        this.meterRegistry = meterRegistry;
    }

    public RateLimitResult check(RateLimitCheckRequest request) {
        validate(request);
        RateLimiter limiter = getOrCreateLimiter(request);
        String namespacedKey = namespacedKey(request.tenantId(), request.key());
        String algorithmTag = request.algorithm().name();

        Timer.Sample sample = Timer.start(meterRegistry);
        RateLimitResult result = limiter.tryAcquire(namespacedKey);
        sample.stop(meterRegistry.timer("flowgate.check.duration", "algorithm", algorithmTag));

        meterRegistry.counter("flowgate.requests", "algorithm", algorithmTag,
                "outcome", result.outcome().metricTag()).increment();

        return result;
    }

    /**
     * Joins tenant and key so that no two pairs produce the same string. A ":" inside the
     * tenant is escaped, otherwise tenant "a:b" with key "c" and tenant "a" with key "b:c"
     * would share a counter. The key needs no escaping: it is everything after the first ":".
     */
    private static String namespacedKey(String tenantId, String key) {
        return tenantId.replace("%", "%25").replace(":", "%3A") + ":" + key;
    }

    private void validate(RateLimitCheckRequest request) {
        if (request.tenantId() == null || request.tenantId().isBlank()) {
            throw new IllegalArgumentException("tenant_id must be set");
        }
        if (request.key() == null || request.key().isBlank()) {
            throw new IllegalArgumentException("key must be set");
        }
        if (request.algorithm() == null) {
            throw new IllegalArgumentException("algorithm must be set");
        }
        if (request.limit() <= 0) {
            throw new IllegalArgumentException("limit must be positive, got: " + request.limit());
        }
        if (request.window() == null || request.window().isZero() || request.window().isNegative()) {
            throw new IllegalArgumentException("window must be positive");
        }
    }

    private RateLimiter getOrCreateLimiter(RateLimitCheckRequest request) {
        String cacheKey = request.algorithm() + ":" + request.limit() + ":" + request.window().toMillis();
        return limiterCache.computeIfAbsent(cacheKey, k -> createLimiter(request));
    }

    private RateLimiter createLimiter(RateLimitCheckRequest request) {
        int limit = request.limit();
        var window = request.window();
        var algorithm = request.algorithm();

        RateLimiterConfig config = switch (algorithm) {
            case TOKEN_BUCKET -> RateLimiterConfig.tokenBucket(limit, window);
            case LEAKY_BUCKET -> RateLimiterConfig.leakyBucket(limit, window);
            case SLIDING_WINDOW_LOG, SLIDING_WINDOW_COUNTER ->
                    RateLimiterConfig.slidingWindow(algorithm, limit, window);
        };

        Supplier<RateLimiter> delegateSupplier = () -> switch (algorithm) {
            case TOKEN_BUCKET -> new RedisTokenBucketRateLimiter(config, redis.get());
            case LEAKY_BUCKET -> new RedisLeakyBucketRateLimiter(config, redis.get());
            case SLIDING_WINDOW_LOG -> new RedisSlidingWindowLogRateLimiter(config, redis.get());
            case SLIDING_WINDOW_COUNTER -> new RedisSlidingWindowCounterRateLimiter(config, redis.get());
        };

        return new FailSafeRateLimiter(config, delegateSupplier, failurePolicy);
    }
}
