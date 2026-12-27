package com.flowgate.core.redis;

import com.flowgate.core.RateLimiterConfig;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link SharedRedisConnection} against a real Redis: one connection, whoever asks and however often. */
@Testcontainers
class SharedRedisConnectionTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    private RedisClient client;

    @BeforeEach
    void createClient() {
        client = RedisClient.create("redis://" + redis.getHost() + ":" + redis.getFirstMappedPort());
    }

    @AfterEach
    void shutDownClient() {
        client.shutdown();
    }

    @Test
    void manyRulesUseOneConnection() {
        try (var shared = new SharedRedisConnection(client)) {
            for (int limit = 1; limit <= 50; limit++) {
                var config = RateLimiterConfig.tokenBucket(limit, Duration.ofMinutes(1));
                assertThat(new RedisTokenBucketRateLimiter(config, shared.get()).tryAcquire("k").allowed()).isTrue();
            }
            assertThat(openConnections(shared.get())).isEqualTo(1);
        }
    }

    @Test
    void concurrentFirstCallersShareOneConnection() throws Exception {
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try (var shared = new SharedRedisConnection(client)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<StatefulRedisConnection<String, String>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return shared.get();
                }));
            }
            start.countDown();
            Set<StatefulRedisConnection<String, String>> seen = new HashSet<>();
            for (var future : futures) {
                seen.add(future.get(10, TimeUnit.SECONDS));
            }
            assertThat(seen).hasSize(1);
            assertThat(openConnections(shared.get())).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aFailedConnectIsThrownAndTheNextCallTriesAgain() {
        // The client looks up its address on every connect, so moving it from a port that
        // refuses connections to the real one is "Redis came back".
        var uri = RedisURI.create("localhost", 1);
        RedisClient flaky = RedisClient.create(uri);
        try (var shared = new SharedRedisConnection(flaky)) {
            assertThatThrownBy(shared::get).isInstanceOf(RedisException.class);

            uri.setHost(redis.getHost());
            uri.setPort(redis.getFirstMappedPort());

            assertThat(shared.get().sync().ping()).isEqualTo("PONG");
        } finally {
            flaky.shutdown();
        }
    }

    @Test
    void closeClosesTheConnectionAndRefusesNewOnes() {
        var shared = new SharedRedisConnection(client);
        var connection = shared.get();

        shared.close();

        assertThat(connection.isOpen()).isFalse();
        assertThatThrownBy(shared::get).isInstanceOf(RedisException.class);
    }

    private static long openConnections(StatefulRedisConnection<String, String> connection) {
        return connection.sync().clientList().lines().filter(line -> !line.isBlank()).count();
    }
}
