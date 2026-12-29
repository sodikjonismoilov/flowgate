package com.flowgate.library.autoconfigure;

import com.flowgate.core.redis.SharedRedisConnection;
import com.flowgate.library.aspect.RateLimitAspect;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks which beans {@link FlowgateAutoConfiguration} registers, and that it backs off
 * when the consuming application provides its own.
 *
 * <p>No Redis needed: {@code RedisClient.create} does not open a connection, the
 * limiters (which do) are only built on the first {@code @RateLimit} call, and the
 * startup warm-up is switched off here except in the tests about it.
 */
class FlowgateAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FlowgateAutoConfiguration.class))
            .withPropertyValues("flowgate.redis.warmup=false");

    @Test
    void registersRedisClientAspectAndFallbackMeterRegistry() {
        runner.run(ctx -> {
            assertThat(ctx).hasSingleBean(RedisClient.class);
            assertThat(ctx).hasSingleBean(SharedRedisConnection.class);
            assertThat(ctx).hasSingleBean(RateLimitAspect.class);
            assertThat(ctx).hasSingleBean(MeterRegistry.class);
            assertThat(ctx.getBean(MeterRegistry.class)).isInstanceOf(SimpleMeterRegistry.class);
        });
    }

    @Test
    void usesTheApplicationsOwnRedisClient() {
        runner.withUserConfiguration(CustomRedisClient.class).run(ctx -> {
            assertThat(ctx).hasSingleBean(RedisClient.class);
            assertThat(ctx.getBean(RedisClient.class)).isSameAs(CustomRedisClient.CLIENT);
        });
    }

    @Test
    void usesTheApplicationsOwnMeterRegistry() {
        runner.withUserConfiguration(CustomMeterRegistry.class).run(ctx -> {
            assertThat(ctx).hasSingleBean(MeterRegistry.class);
            assertThat(ctx.getBean(MeterRegistry.class)).isSameAs(CustomMeterRegistry.REGISTRY);
        });
    }

    @Test
    void redisClientFailsFastInsteadOfQueueingWhileDisconnected() {
        runner.run(ctx -> {
            RedisClient client = ctx.getBean(RedisClient.class);
            assertThat(client.getOptions().getDisconnectedBehavior())
                    .isEqualTo(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
            assertThat(client.getOptions().getSocketOptions().getConnectTimeout())
                    .isEqualTo(Duration.ofSeconds(1));
        });
    }

    @Test
    void redisTimeoutsAreConfigurable() {
        runner.withPropertyValues("flowgate.redis.connect-timeout=250ms").run(ctx ->
                assertThat(ctx.getBean(RedisClient.class).getOptions().getSocketOptions().getConnectTimeout())
                        .isEqualTo(Duration.ofMillis(250)));
    }

    @Test
    void warmsUpRedisAtStartupByDefault() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FlowgateAutoConfiguration.class))
                .withPropertyValues("spring.data.redis.port=1")
                .run(ctx -> assertThat(ctx).hasSingleBean(RedisWarmup.class));
    }

    @Test
    void warmUpCanBeSwitchedOff() {
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(RedisWarmup.class));
    }

    @Test
    void unreachableRedisAtStartupDoesNotStopTheApplication() {
        // Port 1 refuses connections: the warm-up must log and carry on, not fail startup.
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FlowgateAutoConfiguration.class))
                .withPropertyValues("spring.data.redis.port=1")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(RedisWarmup.class).warmUp()).isFalse();
                });
    }

    @Test
    void rejectsAnUnknownFailurePolicy() {
        runner.withPropertyValues("flowgate.failure-policy=FAIL_SIDEWAYS")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void acceptsBothFailurePolicies() {
        runner.withPropertyValues("flowgate.failure-policy=FAIL_CLOSED")
                .run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(RateLimitAspect.class));
        runner.withPropertyValues("flowgate.failure-policy=FAIL_OPEN")
                .run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(RateLimitAspect.class));
    }

    @Test
    void redisUrlWinsOverHostAndPort() throws Exception {
        runner.withPropertyValues("spring.data.redis.url=rediss://default:secret@example.upstash.io:6379")
                .run(ctx -> {
                    var field = RedisClient.class.getDeclaredField("redisURI");
                    field.setAccessible(true);
                    var uri = (io.lettuce.core.RedisURI) field.get(ctx.getBean(RedisClient.class));
                    assertThat(uri.getHost()).isEqualTo("example.upstash.io");
                    assertThat(uri.isSsl()).isTrue();
                    assertThat(uri.getTimeout()).isEqualTo(Duration.ofMillis(500));
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomRedisClient {
        static final RedisClient CLIENT = RedisClient.create("redis://example.invalid:6379");

        @Bean
        RedisClient myRedisClient() {
            return CLIENT;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomMeterRegistry {
        static final MeterRegistry REGISTRY = new SimpleMeterRegistry();

        @Bean
        MeterRegistry myMeterRegistry() {
            return REGISTRY;
        }
    }
}
