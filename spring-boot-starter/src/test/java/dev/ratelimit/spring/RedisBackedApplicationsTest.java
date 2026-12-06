package dev.ratelimit.spring;

import dev.ratelimit.core.redis.RedisClient;
import dev.ratelimit.spring.app.TestApplication;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real Spring Boot applications on real ports with the Redis backend. The key test starts two instances of the
 * same application and checks that together they allow exactly one limit.
 *
 * <p>Needs Redis at REDIS_HOST:REDIS_PORT (default localhost:6379). Skipped without it, unless REQUIRE_REDIS=true.
 */
class RedisBackedApplicationsTest {

    private static final String HOST = env("REDIS_HOST", "localhost");
    private static final int PORT = Integer.parseInt(env("REDIS_PORT", "6379"));

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final List<ConfigurableApplicationContext> apps = new ArrayList<>();
    private String prefix;

    @BeforeEach
    void requireRedis() {
        try (RedisClient probe = new RedisClient(RedisClient.Config.of(HOST, PORT))) {
            if (!probe.ping()) {
                String message = "Redis is not running at " + HOST + ":" + PORT;
                if (Boolean.parseBoolean(env("REQUIRE_REDIS", "false"))) fail(message);
                assumeTrue(false, message);
            }
        }
        prefix = "test:" + UUID.randomUUID() + ":";
    }

    @AfterEach
    void stopApps() {
        apps.forEach(ConfigurableApplicationContext::close);
        try (RedisClient redis = new RedisClient(RedisClient.Config.of(HOST, PORT))) {
            if (redis.execute("KEYS", prefix + "*") instanceof List<?> keys && !keys.isEmpty()) {
                String[] command = new String[keys.size() + 1];
                command[0] = "DEL";
                for (int i = 0; i < keys.size(); i++) command[i + 1] = (String) keys.get(i);
                redis.execute(command);
            }
        }
    }

    @Test
    void twoApplicationInstancesShareOneExactLimit() throws Exception {
        int first = start("--ratelimit.redis.host=" + HOST, "--ratelimit.redis.port=" + PORT);
        int second = start("--ratelimit.redis.host=" + HOST, "--ratelimit.redis.port=" + PORT);

        // /api/orders allows 2 per API key per hour. Send 40 concurrent requests, alternating between instances.
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger limited = new AtomicInteger();
        List<Future<?>> calls = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 40; i++) {
                int port = i % 2 == 0 ? first : second;
                calls.add(pool.submit(() -> {
                    int status = send("POST", port, "/api/orders", "shared-key").statusCode();
                    if (status == 200) allowed.incrementAndGet();
                    if (status == 429) limited.incrementAndGet();
                    return null;
                }));
            }
        }
        for (Future<?> call : calls) call.get();
        assertThat(allowed.get()).isEqualTo(2);
        assertThat(limited.get()).isEqualTo(38);
    }

    @Test
    void healthIsUpWithRedis() throws Exception {
        int port = start("--ratelimit.redis.host=" + HOST, "--ratelimit.redis.port=" + PORT);
        HttpResponse<String> health = send("GET", port, "/actuator/health/rateLimit", null);
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).contains("\"status\":\"UP\"").contains("\"backend\":\"redis\"");
    }

    @Test
    void localFallbackKeepsLimitingWhenRedisIsDown() throws Exception {
        int port = start("--ratelimit.redis.port=" + closedPort(), "--ratelimit.redis.timeout=100ms",
                "--ratelimit.resilience.failure-threshold=1", "--ratelimit.resilience.open-duration=1m");
        assertThat(send("POST", port, "/api/orders", "k").statusCode()).isEqualTo(200);
        assertThat(send("POST", port, "/api/orders", "k").statusCode()).isEqualTo(200);
        assertThat(send("POST", port, "/api/orders", "k").statusCode()).isEqualTo(429);

        HttpResponse<String> health = send("GET", port, "/actuator/health/rateLimit", null);
        assertThat(health.body()).contains("\"status\":\"DEGRADED\"").contains("\"breaker\":\"OPEN\"");
        HttpResponse<String> metric = send("GET", port, "/actuator/metrics/ratelimit.breaker.state", null);
        assertThat(metric.body()).contains("\"value\":2.0");
    }

    @Test
    void failClosedRefusesRequestsAndReportsDown() throws Exception {
        int port = start("--ratelimit.redis.port=" + closedPort(), "--ratelimit.redis.timeout=100ms",
                "--ratelimit.resilience.failure-mode=fail_closed", "--ratelimit.resilience.failure-threshold=1");
        HttpResponse<String> response = send("POST", port, "/api/orders", "k");
        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(response.headers().firstValue("Retry-After")).hasValue("1");
        assertThat(send("GET", port, "/api/open", null).statusCode())
                .as("endpoints without @RateLimited are unaffected").isEqualTo(200);
        HttpResponse<String> health = send("GET", port, "/actuator/health/rateLimit", null);
        assertThat(health.statusCode()).isEqualTo(503);
        assertThat(health.body()).contains("\"status\":\"DOWN\"");
    }

    // ---- helpers ----

    private int start(String... args) {
        List<String> all = new ArrayList<>(List.of(args));
        all.add("--server.port=0");
        all.add("--ratelimit.key-prefix=" + prefix);
        all.add("--management.endpoint.health.show-details=always");
        all.add("--management.endpoints.web.exposure.include=health,metrics");
        ConfigurableApplicationContext app = SpringApplication.run(TestApplication.class, all.toArray(String[]::new));
        apps.add(app);
        return ((WebServerApplicationContext) app).getWebServer().getPort();
    }

    private HttpResponse<String> send(String method, int port, String path, String apiKey) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (apiKey != null) request.header("X-API-Key", apiKey);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
