package dev.ratelimit.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TokenBucketTest {

    private final Policy.TokenBucket fivePerBurstOnePerSecond = new Policy.TokenBucket(5, 1.0);
    private ManualTimeSource clock;
    private InMemoryRateLimiter limiter;

    @BeforeEach
    void setUp() {
        clock = new ManualTimeSource();
        limiter = new InMemoryRateLimiter(clock);
    }

    @Test
    void allowsABurstUpToCapacityThenDenies() {
        for (int expectedRemaining = 4; expectedRemaining >= 0; expectedRemaining--) {
            Decision d = limiter.tryAcquire("client", fivePerBurstOnePerSecond);
            assertTrue(d.allowed());
            assertEquals(expectedRemaining, d.remaining());
            assertEquals(5, d.limit());
        }
        Decision denied = limiter.tryAcquire("client", fivePerBurstOnePerSecond);
        assertFalse(denied.allowed());
        assertEquals(0, denied.remaining());
        assertEquals(1000, denied.retryAfterMillis(), "one token refills in one second");
        assertEquals(1, denied.retryAfterSeconds());
    }

    @Test
    void refillsContinuously() {
        drain("client", 5);
        clock.advance(1000);
        assertTrue(limiter.tryAcquire("client", fivePerBurstOnePerSecond).allowed());
        assertFalse(limiter.tryAcquire("client", fivePerBurstOnePerSecond).allowed());

        clock.advance(2500); // 2.5 tokens
        assertTrue(limiter.tryAcquire("client", fivePerBurstOnePerSecond).allowed());
        assertTrue(limiter.tryAcquire("client", fivePerBurstOnePerSecond).allowed());
        Decision denied = limiter.tryAcquire("client", fivePerBurstOnePerSecond);
        assertFalse(denied.allowed());
        assertEquals(500, denied.retryAfterMillis(), "half a token left, so half a second to wait");
    }

    @Test
    void neverHoldsMoreThanCapacity() {
        drain("client", 5);
        clock.advance(3_600_000);
        Decision d = limiter.tryAcquire("client", fivePerBurstOnePerSecond);
        assertEquals(4, d.remaining());
    }

    @Test
    void weightedRequestsTakeSeveralTokens() {
        Decision first = limiter.tryAcquire("client", fivePerBurstOnePerSecond, 3);
        assertTrue(first.allowed());
        assertEquals(2, first.remaining());
        Decision second = limiter.tryAcquire("client", fivePerBurstOnePerSecond, 3);
        assertFalse(second.allowed());
        assertEquals(1000, second.retryAfterMillis(), "needs one more token");
        assertEquals(2, second.remaining(), "a denied request takes nothing");
    }

    @Test
    void reportsTimeUntilFull() {
        drain("client", 5);
        Decision d = limiter.tryAcquire("client", fivePerBurstOnePerSecond);
        assertEquals(5000, d.resetAfterMillis());
        assertEquals(5, d.resetAfterSeconds());
    }

    @Test
    void keysAreIndependent() {
        drain("alice", 5);
        assertFalse(limiter.tryAcquire("alice", fivePerBurstOnePerSecond).allowed());
        assertTrue(limiter.tryAcquire("bob", fivePerBurstOnePerSecond).allowed());
    }

    @Test
    void rejectsMorePermitsThanCapacity() {
        assertThrows(IllegalArgumentException.class, () -> limiter.tryAcquire("client", fivePerBurstOnePerSecond, 6));
    }

    @Test
    void fractionalRatesWork() {
        Policy.TokenBucket slow = new Policy.TokenBucket(1, 0.1); // one token every 10 s
        assertTrue(limiter.tryAcquire("client", slow).allowed());
        Decision denied = limiter.tryAcquire("client", slow);
        assertEquals(10_000, denied.retryAfterMillis());
        clock.advance(10_000);
        assertTrue(limiter.tryAcquire("client", slow).allowed());
    }

    private void drain(String key, int times) {
        for (int i = 0; i < times; i++) assertTrue(limiter.tryAcquire(key, fivePerBurstOnePerSecond).allowed());
    }
}
