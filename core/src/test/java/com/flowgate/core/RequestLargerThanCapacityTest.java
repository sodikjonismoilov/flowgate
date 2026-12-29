package com.flowgate.core;

import com.flowgate.core.inmemory.LeakyBucketRateLimiter;
import com.flowgate.core.inmemory.SlidingWindowCounterRateLimiter;
import com.flowgate.core.inmemory.SlidingWindowLogRateLimiter;
import com.flowgate.core.inmemory.TokenBucketRateLimiter;
import com.flowgate.core.model.Outcome;
import com.flowgate.core.model.RateLimitResult;
import com.flowgate.core.redis.RedisLeakyBucketRateLimiter;
import com.flowgate.core.redis.RedisSlidingWindowCounterRateLimiter;
import com.flowgate.core.redis.RedisSlidingWindowLogRateLimiter;
import com.flowgate.core.redis.RedisTokenBucketRateLimiter;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisConnectionException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A request for more units than a rule can ever hold gets "never", not a retry time, from
 * every algorithm in both backends, and does not use up any quota.
 */
@Testcontainers
class RequestLargerThanCapacityTest {

    private static final Duration WINDOW = Duration.ofMinutes(1);

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    static RedisClient client;

    @BeforeAll
    static void createClient() {
        client = RedisClient.create("redis://" + redis.getHost() + ":" + redis.getFirstMappedPort());
    }

    @AfterAll
    static void shutDownClient() {
        client.shutdown();
    }

    @ParameterizedTest
    @EnumSource(Algorithm.class)
    void inMemory(Algorithm algorithm) {
        RateLimiterConfig config = config(algorithm);
        assertNeverThenFullQuota(switch (algorithm) {
            case TOKEN_BUCKET -> new TokenBucketRateLimiter(config);
            case LEAKY_BUCKET -> new LeakyBucketRateLimiter(config);
            case SLIDING_WINDOW_LOG -> new SlidingWindowLogRateLimiter(config);
            case SLIDING_WINDOW_COUNTER -> new SlidingWindowCounterRateLimiter(config);
        });
    }

    @ParameterizedTest
    @EnumSource(Algorithm.class)
    void onRedis(Algorithm algorithm) {
        RateLimiterConfig config = config(algorithm);
        assertNeverThenFullQuota(switch (algorithm) {
            case TOKEN_BUCKET -> new RedisTokenBucketRateLimiter(config, client);
            case LEAKY_BUCKET -> new RedisLeakyBucketRateLimiter(config, client);
            case SLIDING_WINDOW_LOG -> new RedisSlidingWindowLogRateLimiter(config, client);
            case SLIDING_WINDOW_COUNTER -> new RedisSlidingWindowCounterRateLimiter(config, client);
        });
    }

    @Test
    void theAnswerIsTheSameWhenRedisIsDownAndThePolicyIsFailOpen() {
        var limiter = new FailSafeRateLimiter(config(Algorithm.TOKEN_BUCKET),
                () -> { throw new RedisConnectionException("down"); }, FailurePolicy.FAIL_OPEN);

        assertThat(limiter.tryAcquire("k", 11).outcome()).isEqualTo(Outcome.EXCEEDS_CAPACITY);
        assertThat(limiter.tryAcquire("k", 10).outcome()).isEqualTo(Outcome.FAILED_OPEN);
    }

    /** Capacity is 10 for every algorithm: the burst for the token bucket, the limit for the rest. */
    private static RateLimiterConfig config(Algorithm algorithm) {
        return switch (algorithm) {
            case TOKEN_BUCKET -> RateLimiterConfig.tokenBucket(5, WINDOW);
            case LEAKY_BUCKET -> RateLimiterConfig.leakyBucket(10, WINDOW);
            case SLIDING_WINDOW_LOG, SLIDING_WINDOW_COUNTER ->
                    RateLimiterConfig.slidingWindow(algorithm, 10, WINDOW);
        };
    }

    private static void assertNeverThenFullQuota(RateLimiter limiter) {
        String key = UUID.randomUUID().toString();

        RateLimitResult tooLarge = limiter.tryAcquire(key, 11);
        assertThat(tooLarge.allowed()).isFalse();
        assertThat(tooLarge.outcome()).isEqualTo(Outcome.EXCEEDS_CAPACITY);
        assertThat(tooLarge.canRetry()).isFalse();
        assertThat(tooLarge.retryAfter()).isZero();

        // Exactly the capacity still fits; one more is an ordinary denial with a retry time.
        assertThat(limiter.tryAcquire(key, 10).outcome()).isEqualTo(Outcome.ALLOWED);
        RateLimitResult denied = limiter.tryAcquire(key, 1);
        assertThat(denied.outcome()).isEqualTo(Outcome.DENIED);
        assertThat(denied.retryAfter()).isPositive();
    }
}
