package dev.ratelimit.core.resilience;

import dev.ratelimit.core.Decision;
import dev.ratelimit.core.Policy;
import dev.ratelimit.core.RateLimiter;
import dev.ratelimit.core.redis.RedisException;

import java.util.concurrent.atomic.LongAdder;

/**
 * Wraps the shared (Redis) limiter and decides what happens when it is unavailable.
 *
 * <ul>
 *   <li>{@link FailureMode#FAIL_OPEN}: allow everything. Availability first; no protection during the outage.</li>
 *   <li>{@link FailureMode#FAIL_CLOSED}: deny everything. Protection first; the API is down during the outage.</li>
 *   <li>{@link FailureMode#LOCAL_FALLBACK}: each instance enforces its own share of the limit in memory. With N
 *       instances and a scale of 1/N, the total stays close to the configured limit.</li>
 * </ul>
 *
 * A circuit breaker sits in front of the shared limiter, so during an outage requests skip the Redis timeout.
 */
public final class ResilientRateLimiter implements RateLimiter {

    public enum FailureMode { FAIL_OPEN, FAIL_CLOSED, LOCAL_FALLBACK }

    /** How long a client is asked to wait when the limiter fails closed. */
    static final long FAIL_CLOSED_RETRY_MILLIS = 1000;

    private final RateLimiter shared;
    private final CircuitBreaker breaker;
    private final FailureMode mode;
    private final RateLimiter local;
    private final double localScale;
    private final LongAdder degradedDecisions = new LongAdder();
    private final LongAdder sharedErrors = new LongAdder();

    /**
     * @param local      used only in LOCAL_FALLBACK mode; may be null otherwise
     * @param localScale share of each policy's limit one instance enforces on its own, in (0, 1]
     */
    public ResilientRateLimiter(RateLimiter shared, CircuitBreaker breaker, FailureMode mode, RateLimiter local,
                                double localScale) {
        if (mode == FailureMode.LOCAL_FALLBACK && local == null) {
            throw new IllegalArgumentException("LOCAL_FALLBACK needs a local limiter");
        }
        if (!(localScale > 0) || localScale > 1) throw new IllegalArgumentException("localScale must be in (0, 1]");
        this.shared = shared;
        this.breaker = breaker;
        this.mode = mode;
        this.local = local;
        this.localScale = localScale;
    }

    @Override
    public Decision tryAcquire(String key, Policy policy, long permits) {
        RateLimiter.validate(key, policy, permits);
        if (breaker.tryAcquirePermission()) {
            try {
                Decision decision = shared.tryAcquire(key, policy, permits);
                breaker.onSuccess();
                return decision;
            } catch (RedisException e) {
                sharedErrors.increment();
                breaker.onFailure();
            }
        }
        degradedDecisions.increment();
        return degraded(key, policy, permits);
    }

    private Decision degraded(String key, Policy policy, long permits) {
        return switch (mode) {
            case FAIL_OPEN -> new Decision(true, policy.limit(), policy.limit() - permits, 0, 0);
            case FAIL_CLOSED -> new Decision(false, policy.limit(), 0, FAIL_CLOSED_RETRY_MILLIS, FAIL_CLOSED_RETRY_MILLIS);
            case LOCAL_FALLBACK -> {
                Policy share = localScale == 1.0 ? policy : policy.scaled(localScale);
                if (permits > share.limit()) {
                    yield new Decision(false, share.limit(), 0, FAIL_CLOSED_RETRY_MILLIS, FAIL_CLOSED_RETRY_MILLIS);
                }
                yield local.tryAcquire(key, share, permits);
            }
        };
    }

    public FailureMode mode() {
        return mode;
    }

    public CircuitBreaker breaker() {
        return breaker;
    }

    /** Decisions made without the shared limiter (breaker open or Redis error). */
    public long degradedDecisions() {
        return degradedDecisions.sum();
    }

    /** Calls to the shared limiter that failed. */
    public long sharedErrors() {
        return sharedErrors.sum();
    }
}
