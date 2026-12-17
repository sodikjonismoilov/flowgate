package com.flowgate.core.inmemory;

import com.flowgate.core.NanoClock;
import com.flowgate.core.RateLimiter;
import com.flowgate.core.RateLimiterConfig;
import com.flowgate.core.model.RateLimitResult;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

public class SlidingWindowCounterRateLimiter implements RateLimiter {

    private static final class WindowState {
        private long currentCount;
        private long previousCount;
        private long windowStart;

        private WindowState(long currentCount, long previousCount, long windowStart) {
            this.currentCount = currentCount;
            this.previousCount = previousCount;
            this.windowStart = windowStart;
        }
    }

    private final RateLimiterConfig config;
    private final NanoClock clock;
    private final ConcurrentHashMap<String, WindowState> buckets;

    public SlidingWindowCounterRateLimiter(RateLimiterConfig config, NanoClock clock) {
        this.config = config;
        this.clock = clock;
        this.buckets = new ConcurrentHashMap<>();
    }

    @SuppressWarnings("unused")
    public SlidingWindowCounterRateLimiter(RateLimiterConfig config) {
        this(config, System::nanoTime);
    }
    @Override
    public RateLimiterConfig config() {
        return config;
    }

    @Override
    public RateLimitResult tryAcquire(String key) {
        return tryAcquire(key, 1);
    }

    @Override
    public RateLimitResult tryAcquire(String key, int tokens) {
        long now = clock.nanoTime();
        long windowNanos = config.window().toNanos();
        int limit = config.limit();

        AtomicReference<RateLimitResult> result = new AtomicReference<>();

        buckets.compute(key, (k, currentState) -> {
            if (currentState == null) {
                currentState = new WindowState(0, 0, now);
            }

            if (now - currentState.windowStart >= windowNanos) {
                long numWindowsPassed = (now - currentState.windowStart) / windowNanos;
                currentState.previousCount = (numWindowsPassed == 1) ? currentState.currentCount : 0;
                currentState.currentCount = 0;
                currentState.windowStart += numWindowsPassed * windowNanos;
            }

            double elapsedFraction = Math.clamp(
                    (double) (now - currentState.windowStart) / windowNanos,
                    0.0d,
                    1.0d);
            long estimatedCount = currentState.currentCount +
                    (long) Math.floor(currentState.previousCount * (1.0 - elapsedFraction));

            if (estimatedCount + tokens > limit) {
                long nanosUntilReset = Math.max(0, windowNanos - (now - currentState.windowStart));
                Duration retryAfter = retryAfter(
                        currentState, now - currentState.windowStart, windowNanos, tokens);
                result.set(RateLimitResult.rejected(
                        limit,
                        Instant.now().plusNanos(nanosUntilReset),
                        retryAfter
                ));
                return currentState;
            }

            currentState.currentCount += tokens;
            long remaining = Math.max(0, limit - (currentState.currentCount +
                    (long) Math.floor(currentState.previousCount * (1.0 - elapsedFraction))));
            long nanosUntilReset = Math.max(0, windowNanos - (now - currentState.windowStart));
            result.set(RateLimitResult.allowed(
                    limit,
                    remaining,
                    Instant.now().plusNanos(nanosUntilReset)
            ));
            return currentState;
        });

        return result.get();
    }

    /**
     * How long until {@code tokens} would fit, assuming no other traffic. Waiting for the
     * window to end is not enough: its requests still count afterwards, as the previous
     * window, until enough of them have faded.
     */
    private Duration retryAfter(WindowState state, long elapsedNanos, long windowNanos, int tokens) {
        long room = (long) config.limit() - tokens - state.currentCount;
        double nanos = room >= 0
                ? fadeNanos(state.previousCount, room, windowNanos) - elapsedNanos
                : (windowNanos - elapsedNanos)
                        + fadeNanos(state.currentCount, Math.max(0, config.limit() - tokens), windowNanos);
        // Round up to the next millisecond: the estimate must drop strictly past the threshold.
        return Duration.ofMillis((long) (Math.max(0, nanos) / 1_000_000) + 1);
    }

    /** Time into a window at which {@code floor(count * (1 - t / window))} drops to {@code room}. */
    private static double fadeNanos(long count, long room, long windowNanos) {
        return count <= room ? 0 : (double) windowNanos * (count - room - 1) / count;
    }
}