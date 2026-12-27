package com.flowgate.library.autoconfigure;

import com.flowgate.core.FailurePolicy;
import com.flowgate.core.redis.SharedRedisConnection;
import com.flowgate.library.aspect.RateLimitAspect;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;

import java.time.Duration;

/**
 * Spring Boot auto-configuration for the Flowgate rate limiting library.
 *
 * <h3>How Spring Boot discovers this class</h3>
 * Spring Boot 3.x reads:
 * {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports}
 * Any project with {@code flowgate-library} on its classpath gets rate limiting
 * configured automatically — no {@code @Import} or {@code @EnableFlowgate} needed.
 *
 * <h3>Beans registered</h3>
 * <ul>
 *   <li>{@code RedisClient} — Lettuce client pointed at spring.data.redis.host/port.
 *       Skipped if the consuming app already defines its own {@code RedisClient} bean.</li>
 *   <li>{@code SharedRedisConnection} — the one connection all rate limiters use,
 *       opened on the first check.</li>
 *   <li>{@code RateLimitAspect} — AOP interceptor for {@code @RateLimit} annotations.</li>
 *   <li>{@code RedisWarmup} — opens one connection at startup so the first request after
 *       a cold start does not fail open. Off with {@code flowgate.redis.warmup=false}.</li>
 * </ul>
 *
 * <h3>@EnableAspectJAutoProxy</h3>
 * Tells Spring to create AOP proxies for beans annotated with @Aspect.
 * Without this, {@link RateLimitAspect} would be a Spring bean but its
 * advice would never fire.
 *
 * <h3>@ConditionalOnClass</h3>
 * Only activates if Lettuce is on the classpath, preventing activation
 * in environments without Redis support.
 */
@AutoConfiguration
@EnableAspectJAutoProxy
@ConditionalOnClass(name = "io.lettuce.core.RedisClient")
public class FlowgateAutoConfiguration {

    /**
     * Lettuce client used by all Redis-backed rate limiters.
     *
     * <p>Reads {@code spring.data.redis.host} and {@code spring.data.redis.port}
     * (defaulting to localhost:6379) so consuming apps configure Redis the
     * same way they would for Spring Data Redis.
     *
     * <h3>Timeouts: why fail-open needs them</h3>
     * Lettuce's defaults are a 10s connect timeout and a 60s command timeout, and while
     * disconnected it queues commands until they time out. With those defaults a Redis
     * outage made every rate-limit check block for up to 60s before
     * {@code FailSafeRateLimiter} could fail open, which is an outage in all but name.
     * So the client here:
     * <ul>
     *   <li>gives up on a command after {@code flowgate.redis.command-timeout} (default 500ms),</li>
     *   <li>gives up on a new connection after {@code flowgate.redis.connect-timeout} (default 1s),</li>
     *   <li>rejects commands immediately while the connection is down, instead of queueing them.</li>
     * </ul>
     * Each of those surfaces as a {@code RedisException}, which the failure policy handles.
     * Lettuce keeps reconnecting in the background, so checks recover once Redis is back.
     *
     * <p>{@code @ConditionalOnMissingBean}: if the consuming app already provides
     * a {@code RedisClient} bean, we use that one instead of creating a second
     * connection to Redis.
     */
    @Bean
    @ConditionalOnMissingBean
    public RedisClient flowgateRedisClient(
            @Value("${spring.data.redis.host:localhost}") String host,
            @Value("${spring.data.redis.port:6379}") int port,
            @Value("${spring.data.redis.url:}") String url,
            @Value("${flowgate.redis.command-timeout:500ms}") String commandTimeout,
            @Value("${flowgate.redis.connect-timeout:1s}") String connectTimeout) {
        Duration command = DurationStyle.detectAndParse(commandTimeout);
        Duration connect = DurationStyle.detectAndParse(connectTimeout);

        // A full URL wins over host/port. Hosted Redis such as Upstash needs one,
        // because it carries the password and rediss:// (TLS).
        RedisURI uri = url.isBlank()
                ? RedisURI.builder().withHost(host).withPort(port).build()
                : RedisURI.create(url);
        uri.setTimeout(command);

        RedisClient client = RedisClient.create(uri);
        client.setOptions(ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(connect).build())
                .timeoutOptions(TimeoutOptions.enabled(command))
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .build());
        return client;
    }

    /**
     * Opens a Redis connection at startup, before the web server takes traffic.
     * See {@link RedisWarmup} for why the first request after a cold start needs it.
     */
    @Bean
    @ConditionalOnProperty(name = "flowgate.redis.warmup", havingValue = "true", matchIfMissing = true)
    public RedisWarmup flowgateRedisWarmup(RedisClient flowgateRedisClient) {
        return new RedisWarmup(flowgateRedisClient);
    }

    /**
     * Fallback {@Code MeterRegistry} for consuming apps that haven't configured
     * their own (e.g. via Spring Boot Actuator + micrometer-registry-prometheus).
     * if the app HAS Actuator on the classpath, Spring Boot's own autoconfiguration
     * creates a real registry first and this bean is skipped via {@code @ConditionalOnMissingBean}.
     */
    @Bean
    @ConditionalOnMissingBean(MeterRegistry.class)
    public MeterRegistry meterRegistry() {
        return new SimpleMeterRegistry();
    }

    /**
     * The connection every limiter shares, however many rules there are. Creating the bean
     * does not connect; Spring closes it on shutdown, before the {@code RedisClient}.
     */
    @Bean
    @ConditionalOnMissingBean
    public SharedRedisConnection flowgateRedisConnection(RedisClient flowgateRedisClient) {
        return new SharedRedisConnection(flowgateRedisClient);
    }

    /**
     * The AOP aspect that intercepts {@code @RateLimit}-annotated methods.
     * Injected with the shared connection, opened from the {@code RedisClient} bean
     * (ours or the app's own).
     */
    @Bean
    public RateLimitAspect rateLimitAspect(SharedRedisConnection flowgateRedisConnection,
                                           @Value("${flowgate.failure-policy:FAIL_OPEN}") FailurePolicy failurePolicy,
                                           MeterRegistry flowgateMeterRegistry) {
        return new RateLimitAspect(flowgateRedisConnection, failurePolicy, flowgateMeterRegistry);
    }
}
