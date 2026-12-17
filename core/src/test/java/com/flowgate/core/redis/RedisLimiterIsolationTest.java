package com.flowgate.core.redis;

import com.flowgate.core.Algorithm;
import com.flowgate.core.RateLimiter;
import com.flowgate.core.RateLimiterConfig;
import io.lettuce.core.RedisClient;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;

/** Limiters with different limits must not share state, even for the same caller key. */
@Testcontainers
class RedisLimiterIsolationTest {

    private static final Duration WINDOW = Duration.ofMinutes(1);

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @Test
    void differentLimitsDoNotShareState() {
        RedisClient client = RedisClient.create("redis://" + redis.getHost() + ":" + redis.getFirstMappedPort());
        try {
            assertIsolated("token bucket", limit -> new RedisTokenBucketRateLimiter(
                    RateLimiterConfig.tokenBucket(limit, WINDOW, limit), client));
            assertIsolated("leaky bucket", limit -> new RedisLeakyBucketRateLimiter(
                    RateLimiterConfig.leakyBucket(limit, WINDOW), client));
            assertIsolated("sliding window log", limit -> new RedisSlidingWindowLogRateLimiter(
                    RateLimiterConfig.slidingWindow(Algorithm.SLIDING_WINDOW_LOG, limit, WINDOW), client));
            assertIsolated("sliding window counter", limit -> new RedisSlidingWindowCounterRateLimiter(
                    RateLimiterConfig.slidingWindow(Algorithm.SLIDING_WINDOW_COUNTER, limit, WINDOW), client));
        } finally {
            client.shutdown();
        }
    }

    private static void assertIsolated(String name, IntFunction<RateLimiter> withLimit) {
        withLimit.apply(5).tryAcquire("user:1");
        assertThat(withLimit.apply(100).tryAcquire("user:1").remaining()).as(name).isEqualTo(99);
    }
}
