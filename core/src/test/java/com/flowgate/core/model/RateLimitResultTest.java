package com.flowgate.core.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitResultTest {

    @ParameterizedTest
    @CsvSource({"0,0", "1,1", "999,1", "1000,1", "1001,2", "59999,60"})
    void retryAfterSecondsRoundsUp(long millis, long expectedSeconds) {
        var result = RateLimitResult.rejected(5, Instant.now(), Duration.ofMillis(millis));

        assertThat(result.retryAfterSeconds()).isEqualTo(expectedSeconds);
    }

    @Test
    void onlyAnOrdinaryDenialIsWorthRetrying() {
        assertThat(RateLimitResult.rejected(5, Instant.now(), Duration.ofSeconds(1)).canRetry()).isTrue();
        assertThat(RateLimitResult.exceedsCapacity(5).canRetry()).isFalse();
    }

    @Test
    void failedOpenIsAllowedButDistinctFromAllowed() {
        var failedOpen = RateLimitResult.failedOpen(5, Instant.now());

        assertThat(failedOpen.allowed()).isTrue();
        assertThat(failedOpen.outcome().metricTag()).isEqualTo("fail_open");
        assertThat(RateLimitResult.allowed(5, 4, Instant.now()).outcome().metricTag()).isEqualTo("allowed");
    }
}
