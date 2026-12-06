package dev.ratelimit.core.redis;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Connects tests to a real Redis at REDIS_HOST:REDIS_PORT (default localhost:6379).
 *
 * <p>If Redis is not running, the Redis tests are skipped, unless REQUIRE_REDIS=true (set in CI), in which case
 * they fail. Every test uses its own random key prefix and deletes its keys afterwards, so running the suite
 * against a shared Redis leaves nothing behind.
 */
final class RedisTestSupport {

    static final String HOST = env("REDIS_HOST", "localhost");
    static final int PORT = Integer.parseInt(env("REDIS_PORT", "6379"));

    private RedisTestSupport() {
    }

    /**
     * Default settings, except callers may wait up to 30 s for a free connection: tests fire hundreds of concurrent
     * calls, and Redis in Docker Desktop can be far slower per command than a local one.
     */
    static RedisClient.Config config() {
        return RedisClient.Config.of(HOST, PORT).withBorrowTimeout(java.time.Duration.ofSeconds(30));
    }

    static RedisClient connect() {
        RedisClient client = new RedisClient(config());
        if (!client.ping()) {
            client.close();
            String message = "Redis is not running at " + HOST + ":" + PORT;
            if (Boolean.parseBoolean(env("REQUIRE_REDIS", "false"))) fail(message);
            assumeTrue(false, message + "; start it with 'docker compose up -d redis' to run these tests");
        }
        return client;
    }

    static String uniquePrefix() {
        return "test:" + UUID.randomUUID() + ":";
    }

    /** Deletes every key under the prefix. */
    static void deleteKeys(RedisClient client, String prefix) {
        Object keys = client.execute("KEYS", prefix + "*");
        if (keys instanceof List<?> list && !list.isEmpty()) {
            String[] command = new String[list.size() + 1];
            command[0] = "DEL";
            for (int i = 0; i < list.size(); i++) command[i + 1] = (String) list.get(i);
            client.execute(command);
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
