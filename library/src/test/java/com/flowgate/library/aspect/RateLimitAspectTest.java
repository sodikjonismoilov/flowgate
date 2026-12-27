package com.flowgate.library.aspect;

import com.flowgate.core.Algorithm;
import com.flowgate.library.annotation.RateLimit;
import com.flowgate.library.autoconfigure.FlowgateAutoConfiguration;
import com.flowgate.library.exception.RateLimitExceededException;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end tests for {@code @RateLimit}: a real Spring context built from
 * {@link FlowgateAutoConfiguration}, a real AOP proxy, and a real Redis in Docker.
 *
 * <p>This is the path a consuming application takes, so it checks that the pieces
 * are wired together: auto-configuration registers the aspect, the aspect resolves
 * the SpEL key, the Lua script enforces the limit, and a rejection surfaces as
 * {@link RateLimitExceededException}.
 *
 * <p>Every test uses a fresh random key so tests sharing one Redis cannot interfere.
 */
@Testcontainers
class RateLimitAspectTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FlowgateAutoConfiguration.class))
                .withUserConfiguration(TestEndpoints.Config.class)
                .withPropertyValues(
                        "spring.data.redis.host=" + redis.getHost(),
                        "spring.data.redis.port=" + redis.getFirstMappedPort());
    }

    @Test
    void allowsUpToTheLimitThenThrows() {
        runner().run(ctx -> {
            TestEndpoints endpoints = ctx.getBean(TestEndpoints.class);
            String user = UUID.randomUUID().toString();

            for (int i = 0; i < 3; i++) {
                assertThat(endpoints.exact(user)).isEqualTo("ok");
            }
            assertThatThrownBy(() -> endpoints.exact(user))
                    .isInstanceOf(RateLimitExceededException.class)
                    .satisfies(e -> {
                        var result = ((RateLimitExceededException) e).getResult();
                        assertThat(result.allowed()).isFalse();
                        assertThat(result.limit()).isEqualTo(3);
                        assertThat(result.remaining()).isZero();
                        assertThat(result.retryAfter()).isPositive();
                    });
            assertThat(endpoints.callCount()).isEqualTo(3);   // the rejected call never ran the method body
        });
    }

    @Test
    void spelKeyGivesEachCallerAnIndependentQuota() {
        runner().run(ctx -> {
            TestEndpoints endpoints = ctx.getBean(TestEndpoints.class);
            String noisy = UUID.randomUUID().toString();
            String quiet = UUID.randomUUID().toString();

            for (int i = 0; i < 3; i++) {
                endpoints.exact(noisy);
            }
            assertThatThrownBy(() -> endpoints.exact(noisy)).isInstanceOf(RateLimitExceededException.class);

            assertThat(endpoints.exact(quiet)).isEqualTo("ok");
        });
    }

    @Test
    void spelCanReadNestedProperties() {
        runner().run(ctx -> {
            TestEndpoints endpoints = ctx.getBean(TestEndpoints.class);
            var a = new TestEndpoints.Caller(UUID.randomUUID().toString());
            var b = new TestEndpoints.Caller(UUID.randomUUID().toString());

            endpoints.byCaller(a);
            assertThatThrownBy(() -> endpoints.byCaller(a)).isInstanceOf(RateLimitExceededException.class);
            assertThat(endpoints.byCaller(b)).isEqualTo("ok");
        });
    }

    @Test
    void tokenBucketAllowsBurstOfTwiceTheLimit() {
        runner().run(ctx -> {
            TestEndpoints endpoints = ctx.getBean(TestEndpoints.class);
            String user = UUID.randomUUID().toString();

            // limit = 2 per minute, burst capacity defaults to 2 x limit = 4
            for (int i = 0; i < 4; i++) {
                assertThat(endpoints.bursty(user)).isEqualTo("ok");
            }
            assertThatThrownBy(() -> endpoints.bursty(user)).isInstanceOf(RateLimitExceededException.class);
        });
    }

    @Test
    void recordsAllowedAndDeniedMetrics() {
        runner().run(ctx -> {
            TestEndpoints endpoints = ctx.getBean(TestEndpoints.class);
            MeterRegistry registry = ctx.getBean(MeterRegistry.class);
            String user = UUID.randomUUID().toString();

            for (int i = 0; i < 3; i++) {
                endpoints.exact(user);
            }
            assertThatThrownBy(() -> endpoints.exact(user)).isInstanceOf(RateLimitExceededException.class);

            assertThat(registry.counter("flowgate.requests",
                    "algorithm", "SLIDING_WINDOW_LOG", "outcome", "allowed").count()).isEqualTo(3.0);
            assertThat(registry.counter("flowgate.requests",
                    "algorithm", "SLIDING_WINDOW_LOG", "outcome", "denied").count()).isEqualTo(1.0);
            assertThat(registry.timer("flowgate.check.duration",
                    "algorithm", "SLIDING_WINDOW_LOG").count()).isEqualTo(4);
        });
    }

    @Test
    void failOpenLetsCallsThroughWhenRedisIsUnreachable() {
        unreachableRedis("FAIL_OPEN").run(ctx -> {
            TestEndpoints endpoints = ctx.getBean(TestEndpoints.class);
            for (int i = 0; i < 10; i++) {
                assertThat(endpoints.exact("anyone")).isEqualTo("ok");
            }

            // Counted apart from ordinary allowed traffic, so an outage shows in the metrics.
            MeterRegistry registry = ctx.getBean(MeterRegistry.class);
            assertThat(registry.counter("flowgate.requests",
                    "algorithm", "SLIDING_WINDOW_LOG", "outcome", "fail_open").count()).isEqualTo(10.0);
            assertThat(registry.find("flowgate.requests").tag("outcome", "allowed").counter()).isNull();
        });
    }

    @Test
    void failClosedRejectsCallsWhenRedisIsUnreachable() {
        unreachableRedis("FAIL_CLOSED").run(ctx -> {
            TestEndpoints endpoints = ctx.getBean(TestEndpoints.class);
            assertThatThrownBy(() -> endpoints.exact("anyone")).isInstanceOf(RateLimitExceededException.class);
            assertThat(endpoints.callCount()).isZero();
        });
    }

    /** Port 1 on localhost refuses connections immediately, so no timeout to wait for. */
    private ApplicationContextRunner unreachableRedis(String policy) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FlowgateAutoConfiguration.class))
                .withUserConfiguration(TestEndpoints.Config.class)
                .withPropertyValues(
                        "spring.data.redis.host=localhost",
                        "spring.data.redis.port=1",
                        "flowgate.failure-policy=" + policy);
    }

    /** A plain Spring bean with annotated methods, as a consuming app would write. */
    static class TestEndpoints {

        // Read through a method, not the field: the bean is a CGLIB proxy, and a field
        // read on the proxy sees the proxy's own (uninitialised) copy, not the target's.
        private final AtomicInteger calls = new AtomicInteger();

        public int callCount() {
            return calls.get();
        }

        record Caller(String id) {
        }

        @RateLimit(algorithm = Algorithm.SLIDING_WINDOW_LOG, key = "#userId", limit = 3, window = "PT1M")
        public String exact(String userId) {
            calls.incrementAndGet();
            return "ok";
        }

        @RateLimit(algorithm = Algorithm.SLIDING_WINDOW_COUNTER, key = "#caller.id", limit = 1, window = "PT1M")
        public String byCaller(Caller caller) {
            return "ok";
        }

        @RateLimit(algorithm = Algorithm.TOKEN_BUCKET, key = "#userId", limit = 2, window = "PT1M")
        public String bursty(String userId) {
            return "ok";
        }

        @Configuration(proxyBeanMethods = false)
        static class Config {
            @Bean
            TestEndpoints testEndpoints() {
                return new TestEndpoints();
            }
        }
    }
}
