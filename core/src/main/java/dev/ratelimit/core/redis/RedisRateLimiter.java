package dev.ratelimit.core.redis;

import dev.ratelimit.core.Decision;
import dev.ratelimit.core.Policy;
import dev.ratelimit.core.RateLimiter;

import java.math.BigDecimal;
import java.util.List;

/**
 * A limiter whose state lives in Redis, so every gateway instance enforces one shared limit.
 *
 * <p>Each check is one Lua script, which Redis runs atomically: no other command runs between reading the count
 * and updating it, so concurrent requests from many instances can never overshoot the limit. Each script touches
 * exactly one key, so it also works unchanged on Redis Cluster. The scripts read the time from the Redis server,
 * so clock differences between gateway machines don't affect the limits. Every key gets a TTL, so idle clients
 * leave nothing behind.
 */
public final class RedisRateLimiter implements RateLimiter {

    private static final String SCRIPTS = "/dev/ratelimit/core/lua/";
    private static final LuaScript TOKEN_BUCKET = LuaScript.fromResource(SCRIPTS + "token_bucket.lua");
    private static final LuaScript FIXED_WINDOW = LuaScript.fromResource(SCRIPTS + "fixed_window.lua");
    private static final LuaScript SLIDING_LOG = LuaScript.fromResource(SCRIPTS + "sliding_window_log.lua");
    private static final LuaScript SLIDING_COUNTER = LuaScript.fromResource(SCRIPTS + "sliding_window_counter.lua");

    private final RedisClient redis;
    private final String keyPrefix;

    public RedisRateLimiter(RedisClient redis) {
        this(redis, "rl:");
    }

    /** @param keyPrefix prepended to every Redis key, so several apps or tests can share one Redis */
    public RedisRateLimiter(RedisClient redis, String keyPrefix) {
        this.redis = redis;
        this.keyPrefix = keyPrefix;
    }

    /** The Redis key that holds state for a limiter key under a policy. */
    public String redisKey(String key, Policy policy) {
        return keyPrefix + policy.algorithm() + ":" + key;
    }

    @Override
    public Decision tryAcquire(String key, Policy policy, long permits) {
        RateLimiter.validate(key, policy, permits);
        String redisKey = redisKey(key, policy);
        String n = Long.toString(permits);
        Object reply = switch (policy) {
            case Policy.TokenBucket p -> TOKEN_BUCKET.run(redis, redisKey,
                    Long.toString(p.capacity()), plain(p.refillPerMilli()), n);
            case Policy.FixedWindow p -> FIXED_WINDOW.run(redis, redisKey,
                    Long.toString(p.limit()), Long.toString(p.windowMillis()), n);
            case Policy.SlidingWindowLog p -> SLIDING_LOG.run(redis, redisKey,
                    Long.toString(p.limit()), Long.toString(p.windowMillis()), n);
            case Policy.SlidingWindowCounter p -> SLIDING_COUNTER.run(redis, redisKey,
                    Long.toString(p.limit()), Long.toString(p.windowMillis()), n);
        };
        return toDecision(reply, policy.limit());
    }

    private static Decision toDecision(Object reply, long limit) {
        if (!(reply instanceof List<?> values) || values.size() != 4) {
            throw new RedisException("Unexpected script reply: " + reply);
        }
        return new Decision(
                number(values.get(0)) == 1,
                limit,
                number(values.get(1)),
                number(values.get(2)),
                number(values.get(3)));
    }

    private static long number(Object value) {
        if (value instanceof Long l) return l;
        throw new RedisException("Expected an integer in script reply, got: " + value);
    }

    /** Plain decimal text, since a value like 1.0E-4 is easy to misread across languages. */
    private static String plain(double value) {
        return BigDecimal.valueOf(value).toPlainString();
    }
}
