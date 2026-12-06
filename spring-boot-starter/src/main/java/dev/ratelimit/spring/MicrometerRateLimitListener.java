package dev.ratelimit.spring;

import dev.ratelimit.core.RateLimiter;
import dev.ratelimit.core.resilience.ResilientRateLimiter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.MeterBinder;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Publishes rate-limit metrics to Micrometer, so they appear in Actuator and Prometheus:
 * <ul>
 *   <li>{@code ratelimit.requests} (counter, tags {@code limit} and {@code outcome})</li>
 *   <li>{@code ratelimit.decision} (timer, tag {@code limit}): time taken by the limiter</li>
 *   <li>{@code ratelimit.degraded.decisions}, {@code ratelimit.redis.errors} (counters) and
 *       {@code ratelimit.breaker.state} (gauge: 0 closed, 1 half-open, 2 open), when Redis-backed</li>
 * </ul>
 * Spring Boot binds this to the application's meter registry because it is a {@link MeterBinder}.
 */
public class MicrometerRateLimitListener implements RateLimitListener, MeterBinder {

    private final RateLimiter limiter;
    private volatile MeterRegistry registry;
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();
    private final Map<String, Timer> timers = new ConcurrentHashMap<>();

    public MicrometerRateLimitListener(RateLimiter limiter) {
        this.limiter = limiter;
    }

    @Override
    public void bindTo(MeterRegistry meterRegistry) {
        this.registry = meterRegistry;
        if (limiter instanceof ResilientRateLimiter resilient) {
            FunctionCounter.builder("ratelimit.degraded.decisions", resilient, ResilientRateLimiter::degradedDecisions)
                    .description("Decisions made without Redis (breaker open or Redis error)")
                    .register(meterRegistry);
            FunctionCounter.builder("ratelimit.redis.errors", resilient, ResilientRateLimiter::sharedErrors)
                    .description("Redis calls that failed")
                    .register(meterRegistry);
            Gauge.builder("ratelimit.breaker.state", resilient, r -> switch (r.breaker().state()) {
                        case CLOSED -> 0;
                        case HALF_OPEN -> 1;
                        case OPEN -> 2;
                    })
                    .description("Circuit breaker in front of Redis: 0 closed, 1 half-open, 2 open")
                    .register(meterRegistry);
        }
    }

    @Override
    public void onDecision(String limitName, Outcome outcome, long nanos) {
        MeterRegistry meters = registry;
        if (meters == null) return;
        String outcomeTag = outcome.name().toLowerCase();
        counters.computeIfAbsent(limitName + '\u0000' + outcomeTag, k -> Counter.builder("ratelimit.requests")
                .description("Rate-limited requests by limit and outcome")
                .tag("limit", limitName)
                .tag("outcome", outcomeTag)
                .register(meters)).increment();
        if (outcome != Outcome.UNAUTHORIZED) {
            timers.computeIfAbsent(limitName, k -> Timer.builder("ratelimit.decision")
                    .description("Time taken to decide whether a request may go ahead")
                    .tag("limit", limitName)
                    .register(meters)).record(nanos, TimeUnit.NANOSECONDS);
        }
    }
}
