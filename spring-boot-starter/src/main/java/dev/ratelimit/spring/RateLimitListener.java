package dev.ratelimit.spring;

/** Told about every rate-limit decision. The Micrometer integration is one of these. */
@FunctionalInterface
public interface RateLimitListener {

    enum Outcome { ALLOWED, LIMITED, UNAUTHORIZED }

    /**
     * @param limitName the limit's name
     * @param nanos     time the limiter took to decide; 0 when the client could not be identified
     */
    void onDecision(String limitName, Outcome outcome, long nanos);
}
