package dev.ratelimit.spring;

import dev.ratelimit.core.Decision;
import dev.ratelimit.core.Policy;
import dev.ratelimit.core.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Applies {@link RateLimited} to Spring MVC endpoints. Runs before the controller method, so a limited request
 * costs one Redis call and never reaches application code.
 */
public class RateLimitInterceptor implements HandlerInterceptor {

    /** One annotated endpoint, resolved once and cached. */
    record Endpoint(String name, Policy policy, long permits, RateLimited annotation) {
    }

    private static final Endpoint UNLIMITED = new Endpoint("", null, 0, null);

    private final RateLimiter limiter;
    private final RateLimitKeyResolver keyResolver;
    private final List<RateLimitListener> listeners;
    private final Map<String, RateLimitProperties.LimitOverride> overrides;
    private final Map<Method, Endpoint> endpoints = new ConcurrentHashMap<>();

    public RateLimitInterceptor(RateLimiter limiter, RateLimitKeyResolver keyResolver, List<RateLimitListener> listeners,
                                Map<String, RateLimitProperties.LimitOverride> overrides) {
        this.limiter = limiter;
        this.keyResolver = keyResolver;
        this.listeners = List.copyOf(listeners);
        this.overrides = Map.copyOf(overrides);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (!(handler instanceof HandlerMethod method)) return true;
        Endpoint endpoint = endpoints.computeIfAbsent(method.getMethod(), m -> resolve(method));
        if (endpoint == UNLIMITED) return true;

        String client = keyResolver.resolve(request, endpoint.annotation());
        if (client == null) {
            notify(endpoint.name(), RateLimitListener.Outcome.UNAUTHORIZED, 0);
            writeJson(response, HttpServletResponse.SC_UNAUTHORIZED,
                    "{\"error\":\"unauthorized\",\"message\":\"" + missingIdentity(endpoint.annotation()) + "\"}");
            return false;
        }

        long started = System.nanoTime();
        Decision decision = limiter.tryAcquire(endpoint.name() + ":" + client, endpoint.policy(), endpoint.permits());
        long nanos = System.nanoTime() - started;

        response.setHeader("RateLimit-Limit", Long.toString(decision.limit()));
        response.setHeader("RateLimit-Remaining", Long.toString(decision.remaining()));
        response.setHeader("RateLimit-Reset", Long.toString(decision.resetAfterSeconds()));
        if (!decision.allowed()) {
            notify(endpoint.name(), RateLimitListener.Outcome.LIMITED, nanos);
            response.setHeader("Retry-After", Long.toString(decision.retryAfterSeconds()));
            writeJson(response, 429, "{\"error\":\"rate_limited\",\"limit\":\"" + escape(endpoint.name())
                    + "\",\"retry_after_seconds\":" + decision.retryAfterSeconds() + "}");
            return false;
        }
        notify(endpoint.name(), RateLimitListener.Outcome.ALLOWED, nanos);
        return true;
    }

    /**
     * Resolves every annotated endpoint now, so a bad setting stops the application at start-up.
     *
     * @return how many endpoints are rate limited
     */
    public int validate(Collection<HandlerMethod> methods) {
        int limited = 0;
        for (HandlerMethod method : methods) {
            Endpoint endpoint = endpoints.computeIfAbsent(method.getMethod(), m -> resolve(method));
            if (endpoint != UNLIMITED) limited++;
        }
        return limited;
    }

    /** The resolved policy for an endpoint, or null if it is not limited. For tests and diagnostics. */
    public Policy policyFor(HandlerMethod method) {
        Endpoint endpoint = endpoints.computeIfAbsent(method.getMethod(), m -> resolve(method));
        return endpoint == UNLIMITED ? null : endpoint.policy();
    }

    private Endpoint resolve(HandlerMethod method) {
        Class<?> type = method.getBeanType();
        RateLimited onMethod = AnnotatedElementUtils.findMergedAnnotation(method.getMethod(), RateLimited.class);
        RateLimited annotation = onMethod != null ? onMethod
                : AnnotatedElementUtils.findMergedAnnotation(type, RateLimited.class);
        if (annotation == null) return UNLIMITED;

        String name = !annotation.name().isBlank() ? annotation.name()
                : onMethod != null ? type.getSimpleName() + "#" + method.getMethod().getName()
                : type.getSimpleName();
        try {
            Policy policy = policy(annotation, overrides.get(name));
            if (annotation.permits() < 1 || annotation.permits() > policy.limit()) {
                throw new IllegalArgumentException("permits must be between 1 and the limit (" + policy.limit() + ")");
            }
            return new Endpoint(name, policy, annotation.permits(), annotation);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Invalid @RateLimited on " + type.getSimpleName() + "#"
                    + method.getMethod().getName() + ": " + e.getMessage(), e);
        }
    }

    static Policy policy(RateLimited annotation, RateLimitProperties.LimitOverride override) {
        long limit = override != null && override.getLimit() != null ? override.getLimit() : annotation.limit();
        Duration window = override != null && override.getWindow() != null ? override.getWindow()
                : DurationStyle.detectAndParse(annotation.window());
        RateLimited.Algorithm algorithm = override != null && override.getAlgorithm() != null
                ? override.getAlgorithm() : annotation.algorithm();
        if (window.toMillis() < 1) throw new IllegalArgumentException("window must be at least 1ms");
        return switch (algorithm) {
            case TOKEN_BUCKET -> new Policy.TokenBucket(limit, limit * 1000.0 / window.toMillis());
            case FIXED_WINDOW -> new Policy.FixedWindow(limit, window);
            case SLIDING_WINDOW_LOG -> new Policy.SlidingWindowLog(limit, window);
            case SLIDING_WINDOW_COUNTER -> new Policy.SlidingWindowCounter(limit, window);
        };
    }

    private void notify(String name, RateLimitListener.Outcome outcome, long nanos) {
        for (RateLimitListener listener : listeners) listener.onDecision(name, outcome, nanos);
    }

    private String missingIdentity(RateLimited annotation) {
        return switch (annotation.key()) {
            case API_KEY -> keyResolver instanceof DefaultRateLimitKeyResolver d
                    ? "Missing or invalid " + d.apiKeyHeader() + " header" : "Missing API key";
            case USER -> "Sign in to use this endpoint";
            default -> "Could not identify the client";
        };
    }

    private static void writeJson(HttpServletResponse response, int status, String json) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(json);
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
