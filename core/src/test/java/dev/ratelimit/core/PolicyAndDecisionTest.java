package dev.ratelimit.core;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PolicyAndDecisionTest {

    @Test
    void policiesRejectInvalidLimits() {
        assertThrows(IllegalArgumentException.class, () -> new Policy.TokenBucket(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Policy.TokenBucket(5, 0));
        assertThrows(IllegalArgumentException.class, () -> new Policy.TokenBucket(5, Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> new Policy.FixedWindow(0, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new Policy.SlidingWindowLog(5, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new Policy.SlidingWindowCounter(5, null));
    }

    @Test
    void scalingDividesTheLimitButKeepsAtLeastOne() {
        assertEquals(new Policy.TokenBucket(50, 5), new Policy.TokenBucket(100, 10).scaled(0.5));
        assertEquals(new Policy.FixedWindow(25, Duration.ofSeconds(1)),
                new Policy.FixedWindow(100, Duration.ofSeconds(1)).scaled(0.25));
        assertEquals(1, new Policy.SlidingWindowLog(3, Duration.ofSeconds(1)).scaled(0.1).limit());
        assertThrows(IllegalArgumentException.class, () -> new Policy.TokenBucket(10, 1).scaled(1.5));
    }

    @Test
    void decisionRoundsSecondsUp() {
        Decision denied = new Decision(false, 10, 0, 1001, 2500);
        assertEquals(2, denied.retryAfterSeconds());
        assertEquals(3, denied.resetAfterSeconds());
    }

    @Test
    void decisionKeepsValuesInRange() {
        Decision allowed = new Decision(true, 10, 12, 500, -5);
        assertEquals(10, allowed.remaining());
        assertEquals(0, allowed.retryAfterMillis(), "an allowed request has nothing to wait for");
        assertEquals(0, allowed.resetAfterMillis());
        Decision denied = new Decision(false, 10, -1, 0, 0);
        assertEquals(0, denied.remaining());
        assertEquals(1, denied.retryAfterMillis(), "a denied request always waits at least 1 ms");
    }
}
