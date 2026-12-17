package com.flowgate.core.inmemory;

import com.flowgate.core.Algorithm;
import com.flowgate.core.RateLimiterConfig;
import com.flowgate.core.model.RateLimitResult;
import org.junit.jupiter.api.Test;

import java.util.Random;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class SlidingWindowCounterRateLimiterTest {

    private final RateLimiterConfig config = RateLimiterConfig.slidingWindow(
            Algorithm.SLIDING_WINDOW_COUNTER, 10, Duration.ofMinutes(1));

    @Test
    void shouldAllowRequestWhenUnderLimit() {
        SlidingWindowCounterRateLimiter limiter = new SlidingWindowCounterRateLimiter(config);

        RateLimitResult result = limiter.tryAcquire("user:1");

        assertThat(result.allowed()).isTrue();
        assertThat(result.limit()).isEqualTo(10);
        assertThat(result.remaining()).isEqualTo(9);
    }

    @Test
    void shouldRejectRequestWhenAtLimit() {
        SlidingWindowCounterRateLimiter limiter = new SlidingWindowCounterRateLimiter(config);

        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire("user:1");
        }

        RateLimitResult result = limiter.tryAcquire("user:1");

        assertThat(result.allowed()).isFalse();
        assertThat(result.remaining()).isEqualTo(0);
        assertThat(result.retryAfter().toNanos()).isPositive();
    }

    @Test
    void shouldExpireOldEntriesAndAllowAgain() {
        long[] fakeTime = {0L};
        SlidingWindowCounterRateLimiter limiter = new SlidingWindowCounterRateLimiter(config, () -> fakeTime[0]);

        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire("user:1");
        }

        fakeTime[0] += Duration.ofMinutes(1).toNanos() + Duration.ofSeconds(30).toNanos();

        RateLimitResult result = limiter.tryAcquire("user:1");

        assertThat(result.allowed()).isTrue();
        assertThat(result.remaining()).isEqualTo(4);
    }

    /** Random histories: waiting retryAfter must be enough, and not noticeably too long. */
    @Test
    void retryAfterIsWhenTheRequestWouldBeAllowed() {
        Random random = new Random(42);
        int rejections = 0;
        for (int round = 0; round < 5_000; round++) {
            long[] fakeTime = {0L};
            int limit = 1 + random.nextInt(50);
            var config = RateLimiterConfig.slidingWindow(
                    Algorithm.SLIDING_WINDOW_COUNTER, limit, Duration.ofMinutes(1));
            var limiter = new SlidingWindowCounterRateLimiter(config, () -> fakeTime[0]);
            int tokens = 1 + random.nextInt(limit);

            for (int i = 0; i < 100; i++) {
                fakeTime[0] += random.nextLong(Duration.ofSeconds(3).toNanos());
                RateLimitResult result = limiter.tryAcquire("k", tokens);
                if (result.allowed()) {
                    continue;
                }
                rejections++;
                long wait = result.retryAfter().toNanos();
                long early = Math.max(0, wait - Duration.ofMillis(2).toNanos());
                fakeTime[0] += early;
                assertThat(limiter.tryAcquire("k", tokens).allowed()).as("2ms early").isFalse();
                fakeTime[0] += wait - early;
                assertThat(limiter.tryAcquire("k", tokens).allowed())
                        .as("round %d, after waiting %s", round, result.retryAfter()).isTrue();
                break;
            }
        }
        assertThat(rejections).isGreaterThan(1_000);
    }
}
