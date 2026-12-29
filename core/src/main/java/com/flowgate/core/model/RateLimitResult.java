package com.flowgate.core.model;

import java.time.Duration;
import java.time.Instant;

/**
 * Immutable result of a single rate-limit check.
 *
 * <p>Contains everything needed to:
 * <ol>
 *   <li>Decide whether to allow or reject the request ({@link #allowed()}, and {@link #outcome()} for the reason)</li>
 *   <li>Populate standard HTTP rate-limit response headers:
 *       <ul>
 *         <li>{@code X-RateLimit-Limit}: {@link #limit()}</li>
 *         <li>{@code X-RateLimit-Remaining}: {@link #remaining()}</li>
 *         <li>{@code X-RateLimit-Reset}: {@link #resetAt()} (as epoch seconds)</li>
 *         <li>{@code Retry-After}: {@link #retryAfterSeconds()} (only when {@link #canRetry()})</li>
 *       </ul>
 *   </li>
 * </ol>
 *
 * <p>We use a Java {@code record} here because the result is purely data —
 * no behavior, no mutable state. Records give us equals/hashCode/toString for free.
 */
public record RateLimitResult(
        Outcome  outcome,     // why the request was allowed or rejected
        long     limit,       // the configured max requests per window
        long     remaining,   // permits left in the current window (0 when rejected)
        Instant  resetAt,     // when the current window resets (useful for X-RateLimit-Reset)
        Duration retryAfter   // how long to wait before retrying (only meaningful when canRetry())
) {

    /** true = request should proceed; false = reject with 429. */
    public boolean allowed() {
        return outcome == Outcome.ALLOWED || outcome == Outcome.FAILED_OPEN;
    }

    /**
     * Whether a rejected request can succeed later. False when it asked for more than the rule
     * can ever hold: {@link #retryAfter()} is then zero and must not be sent to the client.
     */
    public boolean canRetry() {
        return outcome == Outcome.DENIED;
    }

    /**
     * {@link #retryAfter()} in whole seconds, rounded up, for the {@code Retry-After} header.
     * Rounding down would tell clients to come back before a permit is available, and turn
     * any wait under a second into "retry now".
     */
    public long retryAfterSeconds() {
        return retryAfter.plusNanos(999_999_999).toSeconds();
    }

    /**
     * Factory method for an allowed result.
     * retryAfter is Duration.ZERO — the caller should not include a Retry-After header.
     */
    public static RateLimitResult allowed(long limit, long remaining, Instant resetAt) {
        return new RateLimitResult(Outcome.ALLOWED, limit, remaining, resetAt, Duration.ZERO);
    }

    /** Factory method for a request let through uncounted because the backend is unreachable. */
    public static RateLimitResult failedOpen(long limit, Instant resetAt) {
        return new RateLimitResult(Outcome.FAILED_OPEN, limit, limit, resetAt, Duration.ZERO);
    }

    /**
     * Factory method for a rejected result.
     * remaining is 0 — no more permits available.
     */
    public static RateLimitResult rejected(long limit, Instant resetAt, Duration retryAfter) {
        return new RateLimitResult(Outcome.DENIED, limit, 0, resetAt, retryAfter);
    }

    /** Factory method for a request larger than the rule's capacity, which can never succeed. */
    public static RateLimitResult exceedsCapacity(long limit) {
        return new RateLimitResult(Outcome.EXCEEDS_CAPACITY, limit, 0, Instant.now(), Duration.ZERO);
    }
}
