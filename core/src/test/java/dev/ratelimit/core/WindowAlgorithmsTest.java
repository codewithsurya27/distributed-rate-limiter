package dev.ratelimit.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Fixed window, sliding window log and sliding window counter, on a manual clock that starts on a window edge. */
class WindowAlgorithmsTest {

    private static final Duration ONE_SECOND = Duration.ofSeconds(1);

    private ManualTimeSource clock;
    private InMemoryRateLimiter limiter;

    @BeforeEach
    void setUp() {
        clock = new ManualTimeSource();
        limiter = new InMemoryRateLimiter(clock);
    }

    // ---- fixed window ----

    @Test
    void fixedWindowAllowsTheLimitThenWaitsForTheNextWindow() {
        Policy policy = new Policy.FixedWindow(3, ONE_SECOND);
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
        clock.advance(250);
        Decision denied = limiter.tryAcquire("c", policy);
        assertFalse(denied.allowed());
        assertEquals(750, denied.retryAfterMillis(), "until the window ends");
        clock.advance(750);
        Decision fresh = limiter.tryAcquire("c", policy);
        assertTrue(fresh.allowed());
        assertEquals(2, fresh.remaining());
    }

    @Test
    void fixedWindowAllowsDoubleTheLimitAcrossABoundary() {
        // The known weakness of fixed windows, kept as a test so the trade-off stays documented.
        Policy policy = new Policy.FixedWindow(3, ONE_SECOND);
        clock.advance(999);
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
        clock.advance(1);
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
    }

    // ---- sliding window log ----

    @Test
    void slidingLogIsExact() {
        Policy policy = new Policy.SlidingWindowLog(3, ONE_SECOND);
        assertTrue(limiter.tryAcquire("c", policy).allowed()); // t=0
        clock.advance(100);
        assertTrue(limiter.tryAcquire("c", policy).allowed()); // t=100
        clock.advance(100);
        assertTrue(limiter.tryAcquire("c", policy).allowed()); // t=200
        clock.advance(100);
        Decision denied = limiter.tryAcquire("c", policy); // t=300
        assertFalse(denied.allowed());
        assertEquals(700, denied.retryAfterMillis(), "the request at t=0 leaves the window at t=1000");

        clock.set(ManualTimeSource.START + 1000);
        assertTrue(limiter.tryAcquire("c", policy).allowed(), "t=0 has left the window");
        Decision next = limiter.tryAcquire("c", policy);
        assertFalse(next.allowed());
        assertEquals(100, next.retryAfterMillis(), "next to leave is the request at t=100");
    }

    @Test
    void slidingLogHasNoBoundaryBurst() {
        Policy policy = new Policy.SlidingWindowLog(3, ONE_SECOND);
        clock.advance(999);
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
        clock.advance(1);
        assertFalse(limiter.tryAcquire("c", policy).allowed());
    }

    @Test
    void slidingLogWeightedRequestWaitsForEnoughEntries() {
        Policy policy = new Policy.SlidingWindowLog(3, ONE_SECOND);
        assertTrue(limiter.tryAcquire("c", policy).allowed()); // t=0
        clock.advance(100);
        assertTrue(limiter.tryAcquire("c", policy).allowed()); // t=100
        clock.advance(100);
        Decision denied = limiter.tryAcquire("c", policy, 3); // t=200, needs all 3 slots free
        assertFalse(denied.allowed());
        assertEquals(900, denied.retryAfterMillis(), "both earlier requests must leave; the later one at t=1100");
        assertEquals(1, denied.remaining());
    }

    // ---- sliding window counter ----

    @Test
    void slidingCounterAllowsTheLimitInTheFirstWindow() {
        Policy policy = new Policy.SlidingWindowCounter(10, ONE_SECOND);
        for (int i = 0; i < 10; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
        Decision denied = limiter.tryAcquire("c", policy);
        assertFalse(denied.allowed());
        // Next window, the previous 10 count at weight (1000 - e) / 1000; one request fits once that is <= 9.
        assertEquals(1100, denied.retryAfterMillis());

        clock.advance(1099);
        assertFalse(limiter.tryAcquire("c", policy).allowed(), "estimate 9.01 + 1 is over 10");
        clock.advance(1);
        assertTrue(limiter.tryAcquire("c", policy).allowed(), "estimate 9 + 1 fits");
    }

    @Test
    void slidingCounterWeightsThePreviousWindow() {
        Policy policy = new Policy.SlidingWindowCounter(10, ONE_SECOND);
        for (int i = 0; i < 10; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
        clock.advance(1500); // halfway into the next window: previous 10 count as 5
        for (int i = 0; i < 5; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
        Decision denied = limiter.tryAcquire("c", policy);
        assertFalse(denied.allowed());
        assertEquals(100, denied.retryAfterMillis(), "at 60% through, the previous window counts as 4");
        clock.advance(100);
        assertTrue(limiter.tryAcquire("c", policy).allowed());
    }

    @Test
    void slidingCounterForgetsWindowsOlderThanThePreviousOne() {
        Policy policy = new Policy.SlidingWindowCounter(10, ONE_SECOND);
        for (int i = 0; i < 10; i++) assertTrue(limiter.tryAcquire("c", policy).allowed());
        clock.advance(2000);
        Decision d = limiter.tryAcquire("c", policy);
        assertTrue(d.allowed());
        assertEquals(9, d.remaining());
    }

    @Test
    void slidingCounterRetryFormulaMatchesSimulation() {
        // Check the closed-form retry against stepping the clock 1 ms at a time, for a range of states.
        Policy.SlidingWindowCounter policy = new Policy.SlidingWindowCounter(7, Duration.ofMillis(200));
        for (int used = 1; used <= 7; used++) {
            for (int offset = 0; offset < 200; offset += 37) {
                ManualTimeSource t = new ManualTimeSource();
                InMemoryRateLimiter l = new InMemoryRateLimiter(t);
                for (int i = 0; i < 7; i++) assertTrue(l.tryAcquire("k", policy).allowed()); // previous window full
                t.advance(200 + offset);
                for (int i = 0; i < used; i++) l.tryAcquire("k", policy);
                Decision denied = l.tryAcquire("k", policy);
                if (denied.allowed()) continue;
                long waited = 0;
                while (!l.tryAcquire("k", policy).allowed()) {
                    t.advance(1);
                    waited++;
                }
                assertEquals(denied.retryAfterMillis(), waited, "used=" + used + " offset=" + offset);
            }
        }
    }
}
