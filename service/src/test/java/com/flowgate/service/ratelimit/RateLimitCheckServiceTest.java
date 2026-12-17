package com.flowgate.service.ratelimit;

import com.flowgate.core.Algorithm;
import com.flowgate.core.FailurePolicy;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.api.StatefulRedisConnection;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.List;
import java.util.ArrayList;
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
        return new RateLimitCheckService(unreachable, policy, new SimpleMeterRegistry());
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
    void recordsTheOutcomeWithoutATenantTag() {
        var registry = new SimpleMeterRegistry();
        var service = new RateLimitCheckService(unreachable, FailurePolicy.FAIL_CLOSED, registry);

        service.check(valid());

        var counter = registry.find("flowgate.requests").counter();
        assertThat(counter).isNotNull();
        assertThat(counter.getId().getTag("outcome")).isEqualTo("denied");
        assertThat(counter.getId().getTag("algorithm")).isEqualTo("TOKEN_BUCKET");
        assertThat(counter.getId().getTag("tenant_id")).isNull();
    }

    /** Mixed configs, as /check callers can send, must still share one connection attempt. */
    @Test
    void concurrentChecksDoNotQueueWhileRedisIsUnreachable() throws Exception {
        RedisClient slowToFail = new RedisClient() {
            @Override
            public StatefulRedisConnection<String, String> connect() {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new RedisConnectionException("timed out");
            }
        };
        var service = new RateLimitCheckService(slowToFail, FailurePolicy.FAIL_OPEN, new SimpleMeterRegistry());

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            long start = System.nanoTime();
            List<Future<Boolean>> checks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                var request = new RateLimitCheckRequest(
                        "acme", "user:1", Algorithm.TOKEN_BUCKET, 1 + i % 2, Duration.ofMinutes(1));
                checks.add(pool.submit(() -> service.check(request).allowed()));
            }
            for (Future<Boolean> check : checks) {
                assertThat(check.get(10, TimeUnit.SECONDS)).isTrue();
            }
            // Queued, four checks per config take 4 x 500ms = 2s.
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1_500));
        } finally {
            pool.shutdownNow();
            slowToFail.shutdown();
        }
    }
}
