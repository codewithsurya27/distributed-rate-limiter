package dev.ratelimit.core;

/**
 * The answer to one rate-limit check.
 *
 * @param allowed          whether the request may go ahead
 * @param limit            the policy's limit, for the {@code RateLimit-Limit} header
 * @param remaining        permits left right after this decision
 * @param retryAfterMillis when denied, how long until the same request would be allowed; 0 when allowed
 * @param resetAfterMillis how long until the key is back to its full limit
 */
public record Decision(boolean allowed, long limit, long remaining, long retryAfterMillis, long resetAfterMillis) {

    public Decision {
        remaining = Math.max(0, Math.min(remaining, limit));
        retryAfterMillis = allowed ? 0 : Math.max(1, retryAfterMillis);
        resetAfterMillis = Math.max(0, resetAfterMillis);
    }

    /** Whole seconds to wait, rounded up, for the {@code Retry-After} header. 0 when allowed. */
    public long retryAfterSeconds() {
        return allowed ? 0 : Math.ceilDiv(retryAfterMillis, 1000);
    }

    /** Whole seconds until the limit fully resets, rounded up. */
    public long resetAfterSeconds() {
        return Math.ceilDiv(resetAfterMillis, 1000);
    }
}
