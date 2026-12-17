package com.flowgate.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Builds a value on first use and shares it, with one attempt in flight at a time.
 *
 * <p>Callers that arrive during an attempt wait for <em>that</em> attempt and share its
 * outcome, success or failure. With a plain lock they would queue instead, each making
 * its own attempt: with Redis unreachable and a 1s connect timeout, the eighth of eight
 * concurrent requests would wait 8s.
 *
 * <p>A success is kept for good. A failure is not: the next call tries again.
 */
public final class SingleFlight<T> implements Supplier<T> {

    private final Supplier<? extends T> factory;
    private final AtomicReference<CompletableFuture<T>> attempt = new AtomicReference<>();

    public SingleFlight(Supplier<? extends T> factory) {
        this.factory = factory;
    }

    @Override
    public T get() {
        CompletableFuture<T> mine = new CompletableFuture<>();
        CompletableFuture<T> existing = attempt.compareAndExchange(null, mine);
        if (existing != null) {
            return await(existing);
        }
        try {
            T value = factory.get();
            mine.complete(value);
            return value;
        } catch (Throwable t) {
            attempt.set(null);   // before waking the waiters, so a retry starts afresh
            mine.completeExceptionally(t);
            throw t;
        }
    }

    /** Rethrows the original exception, so callers can still catch RedisException. */
    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            if (e.getCause() instanceof Error cause) {
                throw cause;
            }
            throw e;
        }
    }
}
