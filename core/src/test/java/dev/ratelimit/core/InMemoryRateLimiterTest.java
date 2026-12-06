package dev.ratelimit.core;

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

class InMemoryRateLimiterTest {

    private static final List<Policy> ALL_POLICIES = List.of(
            new Policy.TokenBucket(100, 0.001),
            new Policy.FixedWindow(100, Duration.ofHours(1)),
            new Policy.SlidingWindowLog(100, Duration.ofHours(1)),
            new Policy.SlidingWindowCounter(100, Duration.ofHours(1)));

    @Test
    void neverOvershootsUnderConcurrency() throws Exception {
        for (Policy policy : ALL_POLICIES) {
            InMemoryRateLimiter limiter = new InMemoryRateLimiter(new ManualTimeSource());
            LongAdder allowed = new LongAdder();
            List<Future<?>> calls = new ArrayList<>();
            try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
                for (int i = 0; i < 2000; i++) {
                    calls.add(pool.submit(() -> {
                        if (limiter.tryAcquire("shared", policy).allowed()) allowed.increment();
                    }));
                }
            }
            for (Future<?> call : calls) call.get(); // surfaces any exception thrown inside a worker
            assertEquals(100, allowed.sum(), policy.algorithm() + " allowed the wrong number of requests");
        }
    }

    @Test
    void expiredKeysAreDropped() {
        ManualTimeSource clock = new ManualTimeSource();
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(clock);
        Policy policy = new Policy.FixedWindow(5, Duration.ofSeconds(1));
        for (int i = 0; i < 1000; i++) limiter.tryAcquire("client-" + i, policy);
        assertEquals(1000, limiter.size());
        clock.advance(1000);
        limiter.sweep();
        assertEquals(0, limiter.size());
    }

    @Test
    void stateResetsAfterExpiryLikeARedisTtl() {
        ManualTimeSource clock = new ManualTimeSource();
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(clock);
        Policy policy = new Policy.TokenBucket(2, 1);
        limiter.tryAcquire("c", policy);
        limiter.tryAcquire("c", policy);
        assertFalse(limiter.tryAcquire("c", policy).allowed());
        clock.advance(10_000);
        Decision d = limiter.tryAcquire("c", policy);
        assertTrue(d.allowed());
        assertEquals(1, d.remaining());
    }

    @Test
    void samePolicyKeyUnderDifferentAlgorithmsIsSeparate() {
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(new ManualTimeSource());
        Policy fixed = new Policy.FixedWindow(1, Duration.ofHours(1));
        Policy log = new Policy.SlidingWindowLog(1, Duration.ofHours(1));
        assertTrue(limiter.tryAcquire("c", fixed).allowed());
        assertTrue(limiter.tryAcquire("c", log).allowed());
    }

    @Test
    void rejectsBadArguments() {
        InMemoryRateLimiter limiter = new InMemoryRateLimiter();
        Policy policy = new Policy.FixedWindow(5, Duration.ofSeconds(1));
        assertThrows(IllegalArgumentException.class, () -> limiter.tryAcquire(" ", policy));
        assertThrows(IllegalArgumentException.class, () -> limiter.tryAcquire("c", policy, 0));
        assertThrows(NullPointerException.class, () -> limiter.tryAcquire("c", null));
    }
}
