package com.flowgate.service.exception;

import com.flowgate.core.model.RateLimitResult;
import com.flowgate.library.exception.RateLimitExceededException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    @ParameterizedTest
    @CsvSource({"200,1", "1000,1", "5400,6"})
    void retryAfterIsRoundedUpToWholeSeconds(long millis, long expectedSeconds) {
        var ex = new RateLimitExceededException(
                RateLimitResult.rejected(10, Instant.now(), Duration.ofMillis(millis)));

        var response = new GlobalExceptionHandler().handleRateLimitExceeded(ex);

        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo(String.valueOf(expectedSeconds));
        assertThat(response.getBody().retryAfter()).isEqualTo(expectedSeconds);
        assertThat(ex).hasMessageContaining("Retry after " + expectedSeconds + "s");
    }
}
