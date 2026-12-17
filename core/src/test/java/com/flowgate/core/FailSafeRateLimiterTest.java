package com.flowgate.core;

import com.flowgate.core.model.RateLimitResult;
import io.lettuce.core.RedisConnectionException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link FailSafeRateLimiter}.
 *
 * <p>No Redis needed: the delegate is a stub, and "Redis is down" is simulated by
 * throwing {@link RedisConnectionException}, which is exactly what a Lettuce-backed
 * limiter throws when it cannot connect.
 *
 * <p>The most important test here is {@link #constructionFailureIsHandledByPolicy()}:
 * it pins the lazy-{@code Supplier} fix. With an eagerly constructed delegate, the
 * exception would escape before the decorator existed and the policy would never run.
 */
class FailSafeRateLimiterTest {

    private static final RateLimiterConfig CONFIG =
            RateLimiterConfig.slidingWindow(Algorithm.SLIDING_WINDOW_LOG, 5, Duration.ofMinutes(1));

    private static final RedisConnectionException REDIS_DOWN =
            new RedisConnectionException("Unable to connect to localhost:6379");

    @Test
    void delegatesWhenBackendIsHealthy() {
        RateLimitResult expected = RateLimitResult.allowed(5, 4, Instant.now());
        var limiter = new FailSafeRateLimiter(CONFIG, () -> stub(expected), FailurePolicy.FAIL_CLOSED);

        assertThat(limiter.tryAcquire("k")).isSameAs(expected);
    }

    @Test
    void constructionFailureIsHandledByPolicy() {
        Supplier<RateLimiter> throwingConstructor = () -> { throw REDIS_DOWN; };

        var open = new FailSafeRateLimiter(CONFIG, throwingConstructor, FailurePolicy.FAIL_OPEN);
        var closed = new FailSafeRateLimiter(CONFIG, throwingConstructor, FailurePolicy.FAIL_CLOSED);

        assertThat(open.tryAcquire("k").allowed()).isTrue();
        assertThat(closed.tryAcquire("k").allowed()).isFalse();
    }

    @Test
    void failOpenAllowsWithFullQuotaWhenRedisCallFails() {
        var limiter = new FailSafeRateLimiter(CONFIG, () -> throwingStub(), FailurePolicy.FAIL_OPEN);

        RateLimitResult result = limiter.tryAcquire("k");

        assertThat(result.allowed()).isTrue();
        assertThat(result.limit()).isEqualTo(5);
        assertThat(result.remaining()).isEqualTo(5);
    }

    @Test
    void failClosedRejectsWithRetryAfterWhenRedisCallFails() {
        var limiter = new FailSafeRateLimiter(CONFIG, () -> throwingStub(), FailurePolicy.FAIL_CLOSED);

        RateLimitResult result = limiter.tryAcquire("k");

        assertThat(result.allowed()).isFalse();
        assertThat(result.remaining()).isZero();
        assertThat(result.retryAfter()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void nonRedisExceptionsAreNotSwallowed() {
        var limiter = new FailSafeRateLimiter(CONFIG,
                () -> { throw new IllegalStateException("a real bug"); }, FailurePolicy.FAIL_OPEN);

        assertThatThrownBy(() -> limiter.tryAcquire("k"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("a real bug");
    }

    @Test
    void failedConstructionIsRetriedOnNextCall() {
        AtomicInteger attempts = new AtomicInteger();
        RateLimitResult healthy = RateLimitResult.allowed(5, 4, Instant.now());
        Supplier<RateLimiter> flaky = () -> {
            if (attempts.incrementAndGet() == 1) {
                throw REDIS_DOWN;
            }
            return stub(healthy);
        };
        var limiter = new FailSafeRateLimiter(CONFIG, flaky, FailurePolicy.FAIL_CLOSED);

        assertThat(limiter.tryAcquire("k").allowed()).isFalse();   // Redis down: policy applies
        assertThat(limiter.tryAcquire("k")).isSameAs(healthy);     // Redis back: self-heals
        assertThat(limiter.tryAcquire("k")).isSameAs(healthy);
        assertThat(attempts).hasValue(2);                          // built once after recovery
    }

    @Test
    void concurrentFirstCallersBuildTheDelegateOnce() throws Exception {
        AtomicInteger constructions = new AtomicInteger();
        RateLimitResult healthy = RateLimitResult.allowed(5, 4, Instant.now());
        var limiter = new FailSafeRateLimiter(CONFIG, () -> {
            constructions.incrementAndGet();
            return stub(healthy);
        }, FailurePolicy.FAIL_OPEN);

        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<RateLimitResult>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return limiter.tryAcquire("k");
                }));
            }
            start.countDown();
            for (Future<RateLimitResult> f : futures) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isSameAs(healthy);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(constructions).hasValue(1);
    }

    @Test
    void exposesTheConfigItWasGiven() {
        var limiter = new FailSafeRateLimiter(CONFIG, () -> throwingStub(), FailurePolicy.FAIL_OPEN);
        assertThat(limiter.config()).isSameAs(CONFIG);
    }

    private static RateLimiter stub(RateLimitResult result) {
        return new RateLimiter() {
            @Override public RateLimitResult tryAcquire(String key) { return result; }
            @Override public RateLimitResult tryAcquire(String key, int tokens) { return result; }
            @Override public RateLimiterConfig config() { return CONFIG; }
        };
    }

    private static RateLimiter throwingStub() {
        return new RateLimiter() {
            @Override public RateLimitResult tryAcquire(String key) { throw REDIS_DOWN; }
            @Override public RateLimitResult tryAcquire(String key, int tokens) { throw REDIS_DOWN; }
            @Override public RateLimiterConfig config() { return CONFIG; }
        };
    }

    @Test
    void concurrentCallersShareOneFailedAttemptInsteadOfQueueing() throws Exception {
        var limiter = new FailSafeRateLimiter(CONFIG, () -> {
            sleep(500);   // a connect timeout
            throw REDIS_DOWN;
        }, FailurePolicy.FAIL_OPEN);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            long start = System.nanoTime();
            List<Future<RateLimitResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> limiter.tryAcquire("k")));
            }
            for (Future<RateLimitResult> f : futures) {
                assertThat(f.get(10, TimeUnit.SECONDS).allowed()).isTrue();
            }
            // Queued behind a lock this takes 8 x 500ms = 4s.
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        } finally {
            pool.shutdownNow();
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
