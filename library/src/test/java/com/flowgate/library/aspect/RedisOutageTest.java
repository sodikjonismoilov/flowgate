package com.flowgate.library.aspect;

import com.flowgate.core.Algorithm;
import com.flowgate.library.annotation.RateLimit;
import com.flowgate.library.autoconfigure.FlowgateAutoConfiguration;
import com.flowgate.library.exception.RateLimitExceededException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What happens when Redis goes away while the application is running, after the
 * limiter has already connected. (Unreachable-at-startup is covered in
 * {@link RateLimitAspectTest}.)
 *
 * <p>The point is latency, not just the outcome. Fail-open that takes Lettuce's default
 * 60s command timeout to kick in still takes the service down. These tests pin the
 * timeouts configured in {@link FlowgateAutoConfiguration}.
 *
 * <p>Each test gets its own Redis container, because each test breaks it.
 */
class RedisOutageTest {

    private static final Duration FAST_ENOUGH = Duration.ofSeconds(2);

    private GenericContainer<?> redis;

    @BeforeEach
    void startRedis() {
        redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);
        redis.start();
    }

    @AfterEach
    void stopRedis() {
        redis.stop();
    }

    private ApplicationContextRunner runner(String policy) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FlowgateAutoConfiguration.class))
                .withUserConfiguration(Endpoint.Config.class)
                .withPropertyValues(
                        "spring.data.redis.host=" + redis.getHost(),
                        "spring.data.redis.port=" + redis.getFirstMappedPort(),
                        "flowgate.failure-policy=" + policy);
    }

    @Test
    void failsOpenQuicklyWhenRedisStopsResponding() {
        runner("FAIL_OPEN").run(ctx -> {
            Endpoint endpoint = ctx.getBean(Endpoint.class);
            assertThat(endpoint.call()).isEqualTo("ok");          // connected, limiter cached

            // Paused, not stopped: the TCP connection stays open but nothing answers,
            // which is what a hung or partitioned Redis looks like. Only a command
            // timeout can detect this.
            pause();

            long start = System.nanoTime();
            assertThat(endpoint.call()).isEqualTo("ok");
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(FAST_ENOUGH);
        });
    }

    @Test
    void failsClosedQuicklyWhenRedisStopsResponding() {
        runner("FAIL_CLOSED").run(ctx -> {
            Endpoint endpoint = ctx.getBean(Endpoint.class);
            endpoint.call();
            pause();

            long start = System.nanoTime();
            assertThatThrownBy(endpoint::call).isInstanceOf(RateLimitExceededException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(FAST_ENOUGH);
        });
    }

    @Test
    void recoversWhenRedisComesBack() {
        runner("FAIL_CLOSED").run(ctx -> {
            Endpoint endpoint = ctx.getBean(Endpoint.class);
            endpoint.call();

            pause();
            assertThatThrownBy(endpoint::call).isInstanceOf(RateLimitExceededException.class);

            unpause();
            // The same cached limiter and connection serve again: no restart needed.
            String result = null;
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (result == null && System.nanoTime() < deadline) {
                try {
                    result = endpoint.call();
                } catch (RateLimitExceededException stillDown) {
                    Thread.sleep(200);
                }
            }
            assertThat(result).isEqualTo("ok");
        });
    }

    private void pause() {
        redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
    }

    private void unpause() {
        redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
    }

    static class Endpoint {

        @RateLimit(algorithm = Algorithm.TOKEN_BUCKET, key = "'outage-test'", limit = 1000, window = "PT1M")
        public String call() {
            return "ok";
        }

        @Configuration(proxyBeanMethods = false)
        static class Config {
            @Bean
            Endpoint endpoint() {
                return new Endpoint();
            }
        }
    }
}
