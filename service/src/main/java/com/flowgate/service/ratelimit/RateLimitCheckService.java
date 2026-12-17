package com.flowgate.service.ratelimit;

import com.flowgate.core.RateLimiter;
import com.flowgate.core.RateLimiterConfig;
import com.flowgate.core.model.RateLimitResult;
import com.flowgate.core.redis.RedisLeakyBucketRateLimiter;
import com.flowgate.core.redis.RedisSlidingWindowCounterRateLimiter;
import com.flowgate.core.redis.RedisSlidingWindowLogRateLimiter;
import com.flowgate.core.redis.RedisTokenBucketRateLimiter;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.springframework.stereotype.Component;

import com.flowgate.core.FailurePolicy;
import com.flowgate.core.FailSafeRateLimiter;
import com.flowgate.core.SingleFlight;
import org.springframework.beans.factory.annotation.Value;

import java.util.function.Supplier;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Single source of truth for "is this key allowed to proceed" — shared by
 * {@link com.flowgate.service.grpc.GrpcRateLimitService} and the REST fallback
 * controller. Both transports decode their own wire format into a
 * {@link RateLimitCheckRequest} and delegate here, so the
 * algorithm dispatch and validation rules exist in exactly one place.
 *
 * <h3>One connection, no limiter cache</h3>
 * Callers choose the limit and window, so anything kept per config could be grown
 * without bound by varying them. All limiters therefore share one Redis connection,
 * and a {@link RateLimiter} is built per request: with the connection shared and all
 * mutable state in Redis, it is only a small wrapper object.
 */
@Component
public class RateLimitCheckService {

    /** Opened on first use, so a Redis outage can't stop startup. */
    private final Supplier<StatefulRedisConnection<String, String>> connection;
    private final FailurePolicy failurePolicy;
    private final MeterRegistry meterRegistry;

    public RateLimitCheckService(
            RedisClient redisClient,
            @Value("${flowgate.failure-policy:FAIL_OPEN}") FailurePolicy failurePolicy,
            MeterRegistry meterRegistry) {
        this.connection = new SingleFlight<>(redisClient::connect);
        this.failurePolicy = failurePolicy;
        this.meterRegistry = meterRegistry;
    }

    public RateLimitResult check(RateLimitCheckRequest request) {
        validate(request);
        RateLimiter limiter = createLimiter(request);
        String namespacedKey = request.tenantId() + ":" + request.key();
        String algorithmTag = request.algorithm().name();

        Timer.Sample sample = Timer.start(meterRegistry);
        RateLimitResult result = limiter.tryAcquire(namespacedKey);
        sample.stop(meterRegistry.timer("flowgate.check.duration", "algorithm", algorithmTag));

        meterRegistry.counter("flowgate.requests", "algorithm", algorithmTag,
                "outcome", result.allowed() ? "allowed" : "denied").increment();

        return result;
    }

    private void validate(RateLimitCheckRequest request) {
        if (request.tenantId() == null || request.tenantId().isBlank()) {
            throw new IllegalArgumentException("tenant_id must be set");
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
            case TOKEN_BUCKET -> new RedisTokenBucketRateLimiter(config, connection.get());
            case LEAKY_BUCKET -> new RedisLeakyBucketRateLimiter(config, connection.get());
            case SLIDING_WINDOW_LOG -> new RedisSlidingWindowLogRateLimiter(config, connection.get());
            case SLIDING_WINDOW_COUNTER -> new RedisSlidingWindowCounterRateLimiter(config, connection.get());
        };

        return new FailSafeRateLimiter(config, delegateSupplier, failurePolicy);
    }
}
