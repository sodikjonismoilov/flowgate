package com.flowgate.service.ratelimit;

import com.flowgate.core.Algorithm;
import com.flowgate.core.FailurePolicy;
import com.flowgate.core.redis.SharedRedisConnection;
import io.lettuce.core.RedisClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link RateLimitCheckService} that need no Redis: input validation,
 * which runs before any limiter is touched, and the failure policies, exercised against
 * a Redis address that refuses connections.
 *
 * <p>Behaviour against a real Redis (counting, tenant isolation) is covered end to end
 * in {@code FlowgateServiceIntegrationTest}.
 */
class RateLimitCheckServiceTest {

    /** Nothing listens on port 1, so every connection attempt fails immediately. */
    private static RedisClient unreachable;

    @BeforeAll
    static void setUp() {
        unreachable = RedisClient.create("redis://localhost:1");
    }

    @AfterAll
    static void tearDown() {
        unreachable.shutdown();
    }

    private static RateLimitCheckService service(FailurePolicy policy) {
        return new RateLimitCheckService(new SharedRedisConnection(unreachable), policy, new SimpleMeterRegistry());
    }

    private static RateLimitCheckRequest valid() {
        return new RateLimitCheckRequest("acme", "user:1", Algorithm.TOKEN_BUCKET, 5, Duration.ofMinutes(1));
    }

    @Test
    void rejectsBlankTenant() {
        var request = new RateLimitCheckRequest(" ", "user:1", Algorithm.TOKEN_BUCKET, 5, Duration.ofMinutes(1));
        assertThatThrownBy(() -> service(FailurePolicy.FAIL_OPEN).check(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tenant_id");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " "})
    void rejectsMissingKey(String key) {
        var request = new RateLimitCheckRequest("acme", key, Algorithm.TOKEN_BUCKET, 5, Duration.ofMinutes(1));
        assertThatThrownBy(() -> service(FailurePolicy.FAIL_OPEN).check(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("key must be set");
    }

    @Test
    void rejectsMissingAlgorithm() {
        var request = new RateLimitCheckRequest("acme", "user:1", null, 5, Duration.ofMinutes(1));
        assertThatThrownBy(() -> service(FailurePolicy.FAIL_OPEN).check(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("algorithm");
    }

    @Test
    void rejectsNonPositiveLimit() {
        var request = new RateLimitCheckRequest("acme", "user:1", Algorithm.TOKEN_BUCKET, 0, Duration.ofMinutes(1));
        assertThatThrownBy(() -> service(FailurePolicy.FAIL_OPEN).check(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit");
    }

    @Test
    void rejectsNonPositiveWindow() {
        var zero = new RateLimitCheckRequest("acme", "user:1", Algorithm.TOKEN_BUCKET, 5, Duration.ZERO);
        var negative = new RateLimitCheckRequest("acme", "user:1", Algorithm.TOKEN_BUCKET, 5, Duration.ofSeconds(-1));
        assertThatThrownBy(() -> service(FailurePolicy.FAIL_OPEN).check(zero))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service(FailurePolicy.FAIL_OPEN).check(negative))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failOpenAllowsWhenRedisIsDown() {
        assertThat(service(FailurePolicy.FAIL_OPEN).check(valid()).allowed()).isTrue();
    }

    @Test
    void failClosedDeniesWhenRedisIsDown() {
        assertThat(service(FailurePolicy.FAIL_CLOSED).check(valid()).allowed()).isFalse();
    }

    @Test
    void countsFailOpenSeparatelyFromAllowed() {
        var registry = new SimpleMeterRegistry();
        var service = new RateLimitCheckService(
                new SharedRedisConnection(unreachable), FailurePolicy.FAIL_OPEN, registry);

        assertThat(service.check(valid()).allowed()).isTrue();

        assertThat(registry.find("flowgate.requests").tag("outcome", "fail_open").counter().count()).isEqualTo(1.0);
        assertThat(registry.find("flowgate.requests").tag("outcome", "allowed").counter()).isNull();
    }

    @Test
    void recordsTheOutcomeWithoutATenantTag() {
        var registry = new SimpleMeterRegistry();
        var service = new RateLimitCheckService(new SharedRedisConnection(unreachable), FailurePolicy.FAIL_CLOSED, registry);

        service.check(valid());

        var counter = registry.find("flowgate.requests").counter();
        assertThat(counter).isNotNull();
        assertThat(counter.getId().getTag("outcome")).isEqualTo("denied");
        assertThat(counter.getId().getTag("algorithm")).isEqualTo("TOKEN_BUCKET");
        assertThat(counter.getId().getTag("tenant_id")).isNull();
    }
}
