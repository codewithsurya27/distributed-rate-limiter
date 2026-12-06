package dev.ratelimit.core.resilience;

import dev.ratelimit.core.Decision;
import dev.ratelimit.core.InMemoryRateLimiter;
import dev.ratelimit.core.Policy;
import dev.ratelimit.core.RateLimiter;
import dev.ratelimit.core.redis.RedisException;
import dev.ratelimit.core.resilience.ResilientRateLimiter.FailureMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResilienceTest {

    private static final Policy TEN_PER_HOUR = new Policy.FixedWindow(10, Duration.ofHours(1));

    private final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    private final AtomicBoolean redisDown = new AtomicBoolean(true);
    private final AtomicInteger sharedCalls = new AtomicInteger();
    private RateLimiter shared;
    private CircuitBreaker breaker;

    @BeforeEach
    void setUp() {
        InMemoryRateLimiter healthy = new InMemoryRateLimiter(now::get);
        shared = (key, policy, permits) -> {
            sharedCalls.incrementAndGet();
            if (redisDown.get()) throw new RedisException("connection refused");
            return healthy.tryAcquire(key, policy, permits);
        };
        breaker = new CircuitBreaker(3, 5_000, now::get);
    }

    // ---- circuit breaker ----

    @Test
    void breakerOpensAfterConsecutiveFailures() {
        for (int i = 0; i < 2; i++) {
            assertTrue(breaker.tryAcquirePermission());
            breaker.onFailure();
        }
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
        assertTrue(breaker.tryAcquirePermission());
        breaker.onFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());
        assertFalse(breaker.tryAcquirePermission());
        assertEquals(1, breaker.timesOpened());
    }

    @Test
    void aSuccessResetsTheFailureCount() {
        breaker.onFailure();
        breaker.onFailure();
        breaker.onSuccess();
        breaker.onFailure();
        breaker.onFailure();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
    }

    @Test
    void halfOpenLetsOneTrialThrough() {
        openBreaker();
        now.addAndGet(5_000);
        assertTrue(breaker.tryAcquirePermission(), "the trial call");
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state());
        assertFalse(breaker.tryAcquirePermission(), "other calls wait for the trial");
        breaker.onSuccess();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
    }

    @Test
    void failedTrialReopens() {
        openBreaker();
        now.addAndGet(5_000);
        assertTrue(breaker.tryAcquirePermission());
        breaker.onFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());
        assertFalse(breaker.tryAcquirePermission());
    }

    // ---- failure modes ----

    @Test
    void failOpenAllowsEverythingDuringAnOutage() {
        ResilientRateLimiter limiter = new ResilientRateLimiter(shared, breaker, FailureMode.FAIL_OPEN, null, 1.0);
        for (int i = 0; i < 50; i++) assertTrue(limiter.tryAcquire("c", TEN_PER_HOUR).allowed());
        assertEquals(50, limiter.degradedDecisions());
    }

    @Test
    void failClosedDeniesEverythingDuringAnOutage() {
        ResilientRateLimiter limiter = new ResilientRateLimiter(shared, breaker, FailureMode.FAIL_CLOSED, null, 1.0);
        Decision d = limiter.tryAcquire("c", TEN_PER_HOUR);
        assertFalse(d.allowed());
        assertEquals(1, d.retryAfterSeconds());
    }

    @Test
    void localFallbackEnforcesThisInstancesShare() {
        ResilientRateLimiter limiter = new ResilientRateLimiter(shared, breaker, FailureMode.LOCAL_FALLBACK,
                new InMemoryRateLimiter(now::get), 0.5);
        int allowed = 0;
        for (int i = 0; i < 20; i++) if (limiter.tryAcquire("c", TEN_PER_HOUR).allowed()) allowed++;
        assertEquals(5, allowed, "two instances, so each enforces half of 10");
    }

    @Test
    void openBreakerSkipsRedisEntirely() {
        ResilientRateLimiter limiter = new ResilientRateLimiter(shared, breaker, FailureMode.FAIL_OPEN, null, 1.0);
        for (int i = 0; i < 100; i++) limiter.tryAcquire("c", TEN_PER_HOUR);
        assertEquals(3, sharedCalls.get(), "only the calls before the breaker opened reached Redis");
        assertEquals(3, limiter.sharedErrors());
    }

    @Test
    void recoversWhenRedisComesBack() {
        ResilientRateLimiter limiter = new ResilientRateLimiter(shared, breaker, FailureMode.FAIL_CLOSED, null, 1.0);
        for (int i = 0; i < 3; i++) limiter.tryAcquire("c", TEN_PER_HOUR);
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());

        redisDown.set(false);
        assertFalse(limiter.tryAcquire("c", TEN_PER_HOUR).allowed(), "still open, so still failing closed");
        now.addAndGet(5_000);
        Decision d = limiter.tryAcquire("c", TEN_PER_HOUR);
        assertTrue(d.allowed(), "the trial call reached Redis");
        assertEquals(9, d.remaining());
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
    }

    @Test
    void healthyRedisIsUsedDirectly() {
        redisDown.set(false);
        ResilientRateLimiter limiter = new ResilientRateLimiter(shared, breaker, FailureMode.FAIL_OPEN, null, 1.0);
        for (int i = 0; i < 10; i++) assertTrue(limiter.tryAcquire("c", TEN_PER_HOUR).allowed());
        assertFalse(limiter.tryAcquire("c", TEN_PER_HOUR).allowed());
        assertEquals(0, limiter.degradedDecisions());
    }

    private void openBreaker() {
        for (int i = 0; i < 3; i++) {
            breaker.tryAcquirePermission();
            breaker.onFailure();
        }
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());
    }
}
