package com.flowgate.library.autoconfigure;

import io.lettuce.core.RedisClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The startup warm-up against a real Redis: it connects, and it leaves no
 * connection open behind it.
 */
@Testcontainers
class RedisWarmupTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FlowgateAutoConfiguration.class))
            .withPropertyValues(
                    "spring.data.redis.host=" + REDIS.getHost(),
                    "spring.data.redis.port=" + REDIS.getFirstMappedPort());

    @Test
    void connectsToReachableRedisAtStartup() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(RedisWarmup.class).warmUp()).isTrue();
        });
    }

    @Test
    void closesItsConnectionAfterwards() throws Exception {
        runner.run(ctx -> {
            RedisClient client = ctx.getBean(RedisClient.class);
            new RedisWarmup(client).warmUp();
            // Only the CLIENT LIST caller's own connection should be left.
            try (var c = client.connect()) {
                long clients = c.sync().clientList().lines().filter(l -> !l.isBlank()).count();
                assertThat(clients).isEqualTo(1);
            }
        });
    }
}
