# Flowgate — Architecture Guide

> A junior-developer-friendly walkthrough of the codebase.

---

## 1. What is this project, in one sentence?

Flowgate is a **rate limiter** — software that answers one question very fast, over and over:

> *"This user just made a request. Should I allow it, or have they made too many requests too quickly?"*

Think of a bouncer at a club who only lets in 100 people per minute. Everyone else waits. Rate limiters protect APIs from abuse, runaway scripts, and traffic spikes that would otherwise crash your servers.

The clever twist: it ships the **same core logic** in **two different shapes**:

- **Mode 1 — a library (embedded JAR):** drop it into your own Java/Spring app and put `@RateLimit` on a method. Done.
- **Mode 2 — a standalone service:** a separate server that *any* language (Python, Go, Node) can ask "is this allowed?" over the network.

Both modes share one brain: the `core` module.

---

## 2. Big-picture architecture

```
                          ┌──────────────────────────────────────────┐
   MODE 1 (in-process)    │   Your Spring Boot app                   │
                          │                                          │
   @RateLimit ───────────►│   flowgate-library                       │
   on a method            │   (AOP aspect intercepts the call)       │
                          └───────────────┬──────────────────────────┘
                                          │ calls
                                          ▼
                          ┌──────────────────────────────────────────┐
                          │   flowgate-core   ◄── THE BRAIN          │
                          │                                          │
                          │   RateLimiter interface                  │
                          │     ├─ inmemory/  4 algorithms, CAS loops │
                          │     ├─ redis/     4 algorithms, Lua       │
                          │     └─ FailSafeRateLimiter (fail open or  │
                          │        closed when Redis is unreachable) │
                          └───────▲───────────────────────┬──────────┘
                                  │ calls                 │ EVAL (atomic Lua)
                                  │                       ▼
                          ┌───────┴──────────────────┐  ┌───────────┐
   MODE 2 (over network)  │   flowgate-service       │  │   Redis   │
                          │   REST  POST /check      │  │  shared   │
   Python/Go/Node ───────►│   gRPC  CheckRateLimit   │  │  state    │
                          │   demo  POST /v1/completions └───────────┘
                          └───────┬──────────────────┘
                                  │ /actuator/prometheus
                                  ▼
                          Prometheus ──► Grafana
```

The key insight: **`flowgate-core` has no dependency on Spring or the web.** Its only outside dependency is the Lettuce Redis client, used by the `redis/` implementations. The library and the service are just two different "front doors" into the same algorithms. The hard logic is isolated and testable on its own.

---

## 3. The modules (Maven multi-module project)

The root [`pom.xml`](pom.xml) is a *parent* that ties four child modules together:

| Module | What it is | Depends on Spring? |
|---|---|---|
| [`core/`](core/) | The algorithms. Pure Java, no frameworks. | No |
| [`library/`](library/) | The `@RateLimit` annotation + AOP wiring. | Yes (AOP) |
| [`service/`](service/) | A standalone web server wrapping core. | Yes (Web) |
| [`benchmark/`](benchmark/) | JMH speed tests. Off by default. | No |

**What is a multi-module build?** One project split into folders that build into separate JARs but version together. The parent pom declares the Java version (21), pulls in Spring's "Bill of Materials" so every child gets matching library versions for free, and lists which modules to build.

---

## 4. Core contracts — read these first

These three files are the **vocabulary** of the whole project. Everything else uses them.

### [`RateLimiter.java`](core/src/main/java/com/flowgate/core/RateLimiter.java) — the interface

Every algorithm promises to implement this:

```java
RateLimitResult tryAcquire(String key);             // "can user X make 1 request?"
RateLimitResult tryAcquire(String key, int tokens); // "...make a request worth N tokens?"
RateLimiterConfig config();
```

The `key` is *who* you're limiting — `"user:42"`, `"ip:203.0.113.1"`, etc. Different keys are counted independently. The big rule: **every implementation must be thread-safe**, because many web requests hit it at the same time.

### [`RateLimitResult.java`](core/src/main/java/com/flowgate/core/model/RateLimitResult.java) — the answer

A `record` (immutable data holder) that carries back everything the caller needs:

| Field | Purpose |
|---|---|
| `outcome` | Why: `ALLOWED`, `DENIED`, `FAILED_OPEN` (Redis unreachable, let through) or `EXCEEDS_CAPACITY` (asked for more than the rule can ever hold, so retrying is pointless) |
| `allowed()` | Yes or no, derived from `outcome` |
| `remaining` | Requests left in the current window |
| `resetAt` | When the quota refreshes |
| `retryAfter` | How long to wait (used for the HTTP `Retry-After` header on a 429) |

### [`RateLimiterConfig.java`](core/src/main/java/com/flowgate/core/RateLimiterConfig.java) — the settings

Holds the algorithm, `limit`, `window` (time period), and `burstCapacity`. Use the **factory methods** — they bake in sensible defaults:

```java
RateLimiterConfig.tokenBucket(100, Duration.ofMinutes(1))   // 100 req/min, burst 200
RateLimiterConfig.leakyBucket(50, Duration.ofSeconds(10))
RateLimiterConfig.slidingWindow(SLIDING_WINDOW_LOG, 200, Duration.ofMinutes(1))
```

The compact constructor validates inputs (limit > 0, window positive, etc.) so you can never build a nonsensical config.

### [`NanoClock.java`](core/src/main/java/com/flowgate/core/NanoClock.java) — testable time

A tiny abstraction over `System.nanoTime()`. Production passes `System::nanoTime`; tests pass a fake clock they control — so you can test "what happens after 60 seconds" without actually waiting 60 seconds. A common, clean testing pattern worth memorising.

---

## 5. The algorithms

All four are implemented twice: in memory and on Redis. The in-memory versions share the **same concurrency pattern**.

### The shared trick: lock-free CAS loop

Look at [`TokenBucketRateLimiter.java`](core/src/main/java/com/flowgate/core/inmemory/TokenBucketRateLimiter.java):

```java
ConcurrentHashMap<String, AtomicReference<BucketState>> buckets;
```

One map entry per key (per user). The state is wrapped in an `AtomicReference` and updated with a **CAS (Compare-And-Set) loop**:

```java
while (true) {
    BucketState current = ref.get();           // 1. read current state
    // ... compute new state ...
    if (ref.compareAndSet(current, newState))  // 2. commit ONLY if no one else changed it
        return result;                         // 3. success
    // else: someone else won the race → loop and retry
}
```

Instead of locking (which makes threads queue up and wait), it optimistically computes the answer and commits only if no other thread interfered. If two requests collide, one retries. This is fast and lock-free.

---

### 🪣 Token Bucket — [`TokenBucketRateLimiter.java`](core/src/main/java/com/flowgate/core/inmemory/TokenBucketRateLimiter.java)

A bucket holds tokens. Each request spends one. Tokens refill at a steady rate over time. If the bucket is empty → rejected.

Because the bucket can hold up to `burstCapacity` tokens, a quiet user can "save up" and then **burst**. This is what AWS API Gateway and Stripe use.

The key line:
```java
refillTokensPerNano = (double) config.limit() / config.window().toNanos();
```
Converts "100 per minute" into "this many tokens per nanosecond". No background timer thread — refill is computed lazily on each read.

---

### 💧 Leaky Bucket — [`LeakyBucketRateLimiter.java`](core/src/main/java/com/flowgate/core/inmemory/LeakyBucketRateLimiter.java)

The mirror image of token bucket. The bucket *fills* with requests and *leaks* (drains) at a constant rate. If a new request would overflow the bucket → rejected.

Result: traffic comes out **perfectly smooth**, no bursts allowed. Good for protecting a fragile downstream system from sudden spikes.

State stored per key: `{ lastLeakNanos, currentLevel }`. On each call, leaked amount is subtracted before the new request is added.

---

### 📜 Sliding Window Log — [`SlidingWindowLogRateLimiter.java`](core/src/main/java/com/flowgate/core/inmemory/SlidingWindowLogRateLimiter.java)

The most **accurate** and most **expensive**. Stores the actual timestamp of every request in an `ArrayDeque`. On each call:

1. Throw away timestamps older than the window.
2. Check if count ≥ limit → reject.
3. Otherwise add the current timestamp and allow.

Exact accuracy, but memory grows with traffic (1 deque entry per request in the window).

This one uses a **different concurrency approach**: `windows.compute(key, ...)`. `ConcurrentHashMap.compute` holds a short per-key lock during the lambda — atomic check-then-act for one key without blocking others. Returning `null` inside the lambda evicts empty entries (lazy memory cleanup).

---

### ⏳ Sliding Window Counter — [`SlidingWindowCounterRateLimiter.java`](core/src/main/java/com/flowgate/core/inmemory/SlidingWindowCounterRateLimiter.java)

Uses a weighted blend of two fixed-window counters to approximate a true sliding window at O(1) memory:

```
effective_count = current_window_requests
                + previous_window_requests × (1 - elapsed_fraction)
```

~99% accurate and Cloudflare's production default.

### Redis versions — [`core/redis/`](core/src/main/java/com/flowgate/core/redis/)

Each algorithm also has a Redis implementation, so many servers share one limit. The
read-decide-write step is a Lua script run with `EVAL`, which Redis executes atomically:
no two servers can both read "1 left" and both allow. The README's
"Redis atomicity" section explains why Lua and not `WATCH`/`MULTI`/`EXEC`.

All limiters share one connection ([`SharedRedisConnection`](core/src/main/java/com/flowgate/core/redis/SharedRedisConnection.java)),
and the Redis key includes the rule ([`RedisKeys`](core/src/main/java/com/flowgate/core/redis/RedisKeys.java)),
so "5 per second" and "1000 per hour" on the same user are counted separately.

### What happens when Redis is down — [`FailSafeRateLimiter.java`](core/src/main/java/com/flowgate/core/FailSafeRateLimiter.java)

Wraps a Redis limiter. If Redis throws, it applies the configured `FailurePolicy`:
`FAIL_OPEN` (allow, the default) or `FAIL_CLOSED` (deny). The Redis limiter is built lazily
through a `Supplier`, so a connection failure while *constructing* it is also caught, and the
next request simply tries again. The library's Lettuce client is configured to fail fast
(500ms command timeout, 1s connect timeout, reject commands while disconnected), so failing
open takes milliseconds rather than Lettuce's default 60 seconds.

---

## 6. The library — how `@RateLimit` works

This is Mode 1.

### Usage

```java
@RateLimit(algorithm = TOKEN_BUCKET, key = "#userId", limit = 100, window = "PT1M")
@GetMapping("/api/data")
public Data getData(@RequestParam String userId) { ... }
```

### How the pieces connect

```
HTTP request
  → Spring MVC
  → RateLimitAspect                    ← intercepts BEFORE the controller method runs
      → evaluate SpEL key expression   (e.g. "#userId" → "42")
      → FailSafeRateLimiter → Redis limiter (one per algorithm/limit/window, cached)
      → if allowed: joinPoint.proceed() → controller method runs
      → if rejected: throw RateLimitExceededException
  → the app's exception handler        → HTTP 429 with Retry-After and X-RateLimit-* headers
```

### The files

| File | Purpose |
|---|---|
| [`RateLimit.java`](library/src/main/java/com/flowgate/library/annotation/RateLimit.java) | The annotation: `algorithm`, `key` (SpEL), `limit`, `window` |
| [`RateLimitAspect.java`](library/src/main/java/com/flowgate/library/aspect/RateLimitAspect.java) | `@Around` advice: resolves the key, checks the limit, records metrics |
| [`RateLimitExceededException.java`](library/src/main/java/com/flowgate/library/exception/RateLimitExceededException.java) | Thrown on denial; carries the `RateLimitResult` for the response headers |
| [`FlowgateAutoConfiguration.java`](library/src/main/java/com/flowgate/library/autoconfigure/FlowgateAutoConfiguration.java) | Registers the Lettuce `RedisClient` (host/port or `spring.data.redis.url`), the aspect and a fallback `MeterRegistry` |
| [`RedisWarmup.java`](library/src/main/java/com/flowgate/library/autoconfigure/RedisWarmup.java) | Opens one Redis connection at startup, so the first request after a cold start does not fail open |

**What is AOP?** "Aspect-Oriented Programming" lets Spring wrap any annotated method with extra behaviour. The `@Around` annotation means: "run my code *instead of* the target method — I decide whether to call through or throw." Spring does this using dynamic proxies — at startup it wraps your beans in a proxy object that routes calls through the aspect first.

---

## 7. The service & ops

| File | Purpose |
|---|---|
| [`RateLimitCheckController.java`](service/src/main/java/com/flowgate/service/controller/RateLimitCheckController.java) | `POST /check`: any language asks "is this allowed?" over REST |
| [`GrpcRateLimitService.java`](service/src/main/java/com/flowgate/service/grpc/GrpcRateLimitService.java) | The same check over gRPC (port 9091), defined in [`flowgate.proto`](service/src/main/proto/flowgate.proto) |
| [`RateLimitCheckService.java`](service/src/main/java/com/flowgate/service/ratelimit/RateLimitCheckService.java) | Shared by REST and gRPC; prefixes keys with the tenant ID so tenants never collide |
| [`LlmGatewayController.java`](service/src/main/java/com/flowgate/service/controller/LlmGatewayController.java) | `POST /v1/completions`: a stubbed AI-gateway endpoint limited per `X-API-Key` with `@RateLimit` |
| [`GlobalExceptionHandler.java`](service/src/main/java/com/flowgate/service/exception/GlobalExceptionHandler.java) | 429 with rate-limit headers; 400 for invalid input |
| [`logging/`](service/src/main/java/com/flowgate/service/logging/) | Correlation IDs for REST and gRPC, JSON logs under the `docker` profile |
| [`Dockerfile`](Dockerfile), [`docker-compose.yml`](docker-compose.yml) | Container image, and a local stack: Redis, the service, optional Prometheus and Grafana |
| [`benchmark/`](benchmark/) | JMH benchmarks for every algorithm, in memory and against Redis |

The live demo runs this same image on Google Cloud Run, with Upstash as the Redis. Cloud Run
exposes one port, so only REST is public there; gRPC is available locally.

---

## 8. Where the project stands

Everything in the original eight-week plan is built: four algorithms in memory and on Redis,
the `@RateLimit` library, the REST and gRPC service, metrics and dashboards, benchmarks, a
container image and a live deployment. Kubernetes manifests are planned for v1.1.

---

## 9. Suggested learning order

1. **Run the tests** — `mvn clean install` (Docker must be running for the Testcontainers tests).
2. **Read the 3 core contracts** — `RateLimiter`, `RateLimitResult`, `RateLimiterConfig`. They're small and define everything.
3. **Read `TokenBucketRateLimiter` carefully** — focus on the CAS `while(true)` loop. Once it clicks, the other in-memory limiters are variations.
4. **Compare it with `RedisTokenBucketRateLimiter`** — the same logic as a Lua script, and why it has to be atomic.
5. **Read `FailSafeRateLimiter`** — what happens when Redis is down, and the lazy-`Supplier` bug story in the README.
6. **Trace a request end to end** — `POST /v1/completions` → `RateLimitAspect` → Redis → 429.
