package dev.ratelimit.spring;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Works out which client a request belongs to. Declare your own bean of this type to identify clients another way,
 * for example by tenant.
 */
@FunctionalInterface
public interface RateLimitKeyResolver {

    /**
     * @return a stable identifier for the client, or {@code null} if the request can't be identified
     *         (for example, no API key). Such requests are answered with {@code 401}.
     */
    String resolve(HttpServletRequest request, RateLimited limit);
}
