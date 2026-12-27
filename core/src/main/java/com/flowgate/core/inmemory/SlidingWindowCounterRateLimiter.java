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
        if (tokens > config.capacity()) {
            return RateLimitResult.exceedsCapacity(config.limit());
        }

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

            // Multiply before dividing: 10 * (1 - 0.9) is just under 1 in floating point.
            long nanosLeft = Math.clamp(windowNanos - (now - currentState.windowStart), 0L, windowNanos);
            long weightedPrevious = (long) ((double) currentState.previousCount * nanosLeft / windowNanos);
            long estimatedCount = currentState.currentCount + weightedPrevious;

            if (estimatedCount + tokens > limit) {
                long nanosUntilReset = Math.max(0, windowNanos - (now - currentState.windowStart));
                result.set(RateLimitResult.rejected(
                        limit,
                        Instant.now().plusNanos(nanosUntilReset),
                        Duration.ofNanos(nanosUntilFits(currentState, tokens, now))
                ));
                return currentState;
            }

            currentState.currentCount += tokens;
            long remaining = Math.max(0, limit - (currentState.currentCount + weightedPrevious));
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
     * Time until the older window has faded enough for a rejected request to fit: the first
     * instant where {@code floor(count * (1 - elapsed / window)) <= room}. The window reset is
     * not that instant, because the full count still applies when the next window starts.
     */
    private long nanosUntilFits(WindowState state, int tokens, long now) {
        long windowNanos = config.window().toNanos();
        long waitFrom = state.windowStart;
        long fading = state.previousCount;
        long room = config.limit() - tokens - state.currentCount;
        if (room < 0) {
            // The current window alone is too full, so this can only fit in the next one,
            // where today's current count is the one fading.
            waitFrom += windowNanos;
            fading = state.currentCount;
            room = config.limit() - tokens;
        }
        long excess = fading - room - 1;
        // floor(windowNanos * excess / fading), split up so the product cannot overflow
        long fitsAfter = windowNanos / fading * excess + windowNanos % fading * excess / fading + 1;
        return waitFrom + fitsAfter - now;
    }

}