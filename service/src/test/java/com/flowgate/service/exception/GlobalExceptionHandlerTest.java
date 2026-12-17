package com.flowgate.service.exception;

import com.flowgate.core.model.RateLimitResult;
import com.flowgate.library.exception.RateLimitExceededException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    /** Rounding down would tell clients to retry while they are still limited. */
    @Test
    void retryAfterRoundsUpToWholeSeconds() {
        assertThat(retryAfterHeader(Duration.ofMillis(5_900))).isEqualTo("6");
        assertThat(retryAfterHeader(Duration.ofMillis(400))).isEqualTo("1");
        assertThat(retryAfterHeader(Duration.ofSeconds(5))).isEqualTo("5");
    }

    private static String retryAfterHeader(Duration retryAfter) {
        var rejected = RateLimitResult.rejected(10, Instant.now().plus(retryAfter), retryAfter);
        return new GlobalExceptionHandler()
                .handleRateLimitExceeded(new RateLimitExceededException(rejected))
                .getHeaders().getFirst("Retry-After");
    }
}
