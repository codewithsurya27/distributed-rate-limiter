package dev.ratelimit.gateway;

import dev.ratelimit.core.Policy;

import java.net.URI;

/**
 * One proxied path prefix and its limit.
 *
 * @param name        short id, used in limiter keys and metrics
 * @param pathPrefix  requests whose path is this prefix, or starts with it plus "/", use this route
 * @param upstream    base URL requests are forwarded to
 * @param stripPrefix forward "/api/orders/7" as "/7" instead of "/api/orders/7"
 * @param keyBy       what identifies a client for this route
 * @param policy      the limit each client gets
 */
public record Route(String name, String pathPrefix, URI upstream, boolean stripPrefix, KeyStrategy keyBy,
                    Policy policy) {

    public enum KeyStrategy {
        /** The client's IP address. */
        IP,
        /** The {@code X-API-Key} header. Requests without one are rejected with 401. */
        API_KEY
    }

    public boolean matches(String path) {
        if (pathPrefix.equals("/")) return true;
        return path.equals(pathPrefix) || path.startsWith(pathPrefix + "/");
    }

    /** The path to request upstream. */
    public String upstreamPath(String path) {
        if (!stripPrefix || pathPrefix.equals("/")) return path;
        String rest = path.substring(pathPrefix.length());
        return rest.isEmpty() ? "/" : rest;
    }
}
