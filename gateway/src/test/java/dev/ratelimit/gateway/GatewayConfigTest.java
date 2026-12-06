package dev.ratelimit.gateway;

import dev.ratelimit.core.Policy;
import dev.ratelimit.core.resilience.ResilientRateLimiter.FailureMode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GatewayConfigTest {

    private static Map<String, String> base() {
        Map<String, String> m = new HashMap<>();
        m.put("routes", "api, orders");
        m.put("route.api.path", "/api");
        m.put("route.api.upstream", "http://localhost:9000/");
        m.put("route.api.algorithm", "fixed_window");
        m.put("route.api.limit", "100");
        m.put("route.api.window-ms", "60000");
        m.put("route.orders.path", "/api/orders/");
        m.put("route.orders.upstream", "http://orders:8080");
        m.put("route.orders.algorithm", "token_bucket");
        m.put("route.orders.capacity", "20");
        m.put("route.orders.refill-per-second", "2.5");
        m.put("route.orders.key", "api-key");
        m.put("route.orders.strip-prefix", "true");
        return m;
    }

    @Test
    void parsesRoutesAndDefaults() {
        GatewayConfig config = GatewayConfig.of(base());
        assertEquals(8080, config.port());
        assertEquals(FailureMode.LOCAL_FALLBACK, config.failureMode());
        assertEquals("rl:", config.limiterKeyPrefix());
        assertEquals(2, config.routes().size());

        Route orders = config.routeFor("/api/orders/42");
        assertEquals("orders", orders.name());
        assertEquals("/api/orders", orders.pathPrefix(), "trailing slash removed");
        assertEquals(new Policy.TokenBucket(20, 2.5), orders.policy());
        assertEquals(Route.KeyStrategy.API_KEY, orders.keyBy());
        assertEquals("/42", orders.upstreamPath("/api/orders/42"));

        Route api = config.routeFor("/api/users");
        assertEquals(new Policy.FixedWindow(100, Duration.ofMinutes(1)), api.policy());
        assertEquals("http://localhost:9000", api.upstream().toString(), "trailing slash removed");
        assertEquals("/api/users", api.upstreamPath("/api/users"));
    }

    @Test
    void longestPrefixWinsAndPrefixesMatchWholeSegments() {
        GatewayConfig config = GatewayConfig.of(base());
        assertEquals("orders", config.routeFor("/api/orders").name());
        assertEquals("api", config.routeFor("/api/ordersX").name(), "/api/orders must not match /api/ordersX");
        assertNull(config.routeFor("/other"));
        assertNull(config.routeFor("/apix"));
    }

    @Test
    void environmentOverridesTheFile() {
        Properties properties = new Properties();
        properties.putAll(base());
        Map<String, String> env = Map.of(
                "GATEWAY_REDIS_HOST", "redis",
                "GATEWAY_SERVER_PORT", "9090",
                "GATEWAY_ROUTE_API_LIMIT", "5",
                "GATEWAY_LIMITER_FAILURE_MODE", "fail_closed");
        GatewayConfig config = GatewayConfig.from(properties, env::get);
        assertEquals("redis", config.redisHost());
        assertEquals(9090, config.port());
        assertEquals(5, config.routeFor("/api").policy().limit());
        assertEquals(FailureMode.FAIL_CLOSED, config.failureMode());
    }

    @Test
    void readsAllFourAlgorithms() {
        Map<String, String> m = base();
        m.put("routes", "a,b");
        m.put("route.a.path", "/a");
        m.put("route.a.upstream", "http://x");
        m.put("route.a.algorithm", "sliding-window-log");
        m.put("route.a.limit", "3");
        m.put("route.a.window-ms", "1000");
        m.put("route.b.path", "/b");
        m.put("route.b.upstream", "https://y");
        m.put("route.b.algorithm", "SLIDING_WINDOW_COUNTER");
        m.put("route.b.limit", "4");
        m.put("route.b.window-ms", "2000");
        GatewayConfig config = GatewayConfig.of(m);
        assertTrue(config.routeFor("/a").policy() instanceof Policy.SlidingWindowLog);
        assertTrue(config.routeFor("/b").policy() instanceof Policy.SlidingWindowCounter);
        assertFalse(config.routeFor("/a").stripPrefix());
    }

    @Test
    void rejectsBadSettingsWithAClearMessage() {
        assertError("No routes configured", Map.of());

        Map<String, String> badAlgorithm = base();
        badAlgorithm.put("route.api.algorithm", "leaky_bucket");
        assertError("is not one of", badAlgorithm);

        Map<String, String> badUpstream = base();
        badUpstream.put("route.api.upstream", "ftp://x");
        assertError("http or https", badUpstream);

        Map<String, String> badNumber = base();
        badNumber.put("route.api.limit", "ten");
        assertError("whole number", badNumber);

        Map<String, String> missing = base();
        missing.remove("route.api.path");
        assertError("Missing setting route.api.path", missing);

        Map<String, String> badName = base();
        badName.put("routes", "my route");
        assertError("may only use", badName);
    }

    private static void assertError(String expected, Map<String, String> values) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> GatewayConfig.of(values));
        assertTrue(e.getMessage().contains(expected), "message was: " + e.getMessage());
    }
}
