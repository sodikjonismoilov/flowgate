package com.flowgate.service;

import com.flowgate.service.grpc.proto.Algorithm;
import com.flowgate.service.grpc.proto.CheckRequest;
import com.flowgate.service.grpc.proto.CheckResponse;
import com.flowgate.service.grpc.proto.RateLimitServiceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.lettuce.core.RedisClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Full-stack tests for flowgate-service: the real Spring Boot app on a random port,
 * a real Redis in Docker, and the gRPC service over an in-process channel.
 *
 * <p>Each test uses fresh random API keys, tenants and rate-limit keys, so tests that
 * share the one Redis container never see each other's counters.
 */
@Testcontainers
// Spring Boot turns metrics export off in tests by default; this puts /actuator/prometheus back.
@AutoConfigureObservability
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // Serve gRPC in-process only: no port to collide with, no network in the test.
                "grpc.server.port=-1",
                "grpc.server.in-process-name=flowgate-test",
                "logging.level.com.flowgate=INFO"
        })
class FlowgateServiceIntegrationTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", redis::getFirstMappedPort);
    }

    @Autowired
    TestRestTemplate http;

    @Autowired
    RedisClient redisClient;

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    // ── POST /v1/completions: the @RateLimit demo endpoint ─────────────────────

    @Nested
    class Completions {

        private ResponseEntity<Map> complete(String apiKey) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("X-API-Key", apiKey);
            return http.postForEntity("/v1/completions",
                    new HttpEntity<>(Map.of("prompt", "hello"), headers), Map.class);
        }

        @Test
        void allowsTheBurstThenReturns429WithRateLimitHeaders() {
            String apiKey = unique("key");

            // limit = 10/min with burst capacity 2 x limit, so exactly 20 get through cold
            for (int i = 0; i < 20; i++) {
                ResponseEntity<Map> ok = complete(apiKey);
                assertThat(ok.getStatusCode()).as("request %d", i + 1).isEqualTo(HttpStatus.OK);
                assertThat(ok.getBody()).containsEntry("tenantId", apiKey);
            }

            ResponseEntity<Map> rejected = complete(apiKey);

            assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(rejected.getHeaders().getFirst("X-RateLimit-Limit")).isEqualTo("10");
            assertThat(rejected.getHeaders().getFirst("X-RateLimit-Remaining")).isEqualTo("0");
            assertThat(Long.parseLong(rejected.getHeaders().getFirst("Retry-After"))).isPositive();
            assertThat(rejected.getBody()).containsEntry("error", "rate_limit_exceeded");
        }

        @Test
        void oneTenantHittingItsLimitDoesNotAffectAnother() {
            String noisy = unique("noisy");
            String quiet = unique("quiet");

            for (int i = 0; i < 20; i++) {
                complete(noisy);
            }
            assertThat(complete(noisy).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

            assertThat(complete(quiet).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        void missingApiKeyIsABadRequest() {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<Map> response = http.postForEntity("/v1/completions",
                    new HttpEntity<>(Map.of("prompt", "hello"), headers), Map.class);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    // ── POST /check: the language-agnostic REST checkpoint ──────────────────────

    @Nested
    class RestCheck {

        private ResponseEntity<Map> check(Map<String, Object> body) {
            return http.postForEntity("/check", body, Map.class);
        }

        private Map<String, Object> request(String tenant, String key, int limit) {
            return Map.of("tenantId", tenant, "key", key, "algorithm", "SLIDING_WINDOW_LOG",
                    "limit", limit, "windowMillis", 60_000);
        }

        @Test
        void countsDownRemainingThenDenies() {
            String tenant = unique("tenant");

            ResponseEntity<Map> first = check(request(tenant, "user:1", 2));
            assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(first.getBody()).containsEntry("allowed", true).containsEntry("remaining", 1);

            check(request(tenant, "user:1", 2));
            ResponseEntity<Map> denied = check(request(tenant, "user:1", 2));

            // A denial is a successful check, not an HTTP error: the caller decides what to do.
            assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(denied.getBody()).containsEntry("allowed", false).containsEntry("remaining", 0);
            assertThat(((Number) denied.getBody().get("retryAfterMillis")).longValue()).isPositive();
        }

        @Test
        void sameKeyUnderDifferentTenantsIsIsolated() {
            String acme = unique("acme");
            String widgetco = unique("widgetco");

            check(request(acme, "user:42", 1));
            assertThat(check(request(acme, "user:42", 1)).getBody()).containsEntry("allowed", false);

            assertThat(check(request(widgetco, "user:42", 1)).getBody()).containsEntry("allowed", true);
        }

        @Test
        void newLimitsFromCallersDoNotOpenNewRedisConnections() {
            String tenant = unique("tenant");
            check(request(tenant, "user:1", 1));   // the shared connection is open from here on
            long before = redisConnections();

            for (int limit = 101; limit <= 130; limit++) {
                assertThat(check(request(tenant, "user:1", limit)).getBody()).containsEntry("allowed", true);
            }

            assertThat(redisConnections()).isEqualTo(before);
        }

        private long redisConnections() {
            try (var connection = redisClient.connect()) {
                return connection.sync().clientList().lines().filter(line -> !line.isBlank()).count();
            }
        }

        @Test
        void differentRulesOnOneKeyAreCountedSeparately() {
            String tenant = unique("tenant");
            check(request(tenant, "user:1", 1));
            assertThat(check(request(tenant, "user:1", 1)).getBody()).containsEntry("allowed", false);

            assertThat(check(request(tenant, "user:1", 10)).getBody())
                    .containsEntry("allowed", true).containsEntry("remaining", 9);
        }

        @Test
        void invalidRequestIsA400NotA500() {
            ResponseEntity<Map> blankTenant = check(request("", "user:1", 5));
            ResponseEntity<Map> zeroLimit = check(request(unique("tenant"), "user:1", 0));

            assertThat(blankTenant.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(blankTenant.getBody()).containsEntry("detail", "tenant_id must be set");
            assertThat(zeroLimit.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        void aColonInTheTenantDoesNotReachAnotherTenantsCounter() {
            String tenant = unique("tenant");
            check(request(tenant, "b:c", 1));
            assertThat(check(request(tenant, "b:c", 1)).getBody()).containsEntry("allowed", false);

            assertThat(check(request(tenant + ":b", "c", 1)).getBody()).containsEntry("allowed", true);
            // Nor does writing the escaped form of that tenant by hand.
            assertThat(check(request(tenant + "%3Ab", "c", 1)).getBody()).containsEntry("allowed", true);
        }

        @Test
        void missingKeyIsA400() {
            ResponseEntity<Map> response = check(Map.of("tenantId", unique("tenant"),
                    "algorithm", "TOKEN_BUCKET", "limit", 5, "windowMillis", 60_000));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).containsEntry("detail", "key must be set");
        }

        @Test
        void unknownAlgorithmIsA400() {
            ResponseEntity<Map> response = check(Map.of("tenantId", "t", "key", "k",
                    "algorithm", "FIXED_WINDOW", "limit", 5, "windowMillis", 60_000));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    // ── gRPC RateLimitService/CheckRateLimit ────────────────────────────────────

    @Nested
    class Grpc {

        private ManagedChannel channel;
        private RateLimitServiceGrpc.RateLimitServiceBlockingStub stub;

        @BeforeEach
        void connect() {
            channel = InProcessChannelBuilder.forName("flowgate-test").directExecutor().build();
            stub = RateLimitServiceGrpc.newBlockingStub(channel);
        }

        @AfterEach
        void disconnect() {
            channel.shutdownNow();
        }

        private CheckRequest.Builder request(String tenant, String key, long limit) {
            return CheckRequest.newBuilder()
                    .setTenantId(tenant)
                    .setKey(key)
                    .setAlgorithm(Algorithm.SLIDING_WINDOW_COUNTER)
                    .setLimit(limit)
                    .setWindowMillis(60_000);
        }

        @Test
        void allowsThenDenies() {
            String tenant = unique("tenant");

            CheckResponse first = stub.checkRateLimit(request(tenant, "user:1", 1).build());
            CheckResponse second = stub.checkRateLimit(request(tenant, "user:1", 1).build());

            assertThat(first.getAllowed()).isTrue();
            assertThat(second.getAllowed()).isFalse();
            assertThat(second.getRetryAfterMillis()).isPositive();
        }

        @Test
        void restAndGrpcShareOneQuota() {
            String tenant = unique("tenant");
            Map<String, Object> rest = Map.of("tenantId", tenant, "key", "user:1",
                    "algorithm", "SLIDING_WINDOW_COUNTER", "limit", 1, "windowMillis", 60_000);

            assertThat(http.postForEntity("/check", rest, Map.class).getBody()).containsEntry("allowed", true);

            // Same tenant, key and config over the other transport: the quota is already spent.
            assertThat(stub.checkRateLimit(request(tenant, "user:1", 1).build()).getAllowed()).isFalse();
        }

        @Test
        void unspecifiedAlgorithmIsInvalidArgument() {
            CheckRequest bad = request(unique("tenant"), "user:1", 5)
                    .setAlgorithm(Algorithm.ALGORITHM_UNSPECIFIED).build();

            assertThatThrownBy(() -> stub.checkRateLimit(bad))
                    .isInstanceOf(StatusRuntimeException.class)
                    .extracting(e -> ((StatusRuntimeException) e).getStatus().getCode())
                    .isEqualTo(Status.Code.INVALID_ARGUMENT);
        }

        @Test
        void missingKeyIsInvalidArgument() {
            CheckRequest bad = request(unique("tenant"), "", 5).build();

            assertThatThrownBy(() -> stub.checkRateLimit(bad))
                    .isInstanceOf(StatusRuntimeException.class)
                    .extracting(e -> ((StatusRuntimeException) e).getStatus().getCode())
                    .isEqualTo(Status.Code.INVALID_ARGUMENT);
        }

        @Test
        void missingTenantIsInvalidArgument() {
            CheckRequest bad = request("", "user:1", 5).build();

            assertThatThrownBy(() -> stub.checkRateLimit(bad))
                    .isInstanceOf(StatusRuntimeException.class)
                    .extracting(e -> ((StatusRuntimeException) e).getStatus().getCode())
                    .isEqualTo(Status.Code.INVALID_ARGUMENT);
        }
    }

    // ── Cross-cutting: correlation IDs and metrics ──────────────────────────────

    @Nested
    class Observability {

        @Test
        void echoesAnIncomingCorrelationId() {
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Correlation-Id", "trace-123");
            ResponseEntity<String> response = http.exchange("/actuator/health",
                    org.springframework.http.HttpMethod.GET, new HttpEntity<>(headers), String.class);

            assertThat(response.getHeaders().getFirst("X-Correlation-Id")).isEqualTo("trace-123");
        }

        @Test
        void generatesACorrelationIdWhenNoneIsSent() {
            ResponseEntity<String> response = http.getForEntity("/actuator/health", String.class);

            String id = response.getHeaders().getFirst("X-Correlation-Id");
            assertThat(id).isNotBlank();
            assertThat(UUID.fromString(id)).isNotNull();
        }

        @Test
        void exposesFlowgateMetricsToPrometheus() {
            http.postForEntity("/check", Map.of("tenantId", unique("t"), "key", "k",
                    "algorithm", "TOKEN_BUCKET", "limit", 5, "windowMillis", 60_000), Map.class);

            String scrape = http.getForObject("/actuator/prometheus", String.class);

            assertThat(scrape)
                    .contains("flowgate_requests_total{")
                    .contains("flowgate_check_duration_seconds_count{")
                    .doesNotContain("tenant_id");   // unbounded label cardinality stays out
        }
    }
}
