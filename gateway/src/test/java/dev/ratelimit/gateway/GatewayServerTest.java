package dev.ratelimit.gateway;

import dev.ratelimit.core.InMemoryRateLimiter;
import dev.ratelimit.core.Policy;
import dev.ratelimit.core.TimeSource;
import dev.ratelimit.core.redis.RedisException;
import dev.ratelimit.core.resilience.CircuitBreaker;
import dev.ratelimit.core.resilience.ResilientRateLimiter;
import dev.ratelimit.gateway.demo.EchoServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs a real gateway in front of a real echo upstream, on random ports, and talks to it over HTTP. */
class GatewayServerTest {

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private EchoServer echo;
    private GatewayServer gateway;
    private String base;

    @BeforeEach
    void setUp() throws IOException {
        echo = new EchoServer(0, "echo-test").start();
        Map<String, String> m = new HashMap<>();
        m.put("server.port", "0");
        m.put("server.instance-id", "test-gateway");
        m.put("upstream.timeout-ms", "500");
        m.put("upstream.max-body-bytes", "1024");
        m.put("routes", "orders,public,svc,dead");
        put(m, "orders", "/api/orders", "http://localhost:" + echo.port(), "api-key", "fixed_window", "3");
        put(m, "public", "/public", "http://localhost:" + echo.port(), "ip", "fixed_window", "1");
        put(m, "svc", "/svc", "http://localhost:" + echo.port(), "ip", "fixed_window", "100");
        m.put("route.svc.strip-prefix", "true");
        put(m, "dead", "/dead", "http://localhost:" + closedPort(), "ip", "fixed_window", "100");
        start(GatewayConfig.of(m), new InMemoryRateLimiter());
    }

    @AfterEach
    void tearDown() {
        if (gateway != null) gateway.close();
        if (echo != null) echo.close();
    }

    @Test
    void forwardsTheRequestAndAddsRateLimitHeaders() throws Exception {
        HttpResponse<String> response = get("/api/orders/7?status=open", "key-a");
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"path\":\"/api/orders/7\""), response.body());
        assertTrue(response.body().contains("\"query\":\"status=open\""), response.body());
        assertEquals("echo-test", response.headers().firstValue("X-Upstream").orElse(""), "upstream headers pass through");
        assertEquals("3", header(response, "RateLimit-Limit"));
        assertEquals("2", header(response, "RateLimit-Remaining"));
        assertEquals("test-gateway", header(response, "X-Gateway-Instance"));
    }

    @Test
    void answers429WithRetryAfterOnceTheLimitIsUsed() throws Exception {
        for (int i = 0; i < 3; i++) assertEquals(200, get("/api/orders", "key-a").statusCode());
        HttpResponse<String> limited = get("/api/orders", "key-a");
        assertEquals(429, limited.statusCode());
        assertEquals("0", header(limited, "RateLimit-Remaining"));
        assertTrue(Long.parseLong(header(limited, "Retry-After")) >= 1);
        assertTrue(limited.body().contains("\"error\":\"rate_limited\""), limited.body());
    }

    @Test
    void eachApiKeyHasItsOwnLimit() throws Exception {
        for (int i = 0; i < 3; i++) get("/api/orders", "key-a");
        assertEquals(429, get("/api/orders", "key-a").statusCode());
        assertEquals(200, get("/api/orders", "key-b").statusCode());
    }

    @Test
    void apiKeyRoutesRejectRequestsWithoutAKey() throws Exception {
        HttpResponse<String> response = get("/api/orders", null);
        assertEquals(401, response.statusCode());
        assertTrue(response.body().contains("Missing X-API-Key"), response.body());
    }

    @Test
    void ipRoutesIgnoreSpoofedForwardedForHeaders() throws Exception {
        // trust-forwarded-for is off, so a client cannot dodge its limit by inventing X-Forwarded-For values.
        assertEquals(200, send(request("/public").header("X-Forwarded-For", "1.1.1.1")).statusCode());
        assertEquals(429, send(request("/public").header("X-Forwarded-For", "2.2.2.2")).statusCode());
    }

    @Test
    void unknownPathsGet404() throws Exception {
        assertEquals(404, get("/nowhere", null).statusCode());
    }

    @Test
    void stripPrefixRemovesTheRoutePath() throws Exception {
        HttpResponse<String> response = get("/svc/hello/world", null);
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"path\":\"/hello/world\""), response.body());
    }

    @Test
    void forwardsRequestBodiesAndClientAddress() throws Exception {
        HttpResponse<String> response = send(request("/svc/items")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"pen\"}")));
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"method\":\"POST\""), response.body());
        assertTrue(response.body().contains("\"body_bytes\":14"), response.body());
        assertTrue(response.body().contains("\"forwarded_for\":\"127.0.0.1\""), response.body());
    }

    @Test
    void rejectsBodiesOverTheLimit() throws Exception {
        HttpResponse<String> response = send(request("/svc/upload")
                .POST(HttpRequest.BodyPublishers.ofString("x".repeat(2048))));
        assertEquals(413, response.statusCode());
    }

    @Test
    void unreachableUpstreamGives502() throws Exception {
        assertEquals(502, get("/dead", null).statusCode());
    }

    @Test
    void slowUpstreamGives504() throws Exception {
        assertEquals(504, get("/svc/slow?delay_ms=2000", null).statusCode());
    }

    @Test
    void metricsCountEveryOutcome() throws Exception {
        for (int i = 0; i < 4; i++) get("/api/orders", "key-m");
        get("/nowhere", null);
        String metrics = get("/_gateway/metrics", null).body();
        assertTrue(metrics.contains("gateway_requests_total{route=\"orders\",outcome=\"allowed\"} 3"), metrics);
        assertTrue(metrics.contains("gateway_requests_total{route=\"orders\",outcome=\"limited\"} 1"), metrics);
        assertTrue(metrics.contains("gateway_requests_total{route=\"none\",outcome=\"not_found\"} 1"), metrics);
        assertTrue(metrics.contains("gateway_limiter_duration_seconds_count{route=\"orders\"} 4"), metrics);
        assertTrue(metrics.contains("# TYPE gateway_upstream_duration_seconds histogram"), metrics);
    }

    @Test
    void healthReportsStatus() throws Exception {
        HttpResponse<String> response = get("/_gateway/health", null);
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"UP\""), response.body());
        assertTrue(response.body().contains("\"instance\":\"test-gateway\""), response.body());
    }

    @Test
    void keepsServingInDegradedModeWhenRedisIsDown() throws Exception {
        gateway.close();
        Map<String, String> m = new HashMap<>();
        m.put("server.port", "0");
        m.put("routes", "orders");
        put(m, "orders", "/api/orders", "http://localhost:" + echo.port(), "api-key", "fixed_window", "2");
        CircuitBreaker breaker = new CircuitBreaker(1, 60_000, TimeSource.system());
        ResilientRateLimiter limiter = new ResilientRateLimiter(
                (key, policy, permits) -> {
                    throw new RedisException("connection refused");
                },
                breaker, ResilientRateLimiter.FailureMode.LOCAL_FALLBACK, new InMemoryRateLimiter(), 1.0);
        gatewayWithHealth(GatewayConfig.of(m), limiter, false);

        assertEquals(200, get("/api/orders", "k").statusCode());
        assertEquals(200, get("/api/orders", "k").statusCode());
        assertEquals(429, get("/api/orders", "k").statusCode(), "the local fallback still enforces the limit");

        String health = get("/_gateway/health", null).body();
        assertTrue(health.contains("\"status\":\"DEGRADED\""), health);
        assertTrue(health.contains("\"breaker\":\"OPEN\""), health);
        String metrics = get("/_gateway/metrics", null).body();
        assertTrue(metrics.contains("gateway_limiter_breaker_state 2"), metrics);
        assertTrue(metrics.contains("gateway_limiter_degraded_decisions_total 3"), metrics);
        assertTrue(metrics.contains("# TYPE gateway_limiter_degraded_decisions_total counter"), metrics);
    }

    @Test
    void tokenBucketRoutesWorkEndToEnd() throws Exception {
        gateway.close();
        Map<String, String> m = new HashMap<>();
        m.put("server.port", "0");
        m.put("routes", "burst");
        m.put("route.burst.path", "/burst");
        m.put("route.burst.upstream", "http://localhost:" + echo.port());
        m.put("route.burst.algorithm", "token_bucket");
        m.put("route.burst.capacity", "2");
        m.put("route.burst.refill-per-second", "0.5");
        start(GatewayConfig.of(m), new InMemoryRateLimiter());
        assertEquals(new Policy.TokenBucket(2, 0.5), GatewayConfig.of(m).routeFor("/burst").policy());
        assertEquals(200, get("/burst", null).statusCode());
        assertEquals(200, get("/burst", null).statusCode());
        HttpResponse<String> limited = get("/burst", null);
        assertEquals(429, limited.statusCode());
        assertEquals("2", header(limited, "Retry-After"), "one token every 2 seconds");
    }

    // ---- helpers ----

    private void start(GatewayConfig config, dev.ratelimit.core.RateLimiter limiter) throws IOException {
        gatewayWithHealth(config, limiter, true);
    }

    private void gatewayWithHealth(GatewayConfig config, dev.ratelimit.core.RateLimiter limiter, boolean redisUp)
            throws IOException {
        gateway = new GatewayServer(config, limiter, () -> redisUp);
        gateway.start();
        base = "http://localhost:" + gateway.port();
    }

    private static void put(Map<String, String> m, String name, String path, String upstream, String key,
                            String algorithm, String limit) {
        m.put("route." + name + ".path", path);
        m.put("route." + name + ".upstream", upstream);
        m.put("route." + name + ".key", key);
        m.put("route." + name + ".algorithm", algorithm);
        m.put("route." + name + ".limit", limit);
        m.put("route." + name + ".window-ms", "3600000");
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10));
    }

    private HttpResponse<String> get(String path, String apiKey) throws Exception {
        HttpRequest.Builder builder = request(path).GET();
        if (apiKey != null) builder.header("X-API-Key", apiKey);
        return send(builder);
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElseThrow(() -> new AssertionError("missing header " + name));
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void headRequestsGetHeadersOnly() throws Exception {
        HttpResponse<String> response = send(request("/svc/x").method("HEAD", HttpRequest.BodyPublishers.noBody()));
        assertEquals(200, response.statusCode());
        assertFalse(response.headers().firstValue("RateLimit-Limit").isEmpty());
        assertEquals("", response.body());
    }
}
