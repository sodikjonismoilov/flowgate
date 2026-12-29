package com.flowgate.core.redis;

import com.flowgate.core.Algorithm;
import com.flowgate.core.RateLimiter;
import com.flowgate.core.RateLimiterConfig;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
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

/** Two rules applied to the same key must each keep their own count. */
@Testcontainers
class RedisRuleIsolationTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    static RedisClient client;
    static StatefulRedisConnection<String, String> connection;

    private final String key = "user:" + UUID.randomUUID();

    @BeforeAll
    static void connect() {
        client = RedisClient.create("redis://" + redis.getHost() + ":" + redis.getFirstMappedPort());
        connection = client.connect();
    }

    @AfterAll
    static void disconnect() {
        client.shutdown();
    }

    @ParameterizedTest
    @EnumSource(Algorithm.class)
    void rulesWithDifferentLimitsDoNotShareState(Algorithm algorithm) {
        exhaust(limiter(algorithm, 5, MINUTE));

        assertThat(limiter(algorithm, 3, MINUTE).tryAcquire(key).remaining()).isEqualTo(2);
    }

    @ParameterizedTest
    @EnumSource(Algorithm.class)
    void rulesWithDifferentWindowsDoNotShareState(Algorithm algorithm) {
        exhaust(limiter(algorithm, 5, MINUTE));

        assertThat(limiter(algorithm, 5, Duration.ofHours(1)).tryAcquire(key).remaining()).isEqualTo(4);
    }

    @ParameterizedTest
    @EnumSource(Algorithm.class)
    void theSameRuleStillSharesStateAcrossInstances(Algorithm algorithm) {
        exhaust(limiter(algorithm, 5, MINUTE));

        // Same window written differently: 60s and 1m are one rule.
        assertThat(limiter(algorithm, 5, Duration.ofSeconds(60)).tryAcquire(key).allowed()).isFalse();
    }

    @Test
    void tokenBucketsWithDifferentBurstsDoNotShareState() {
        exhaust(limiter(Algorithm.TOKEN_BUCKET, 5, MINUTE));

        var bursty = new RedisTokenBucketRateLimiter(RateLimiterConfig.tokenBucket(5, MINUTE, 10), connection);
        assertThat(bursty.tryAcquire(key).remaining()).isEqualTo(9);
    }

    private void exhaust(RateLimiter limiter) {
        assertThat(limiter.tryAcquire(key, 5).allowed()).isTrue();
        assertThat(limiter.tryAcquire(key).allowed()).isFalse();
    }

    private static RateLimiter limiter(Algorithm algorithm, int limit, Duration window) {
        return switch (algorithm) {
            case TOKEN_BUCKET -> new RedisTokenBucketRateLimiter(
                    RateLimiterConfig.tokenBucket(limit, window, limit), connection);
            case LEAKY_BUCKET -> new RedisLeakyBucketRateLimiter(
                    RateLimiterConfig.leakyBucket(limit, window), connection);
            case SLIDING_WINDOW_LOG -> new RedisSlidingWindowLogRateLimiter(
                    RateLimiterConfig.slidingWindow(algorithm, limit, window), connection);
            case SLIDING_WINDOW_COUNTER -> new RedisSlidingWindowCounterRateLimiter(
                    RateLimiterConfig.slidingWindow(algorithm, limit, window), connection);
        };
    }
}
