package dev.ratelimit.core.redis;

import dev.ratelimit.core.Decision;
import dev.ratelimit.core.Policy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.LongAdder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedisRateLimiterTest {

    private static final Duration HOUR = Duration.ofHours(1);

    private RedisClient client;
    private String prefix;
    private RedisRateLimiter limiter;

    @BeforeEach
    void setUp() {
        client = RedisTestSupport.connect();
        prefix = RedisTestSupport.uniquePrefix();
        limiter = new RedisRateLimiter(client, prefix);
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            RedisTestSupport.deleteKeys(client, prefix);
            client.close();
        }
    }

    @Test
    void tokenBucketAllowsTheBurstThenDenies() {
        Policy policy = new Policy.TokenBucket(5, 0.001);
        for (int remaining = 4; remaining >= 0; remaining--) {
            Decision d = limiter.tryAcquire("c", policy);
            assertTrue(d.allowed());
            assertEquals(remaining, d.remaining());
        }
        Decision denied = limiter.tryAcquire("c", policy);
        assertFalse(denied.allowed());
        assertTrue(denied.retryAfterMillis() > 0);
    }

    @Test
    void tokenBucketRefillsUsingRedisTime() throws InterruptedException {
        Policy policy = new Policy.TokenBucket(2, 20); // one token every 50 ms
        assertTrue(limiter.tryAcquire("c", policy).allowed());
        assertTrue(limiter.tryAcquire("c", policy).allowed());
        Decision denied = limiter.tryAcquire("c", policy);
        assertFalse(denied.allowed());
        assertTrue(denied.retryAfterMillis() <= 50, "retry was " + denied.retryAfterMillis());
        Thread.sleep(denied.retryAfterMillis() + 20);
        assertTrue(limiter.tryAcquire("c", policy).allowed());
    }

    @Test
    void fixedWindowCountsPerWindow() {
        Policy policy = new Policy.FixedWindow(3, HOUR);
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
        Decision denied = limiter.tryAcquire("c", policy);
        assertFalse(denied.allowed());
        assertEquals(0, denied.remaining());
        assertTrue(denied.retryAfterMillis() <= HOUR.toMillis());
    }

    @Test
    void slidingLogFreesSlotsAsTheyAge() throws InterruptedException {
        Policy policy = new Policy.SlidingWindowLog(3, Duration.ofMillis(300));
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
        Decision denied = limiter.tryAcquire("c", policy);
        assertFalse(denied.allowed());
        assertTrue(denied.retryAfterMillis() > 0 && denied.retryAfterMillis() <= 300, "retry was " + denied.retryAfterMillis());
        Thread.sleep(denied.retryAfterMillis() + 20);
        assertTrue(limiter.tryAcquire("c", policy).allowed());
    }

    @Test
    void slidingCounterDeniesOverTheLimit() {
        Policy policy = new Policy.SlidingWindowCounter(3, HOUR);
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
        assertFalse(limiter.tryAcquire("c", policy).allowed());
    }

    @Test
    void weightedRequestsWorkForEveryAlgorithm() {
        for (Policy policy : allPoliciesWithLimit(10)) {
            String key = "weighted-" + policy.algorithm();
            Decision first = limiter.tryAcquire(key, policy, 7);
            assertTrue(first.allowed(), policy.algorithm());
            assertEquals(3, first.remaining(), policy.algorithm());
            assertFalse(limiter.tryAcquire(key, policy, 4).allowed(), policy.algorithm());
            assertTrue(limiter.tryAcquire(key, policy, 3).allowed(), policy.algorithm());
        }
    }

    /** The core claim: two gateway instances hammering one key never allow more than the limit. */
    @Test
    void twoInstancesShareOneExactLimit() throws Exception {
        RedisClient secondInstance = new RedisClient(RedisTestSupport.config());
        RedisRateLimiter[] instances = {limiter, new RedisRateLimiter(secondInstance, prefix)};
        try {
            for (Policy policy : allPoliciesWithLimit(100)) {
                LongAdder allowed = new LongAdder();
                List<Future<?>> calls = new ArrayList<>();
                try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    for (int i = 0; i < 1000; i++) {
                        RedisRateLimiter instance = instances[i % 2];
                        calls.add(pool.submit(() -> {
                            if (instance.tryAcquire("shared", policy).allowed()) allowed.increment();
                        }));
                    }
                }
                for (Future<?> call : calls) call.get(); // surfaces any exception thrown inside a worker
                assertEquals(100, allowed.sum(), policy.algorithm() + " allowed the wrong number");
            }
        } finally {
            secondInstance.close();
        }
    }

    @Test
    void recoversWhenRedisForgetsTheScripts() {
        Policy policy = new Policy.FixedWindow(5, HOUR);
        assertTrue(limiter.tryAcquire("c", policy).allowed());
        client.execute("SCRIPT", "FLUSH"); // what happens after a Redis restart or failover
        Decision d = limiter.tryAcquire("c", policy);
        assertTrue(d.allowed());
        assertEquals(3, d.remaining(), "state survived; only the cached script was lost");
    }

    @Test
    void everyKeyGetsATimeToLive() {
        for (Policy policy : allPoliciesWithLimit(5)) {
            limiter.tryAcquire("ttl", policy);
            Object ttl = client.execute("PTTL", limiter.redisKey("ttl", policy));
            assertTrue(ttl instanceof Long millis && millis > 0, policy.algorithm() + " key has no TTL: " + ttl);
        }
    }

    @Test
    void validatesBeforeCallingRedis() {
        assertThrows(IllegalArgumentException.class,
                () -> limiter.tryAcquire("c", new Policy.FixedWindow(5, HOUR), 6));
    }

    private static List<Policy> allPoliciesWithLimit(long limit) {
        return List.of(
                new Policy.TokenBucket(limit, 0.0001),
                new Policy.FixedWindow(limit, HOUR),
                new Policy.SlidingWindowLog(limit, HOUR),
                new Policy.SlidingWindowCounter(limit, HOUR));
    }
}
