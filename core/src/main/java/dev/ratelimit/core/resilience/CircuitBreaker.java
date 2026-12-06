package dev.ratelimit.core.resilience;

import dev.ratelimit.core.TimeSource;

/**
 * Stops calling a failing dependency for a while, so a Redis outage costs one fast check per request instead of a
 * full timeout per request.
 *
 * <ul>
 *   <li>CLOSED: calls go through. After {@code failureThreshold} failures in a row, it opens.</li>
 *   <li>OPEN: calls are refused for {@code openMillis}, then one trial call is let through (HALF_OPEN).</li>
 *   <li>HALF_OPEN: if the trial succeeds it closes; if it fails it opens again. Other calls are refused meanwhile.</li>
 * </ul>
 */
public final class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final int failureThreshold;
    private final long openMillis;
    private final TimeSource time;

    private State state = State.CLOSED;
    private int consecutiveFailures;
    private long openedAt;
    private boolean trialInFlight;
    private long timesOpened;

    public CircuitBreaker(int failureThreshold, long openMillis, TimeSource time) {
        if (failureThreshold < 1) throw new IllegalArgumentException("failureThreshold must be at least 1");
        if (openMillis < 1) throw new IllegalArgumentException("openMillis must be at least 1");
        this.failureThreshold = failureThreshold;
        this.openMillis = openMillis;
        this.time = time;
    }

    /** True if the caller may try the dependency now. A true answer must be followed by onSuccess or onFailure. */
    public synchronized boolean tryAcquirePermission() {
        switch (state) {
            case CLOSED:
                return true;
            case OPEN:
                if (time.currentTimeMillis() - openedAt >= openMillis) {
                    state = State.HALF_OPEN;
                    trialInFlight = true;
                    return true;
                }
                return false;
            case HALF_OPEN:
            default:
                if (!trialInFlight) {
                    trialInFlight = true;
                    return true;
                }
                return false;
        }
    }

    public synchronized void onSuccess() {
        consecutiveFailures = 0;
        trialInFlight = false;
        state = State.CLOSED;
    }

    public synchronized void onFailure() {
        trialInFlight = false;
        if (state == State.HALF_OPEN) {
            open();
            return;
        }
        consecutiveFailures++;
        if (consecutiveFailures >= failureThreshold) open();
    }

    private void open() {
        state = State.OPEN;
        openedAt = time.currentTimeMillis();
        consecutiveFailures = 0;
        timesOpened++;
    }

    public synchronized State state() {
        return state;
    }

    /** How many times the breaker has opened since start. */
    public synchronized long timesOpened() {
        return timesOpened;
    }
}
