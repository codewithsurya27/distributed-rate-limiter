package dev.ratelimit.core;

import java.time.Duration;

/**
 * How many requests a key may make, and over what time. Each policy is one algorithm with its parameters.
 *
 * <p>Policies are immutable values, so one limiter can serve many routes with different limits.
 */
public sealed interface Policy
        permits Policy.TokenBucket, Policy.FixedWindow, Policy.SlidingWindowLog, Policy.SlidingWindowCounter {

    /** The most permits a key can use in one burst. A single request can never ask for more. */
    long limit();

    /** Short, stable name, used in storage keys and metrics. */
    String algorithm();

    /**
     * The same policy with its limit and rate multiplied by {@code factor} (at least 1 permit).
     * Used for per-instance limits when the shared store is down: with 4 instances, each gets a quarter.
     */
    Policy scaled(double factor);

    /**
     * Holds up to {@code capacity} tokens and refills continuously at {@code refillPerSecond}.
     * Allows short bursts up to the capacity, then a steady rate. Constant memory per key.
     */
    record TokenBucket(long capacity, double refillPerSecond) implements Policy {
        public TokenBucket {
            if (capacity < 1) throw new IllegalArgumentException("capacity must be at least 1");
            if (!(refillPerSecond > 0) || Double.isInfinite(refillPerSecond)) {
                throw new IllegalArgumentException("refillPerSecond must be a positive number");
            }
        }

        @Override
        public long limit() {
            return capacity;
        }

        @Override
        public String algorithm() {
            return "tb";
        }

        @Override
        public Policy scaled(double factor) {
            checkFactor(factor);
            return new TokenBucket(Math.max(1, (long) Math.floor(capacity * factor)), refillPerSecond * factor);
        }

        /** Tokens added per millisecond. */
        public double refillPerMilli() {
            return refillPerSecond / 1000.0;
        }
    }

    /**
     * Counts requests in fixed, clock-aligned windows. Cheapest option, but allows up to twice the limit
     * across a window boundary.
     */
    record FixedWindow(long limit, Duration window) implements Policy {
        public FixedWindow {
            checkWindow(limit, window);
        }

        @Override
        public String algorithm() {
            return "fw";
        }

        @Override
        public Policy scaled(double factor) {
            checkFactor(factor);
            return new FixedWindow(Math.max(1, (long) Math.floor(limit * factor)), window);
        }

        public long windowMillis() {
            return window.toMillis();
        }
    }

    /**
     * Keeps a timestamp for every request in the last window. Exact, but memory grows with the limit.
     */
    record SlidingWindowLog(long limit, Duration window) implements Policy {
        public SlidingWindowLog {
            checkWindow(limit, window);
        }

        @Override
        public String algorithm() {
            return "swl";
        }

        @Override
        public Policy scaled(double factor) {
            checkFactor(factor);
            return new SlidingWindowLog(Math.max(1, (long) Math.floor(limit * factor)), window);
        }

        public long windowMillis() {
            return window.toMillis();
        }
    }

    /**
     * Estimates a sliding window from the current and previous fixed windows, weighting the previous one by how
     * much of it still overlaps. Close to exact with constant memory.
     */
    record SlidingWindowCounter(long limit, Duration window) implements Policy {
        public SlidingWindowCounter {
            checkWindow(limit, window);
        }

        @Override
        public String algorithm() {
            return "swc";
        }

        @Override
        public Policy scaled(double factor) {
            checkFactor(factor);
            return new SlidingWindowCounter(Math.max(1, (long) Math.floor(limit * factor)), window);
        }

        public long windowMillis() {
            return window.toMillis();
        }
    }

    private static void checkWindow(long limit, Duration window) {
        if (limit < 1) throw new IllegalArgumentException("limit must be at least 1");
        if (window == null || window.toMillis() < 1) {
            throw new IllegalArgumentException("window must be at least 1 millisecond");
        }
    }

    private static void checkFactor(double factor) {
        if (!(factor > 0) || factor > 1) throw new IllegalArgumentException("factor must be in (0, 1]");
    }
}
