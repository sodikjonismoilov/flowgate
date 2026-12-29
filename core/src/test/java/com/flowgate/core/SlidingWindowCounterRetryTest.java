package com.flowgate.core;

import com.flowgate.core.inmemory.SlidingWindowCounterRateLimiter;
import com.flowgate.core.model.RateLimitResult;
import com.flowgate.core.redis.RedisSlidingWindowCounterRateLimiter;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The sliding window counter's retry time is exact: one tick earlier the request is still
 * rejected, and at that time it is allowed. A tick is 1ms on Redis and 1ns in memory.
 *
 * <p>Each case sends {@code first} units at time 0, {@code second} at {@code secondAt}, then
 * asks for {@code requested} units, which must be rejected.
 */
@Testcontainers
class SlidingWindowCounterRetryTest {

    private static final long WINDOW_MS = 60_000;
    private static final long START_MS = 1_000_000;

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    static RedisClient client;
    static StatefulRedisConnection<String, String> connection;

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
    @CsvSource({
            // limit, first, secondAt, second, requested
            "10, 10,      0,  0, 1",    // full at once: fits just after the next window starts
            "10, 10,      0,  0, 10",   // needs everything back
            " 1,  1,      0,  0, 1",
            " 7,  7,  12345,  0, 3",    // counts that do not divide the window evenly
            "10, 10,  90000,  5, 1",    // fits later in this window, as the previous one fades
            "10, 10,  90000,  5, 6",    // too big for this window, fits in the next
            "10,  8,  61000,  3, 1",
    })
    void retryTimeIsExact(int limit, int first, long secondAt, int second, int requested) {
        var config = RateLimiterConfig.slidingWindow(
                Algorithm.SLIDING_WINDOW_COUNTER, limit, Duration.ofMillis(WINDOW_MS));

        AtomicLong millis = new AtomicLong(START_MS);
        assertExact(new RedisSlidingWindowCounterRateLimiter(config, connection, millis::get),
                millis, Duration.ofMillis(1), first, secondAt, second, requested);

        AtomicLong nanos = new AtomicLong(START_MS * 1_000_000);
        assertExact(new SlidingWindowCounterRateLimiter(config, nanos::get),
                nanos, Duration.ofNanos(1), first, secondAt, second, requested);
    }

    private static void assertExact(RateLimiter limiter, AtomicLong clock, Duration tick,
                                    int first, long secondAt, int second, int requested) {
        String key = UUID.randomUUID().toString();
        assertThat(limiter.tryAcquire(key, first).allowed()).isTrue();
        clock.addAndGet(Duration.ofMillis(secondAt).dividedBy(tick));
        if (second > 0) {
            assertThat(limiter.tryAcquire(key, second).allowed()).isTrue();
        }

        RateLimitResult rejected = limiter.tryAcquire(key, requested);
        assertThat(rejected.allowed()).isFalse();

        clock.addAndGet(rejected.retryAfter().dividedBy(tick) - 1);
        assertThat(limiter.tryAcquire(key, requested).allowed()).as("one tick early").isFalse();
        clock.addAndGet(1);
        assertThat(limiter.tryAcquire(key, requested).allowed()).as("at the retry time").isTrue();
    }
}
