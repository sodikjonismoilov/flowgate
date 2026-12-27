package com.flowgate.library.autoconfigure;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.api.StatefulRedisConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;

/**
 * Opens one Redis connection while the application starts, before it accepts traffic.
 *
 * <h3>Why</h3>
 * The rate limiters' shared connection is opened lazily, by the first request that needs it.
 * On a cold start the first connection is the slow one: Lettuce creates its event loops,
 * the JVM loads and initialises Netty and TLS, and DNS is resolved. Against a TLS endpoint
 * such as Upstash that can exceed the 1s connect timeout, so the first request after a
 * cold start failed open even though Redis was healthy. Doing that work here, once,
 * makes the shared connection fast to open.
 *
 * <h3>When it runs</h3>
 * {@link SmartInitializingSingleton#afterSingletonsInstantiated()} runs after all beans
 * are created and before the embedded web server starts listening, so the platform
 * (Cloud Run, Kubernetes) does not route a request to the instance until this is done.
 *
 * <h3>Never blocks startup</h3>
 * If Redis is unreachable this logs one WARN and returns. The limiters then apply the
 * failure policy as usual, and Lettuce reconnects once Redis is back.
 * Disable with {@code flowgate.redis.warmup=false}.
 */
public class RedisWarmup implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(RedisWarmup.class);

    static final int ATTEMPTS = 3;

    private final RedisClient redisClient;

    public RedisWarmup(RedisClient redisClient) {
        this.redisClient = redisClient;
    }

    @Override
    public void afterSingletonsInstantiated() {
        warmUp();
    }

    /** Returns true if a connection was opened and answered PING. */
    boolean warmUp() {
        RedisException last = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try (StatefulRedisConnection<String, String> connection = redisClient.connect()) {
                connection.sync().ping();
                log.info("Redis connection ready (attempt {} of {})", attempt, ATTEMPTS);
                return true;
            } catch (RedisException e) {
                last = e;
            }
        }
        log.warn("Redis not reachable at startup after {} attempts; rate limits apply the "
                + "failure policy until it is: {}", ATTEMPTS, last.getMessage());
        return false;
    }
}
