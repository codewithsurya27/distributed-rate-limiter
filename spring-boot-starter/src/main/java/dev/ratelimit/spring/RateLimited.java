package dev.ratelimit.spring;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Limits how often each client may call a Spring MVC endpoint.
 *
 * <pre>
 * &#64;RateLimited(limit = 100, window = "1m")                       // 100 per rolling minute, per IP
 * &#64;GetMapping("/search")
 * public List&lt;Result&gt; search(...) { ... }
 *
 * &#64;RateLimited(name = "orders", limit = 20, window = "10s",
 *              algorithm = Algorithm.TOKEN_BUCKET, key = KeyBy.API_KEY)
 * &#64;PostMapping("/orders")
 * public Order create(...) { ... }
 * </pre>
 *
 * <p>On a method, the limit applies to that endpoint. On a controller class, every endpoint in it shares one
 * allowance per client; an annotation on a method replaces the class-level one. Endpoints that use the same
 * {@link #name()} share one allowance.
 *
 * <p>Over the limit, the request is answered with {@code 429 Too Many Requests} and a {@code Retry-After} header.
 * Every limited response carries {@code RateLimit-Limit}, {@code RateLimit-Remaining} and {@code RateLimit-Reset}.
 * Invalid settings fail when the application starts, not on the first request.
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RateLimited {

    /**
     * Name of this limit, used in storage keys, metrics and {@code ratelimit.overrides}. Defaults to
     * {@code ClassName#method} on a method and {@code ClassName} on a class.
     */
    String name() default "";

    /** Requests allowed per {@link #window()}. For a token bucket, this is also the burst size. */
    long limit();

    /**
     * Length of the window, such as {@code 500ms}, {@code 30s}, {@code 1m}, {@code 1h} or {@code PT1M}.
     * For a token bucket, tokens refill at {@code limit} per window.
     */
    String window() default "1m";

    Algorithm algorithm() default Algorithm.SLIDING_WINDOW_LOG;

    /** What identifies a client. */
    KeyBy key() default KeyBy.IP;

    /** Permits one call uses, for endpoints that cost more than others. Must not exceed {@link #limit()}. */
    long permits() default 1;

    enum Algorithm {
        /** Bursts up to the limit, then a steady rate. */
        TOKEN_BUCKET,
        /** Clock-aligned windows. Cheapest; allows up to twice the limit across a window edge. */
        FIXED_WINDOW,
        /** Exact rolling window. Memory grows with the limit. */
        SLIDING_WINDOW_LOG,
        /** Close approximation of a rolling window, in constant memory. */
        SLIDING_WINDOW_COUNTER
    }

    enum KeyBy {
        /**
         * The client's IP address, from {@code request.getRemoteAddr()}. Behind a proxy, set
         * {@code server.forward-headers-strategy} so Spring reads the real address from forwarded headers.
         */
        IP,
        /** The API key header ({@code X-API-Key} unless {@code ratelimit.api-key-header} says otherwise). */
        API_KEY,
        /** The authenticated user, from {@code request.getUserPrincipal()}. */
        USER,
        /** One allowance shared by every client, to protect a fragile backend. */
        GLOBAL
    }
}
