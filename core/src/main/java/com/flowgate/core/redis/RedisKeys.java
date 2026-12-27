package com.flowgate.core.redis;

import com.flowgate.core.Algorithm;
import com.flowgate.core.RateLimiterConfig;

import java.util.Locale;

/**
 * Builds the Redis key that holds one caller's state under one rule.
 *
 * <p>The rule is part of the key: {@code flowgate:<algorithm>:<limit>:<windowMs>:<key>}, with
 * the burst capacity after the window for token buckets, e.g.
 * {@code flowgate:token_bucket:10:60000:20:user:42}. Without it, a "5 per second" and a
 * "1000 per hour" rule on the same key read and overwrote each other's counters.
 */
public final class RedisKeys {

    private RedisKeys() {
    }

    public static String forRule(RateLimiterConfig config, String key) {
        String rule = config.limit() + ":" + config.window().toMillis();
        if (config.algorithm() == Algorithm.TOKEN_BUCKET) {
            rule += ":" + config.burstCapacity();
        }
        return "flowgate:" + config.algorithm().name().toLowerCase(Locale.ROOT) + ":" + rule + ":" + key;
    }
}
