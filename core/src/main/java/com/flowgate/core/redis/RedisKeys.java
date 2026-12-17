package com.flowgate.core.redis;

import com.flowgate.core.RateLimiterConfig;

/** Builds the Redis keys the limiters store their state under. */
public final class RedisKeys {

    private RedisKeys() {
    }

    /**
     * {@code flowgate:<algorithm>:<limit>:<burst>:<windowMs>:<key>}.
     *
     * <p>The config is part of the key so that two limiters with different limits never
     * share state. Without it, a limit-5 endpoint and a limit-100 endpoint both keyed on
     * the same user would read and write one bucket.
     */
    public static String stateKey(String algorithm, RateLimiterConfig config, String key) {
        return "flowgate:" + algorithm + ":" + config.limit() + ":" + config.burstCapacity()
                + ":" + config.window().toMillis() + ":" + key;
    }
}
