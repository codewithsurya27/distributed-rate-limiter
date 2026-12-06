package dev.ratelimit.core;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A limiter that keeps state in this process. Used for tests, single-instance setups, and as the local fallback
 * when Redis is unavailable.
 *
 * <p>Each algorithm follows the Redis Lua script of the same name step for step, including when state expires, so
 * both give the same answers for the same sequence of requests.
 */
public final class InMemoryRateLimiter implements RateLimiter {

    /** Tolerance for floating-point token arithmetic, matching the Lua scripts. */
    static final double EPSILON = 1e-9;
    private static final int SWEEP_EVERY = 4096;

    private final TimeSource time;
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicLong calls = new AtomicLong();

    public InMemoryRateLimiter() {
        this(TimeSource.system());
    }

    public InMemoryRateLimiter(TimeSource time) {
        this.time = time;
    }

    /** One key's state. Guarded by its own monitor, so different keys never contend. */
    private static final class Entry {
        Object state;
        long expiresAt; // 0 = no expiry set yet
        boolean removed;
    }

    @Override
    public Decision tryAcquire(String key, Policy policy, long permits) {
        RateLimiter.validate(key, policy, permits);
        String fullKey = policy.algorithm() + ":" + key;
        Decision decision;
        while (true) {
            Entry entry = entries.computeIfAbsent(fullKey, k -> new Entry());
            synchronized (entry) {
                if (entry.removed) continue; // lost a race with the sweeper; take the fresh entry
                long now = time.currentTimeMillis();
                if (entry.expiresAt != 0 && now >= entry.expiresAt) {
                    entry.state = null; // behaves like a Redis key whose TTL ran out
                    entry.expiresAt = 0;
                }
                decision = switch (policy) {
                    case Policy.TokenBucket p -> tokenBucket(entry, p, permits, now);
                    case Policy.FixedWindow p -> fixedWindow(entry, p, permits, now);
                    case Policy.SlidingWindowLog p -> slidingLog(entry, p, permits, now);
                    case Policy.SlidingWindowCounter p -> slidingCounter(entry, p, permits, now);
                };
                break;
            }
        }
        if (calls.incrementAndGet() % SWEEP_EVERY == 0) sweep();
        return decision;
    }

    /** Number of keys currently held. Expired keys are dropped periodically. */
    public int size() {
        return entries.size();
    }

    /** Drops keys whose state has expired, so memory stays bounded by the number of active keys. */
    public void sweep() {
        long now = time.currentTimeMillis();
        Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> item = it.next();
            Entry entry = item.getValue();
            synchronized (entry) {
                if (entry.expiresAt != 0 && now >= entry.expiresAt) {
                    entry.removed = true;
                    entries.remove(item.getKey(), entry);
                }
            }
        }
    }

    // ---- Token bucket (token_bucket.lua) ----

    private static final class Bucket {
        double tokens;
        long ts;
    }

    private static Decision tokenBucket(Entry e, Policy.TokenBucket p, long permits, long now) {
        double capacity = p.capacity();
        double rate = p.refillPerMilli();
        Bucket b = e.state instanceof Bucket existing ? existing : null;
        if (b == null) {
            b = new Bucket();
            b.tokens = capacity;
            b.ts = now;
        }
        if (now > b.ts) {
            b.tokens = Math.min(capacity, b.tokens + (now - b.ts) * rate);
            b.ts = now;
        }
        boolean allowed = b.tokens + EPSILON >= permits;
        long retry = 0;
        if (allowed) {
            b.tokens = Math.max(0, b.tokens - permits);
        } else {
            retry = (long) Math.ceil((permits - b.tokens) / rate);
        }
        long reset = (long) Math.ceil((capacity - b.tokens) / rate);
        e.state = b;
        e.expiresAt = now + reset + 1000;
        return new Decision(allowed, p.capacity(), (long) Math.floor(b.tokens + EPSILON), retry, reset);
    }

    // ---- Fixed window (fixed_window.lua) ----

    private static final class Window {
        long index;
        long count;
    }

    private static Decision fixedWindow(Entry e, Policy.FixedWindow p, long permits, long now) {
        long size = p.windowMillis();
        long index = Math.floorDiv(now, size);
        Window w = e.state instanceof Window existing ? existing : null;
        long count = (w != null && w.index == index) ? w.count : 0;
        long resetAfter = (index + 1) * size - now;
        boolean allowed = count + permits <= p.limit();
        if (allowed) {
            count += permits;
            if (w == null) w = new Window();
            w.index = index;
            w.count = count;
            e.state = w;
            e.expiresAt = now + resetAfter;
        }
        return new Decision(allowed, p.limit(), p.limit() - count, allowed ? 0 : resetAfter, resetAfter);
    }

    // ---- Sliding window log (sliding_window_log.lua) ----

    private static Decision slidingLog(Entry e, Policy.SlidingWindowLog p, long permits, long now) {
        long size = p.windowMillis();
        @SuppressWarnings("unchecked")
        ArrayDeque<Long> log = e.state instanceof ArrayDeque<?> existing ? (ArrayDeque<Long>) existing : new ArrayDeque<>();
        long cutoff = now - size;
        while (!log.isEmpty() && log.peekFirst() <= cutoff) log.pollFirst();
        long count = log.size();
        boolean allowed = count + permits <= p.limit();
        long retry = 0;
        if (allowed) {
            for (long i = 0; i < permits; i++) log.addLast(now);
            count += permits;
            e.state = log;
            e.expiresAt = now + size;
        } else {
            // The oldest (count + permits - limit) entries must age out first.
            long index = count + permits - p.limit() - 1;
            long ts = 0;
            Iterator<Long> it = log.iterator();
            for (long i = 0; i <= index; i++) ts = it.next();
            retry = ts + size - now;
            e.state = log;
        }
        long reset = log.isEmpty() ? 0 : log.peekLast() + size - now;
        return new Decision(allowed, p.limit(), p.limit() - count, retry, reset);
    }

    // ---- Sliding window counter (sliding_window_counter.lua) ----

    private static final class Counter {
        long index;
        long current;
        long previous;
    }

    private static Decision slidingCounter(Entry e, Policy.SlidingWindowCounter p, long permits, long now) {
        long size = p.windowMillis();
        long limit = p.limit();
        long index = Math.floorDiv(now, size);
        Counter c = e.state instanceof Counter existing ? existing : null;
        long current = 0;
        long previous = 0;
        if (c != null) {
            if (c.index == index) {
                current = c.current;
                previous = c.previous;
            } else if (c.index == index - 1) {
                previous = c.current;
            }
        }
        long elapsed = now - index * size;
        double weight = (double) (size - elapsed) / size;
        double estimate = previous * weight + current;
        boolean allowed = estimate + permits <= limit + EPSILON;
        long retry = 0;
        if (allowed) {
            current += permits;
            estimate += permits;
            if (c == null) c = new Counter();
            c.index = index;
            c.current = current;
            c.previous = previous;
            e.state = c;
            e.expiresAt = (index + 2) * size;
        } else {
            retry = slidingCounterRetry(size, elapsed, limit, permits, current, previous);
        }
        long reset = current > 0 ? (size - elapsed) + size : previous > 0 ? size - elapsed : 0;
        long remaining = (long) Math.floor(limit - estimate + EPSILON);
        return new Decision(allowed, limit, remaining, retry, reset);
    }

    /** Time until {@code permits} fit under the weighted estimate. Same formula as the Lua script. */
    static long slidingCounterRetry(long size, long elapsed, long limit, long permits, long current, long previous) {
        long available = limit - current - permits;
        double wait;
        if (available >= 0 && previous > 0) {
            // Still in this window: wait until the previous window's weight drops far enough.
            wait = (size - elapsed) - (double) available * size / previous;
        } else {
            // This window alone is over the limit: wait for the next one, then for its weight to drop.
            wait = (size - elapsed) + Math.max(0, size - (double) (limit - permits) * size / current);
        }
        return Math.max(1, (long) Math.ceil(wait));
    }
}
