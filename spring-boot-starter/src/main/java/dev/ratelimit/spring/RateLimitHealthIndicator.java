package dev.ratelimit.spring;

import dev.ratelimit.core.RateLimiter;
import dev.ratelimit.core.redis.RedisClient;
import dev.ratelimit.core.resilience.CircuitBreaker;
import dev.ratelimit.core.resilience.ResilientRateLimiter;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;

/**
 * Reports the limiter at {@code /actuator/health/rateLimit}.
 *
 * <ul>
 *   <li>UP: Redis answers and the circuit breaker is closed.</li>
 *   <li>DEGRADED: Redis is unavailable, but requests are still served (fail-open or local fallback).</li>
 *   <li>DOWN: Redis is unavailable and the limiter fails closed, so limited endpoints are refusing requests.</li>
 * </ul>
 */
public class RateLimitHealthIndicator implements HealthIndicator {

    public static final Status DEGRADED = new Status("DEGRADED", "Serving without the shared limiter");

    private final RateLimiter limiter;
    private final RedisClient redis;

    /** @param redis null for the in-memory backend */
    public RateLimitHealthIndicator(RateLimiter limiter, RedisClient redis) {
        this.limiter = limiter;
        this.redis = redis;
    }

    @Override
    public Health health() {
        if (redis == null) {
            return Health.up().withDetail("backend", "in-memory").build();
        }
        boolean redisUp = redis.ping();
        Health.Builder health;
        if (limiter instanceof ResilientRateLimiter resilient) {
            CircuitBreaker.State breaker = resilient.breaker().state();
            if (redisUp && breaker == CircuitBreaker.State.CLOSED) {
                health = Health.up();
            } else if (resilient.mode() == ResilientRateLimiter.FailureMode.FAIL_CLOSED) {
                health = Health.down();
            } else {
                health = Health.status(DEGRADED);
            }
            health.withDetail("breaker", breaker.name())
                    .withDetail("failureMode", resilient.mode().name())
                    .withDetail("degradedDecisions", resilient.degradedDecisions());
        } else {
            health = redisUp ? Health.up() : Health.down();
        }
        return health.withDetail("backend", "redis")
                .withDetail("redis", redis.config().host() + ":" + redis.config().port() + (redisUp ? " up" : " down"))
                .build();
    }
}
