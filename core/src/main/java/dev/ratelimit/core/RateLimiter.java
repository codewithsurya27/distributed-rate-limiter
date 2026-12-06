package dev.ratelimit.core;

import java.util.Objects;

/** Decides whether a request for a key may go ahead under a policy. Implementations are thread-safe. */
@FunctionalInterface
public interface RateLimiter {

    /**
     * Tries to take {@code permits} from the key's allowance. Never blocks waiting for permits.
     *
     * @throws IllegalArgumentException if the key is blank or permits is outside 1..policy.limit()
     */
    Decision tryAcquire(String key, Policy policy, long permits);

    default Decision tryAcquire(String key, Policy policy) {
        return tryAcquire(key, policy, 1);
    }

    /** Shared argument checks, so every implementation rejects the same bad input. */
    static void validate(String key, Policy policy, long permits) {
        Objects.requireNonNull(policy, "policy");
        if (key == null || key.isBlank()) throw new IllegalArgumentException("key must not be blank");
        if (permits < 1) throw new IllegalArgumentException("permits must be at least 1");
        if (permits > policy.limit()) {
            throw new IllegalArgumentException("permits (" + permits + ") exceed the policy limit (" + policy.limit() + ")");
        }
    }
}
