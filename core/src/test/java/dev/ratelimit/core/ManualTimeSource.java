package dev.ratelimit.core;

import java.util.concurrent.atomic.AtomicLong;

/** A clock that only moves when the test says so. */
final class ManualTimeSource implements TimeSource {

    /** Aligned to whole seconds, minutes and hours, so window boundaries are easy to reason about. */
    static final long START = 1_800_000_000_000L;

    private final AtomicLong now = new AtomicLong(START);

    @Override
    public long currentTimeMillis() {
        return now.get();
    }

    void advance(long millis) {
        now.addAndGet(millis);
    }

    void set(long millis) {
        now.set(millis);
    }
}
