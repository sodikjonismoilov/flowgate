package com.flowgate.core.redis;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.api.StatefulRedisConnection;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * One Redis connection, opened on first use and shared by every rate limiter.
 *
 * <h3>Why one is enough</h3>
 * A Lettuce connection is thread-safe and pipelines commands from many threads. The limiters
 * send only {@code EVAL}: no transactions, no blocking commands, so nothing needs a connection
 * to itself. One connection per rule let a caller of {@code /check} open a new one with every
 * new limit or window they sent.
 *
 * <h3>Connecting</h3>
 * {@link #get()} throws a {@code RedisException} if Redis is unreachable, and the next call
 * tries again. Callers that arrive while an attempt is running wait for that attempt instead
 * of starting their own, so different rules do not queue up one connect timeout after another.
 * Once open, Lettuce reconnects the connection by itself.
 */
public class SharedRedisConnection implements AutoCloseable {

    private final RedisClient redisClient;

    // All three fields are guarded by "this". The lock is never held while connecting.
    private StatefulRedisConnection<String, String> connection;
    private CompletableFuture<StatefulRedisConnection<String, String>> connecting;
    private boolean closed;

    public SharedRedisConnection(RedisClient redisClient) {
        this.redisClient = redisClient;
    }

    /** Returns the shared connection, opening it if this is the first successful call. */
    public StatefulRedisConnection<String, String> get() {
        CompletableFuture<StatefulRedisConnection<String, String>> attempt;
        boolean connectHere = false;
        synchronized (this) {
            if (closed) {
                throw new RedisException("Shared Redis connection is closed");
            }
            if (connection != null) {
                return connection;
            }
            if (connecting == null) {
                connecting = new CompletableFuture<>();
                connectHere = true;
            }
            attempt = connecting;
        }
        return connectHere ? connect(attempt) : await(attempt);
    }

    private StatefulRedisConnection<String, String> connect(
            CompletableFuture<StatefulRedisConnection<String, String>> attempt) {
        try {
            StatefulRedisConnection<String, String> opened = redisClient.connect();
            synchronized (this) {
                connecting = null;
                if (closed) {
                    opened.closeAsync();
                    throw new RedisException("Shared Redis connection is closed");
                }
                connection = opened;
            }
            attempt.complete(opened);
            return opened;
        } catch (RuntimeException | Error e) {
            synchronized (this) {
                connecting = null;
            }
            attempt.completeExceptionally(e);
            throw e;
        }
    }

    private static StatefulRedisConnection<String, String> await(
            CompletableFuture<StatefulRedisConnection<String, String>> attempt) {
        try {
            return attempt.join();
        } catch (CompletionException e) {
            // Unwrap, so FailSafeRateLimiter sees the RedisException it handles.
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }

    @Override
    public void close() {
        StatefulRedisConnection<String, String> toClose;
        synchronized (this) {
            closed = true;
            toClose = connection;
            connection = null;
        }
        if (toClose != null) {
            toClose.close();
        }
    }
}
