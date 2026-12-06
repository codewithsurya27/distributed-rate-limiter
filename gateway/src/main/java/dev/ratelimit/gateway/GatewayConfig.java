package dev.ratelimit.gateway;

import dev.ratelimit.core.Policy;
import dev.ratelimit.core.resilience.ResilientRateLimiter.FailureMode;

import java.io.IOException;
import java.io.Reader;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.Function;

/**
 * Gateway settings, read from a properties file. Any setting can be overridden by an environment variable named
 * {@code GATEWAY_} plus the key in upper case with dots and dashes as underscores: {@code redis.host} becomes
 * {@code GATEWAY_REDIS_HOST}. That keeps one config file usable across Docker containers.
 */
public record GatewayConfig(
        int port,
        String instanceId,
        boolean trustForwardedFor,
        Duration upstreamTimeout,
        long maxBodyBytes,
        String redisHost,
        int redisPort,
        String redisPassword,
        int redisPoolSize,
        Duration redisTimeout,
        String limiterKeyPrefix,
        FailureMode failureMode,
        double localScale,
        int breakerFailureThreshold,
        Duration breakerOpenDuration,
        List<Route> routes) {

    public static GatewayConfig load(Path file) throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return from(properties, System::getenv);
    }

    /** Builds the config. {@code env} looks up environment variables; tests pass a map instead. */
    public static GatewayConfig from(Properties properties, Function<String, String> env) {
        Settings s = new Settings(properties, env);
        List<Route> routes = new ArrayList<>();
        String names = s.get("routes", "");
        for (String raw : names.split(",")) {
            String name = raw.trim();
            if (!name.isEmpty()) routes.add(route(s, name));
        }
        if (routes.isEmpty()) throw new IllegalArgumentException("No routes configured: set 'routes' to a list of route names");
        // Most specific prefix first, so /api/orders wins over /api.
        routes.sort(Comparator.comparingInt((Route r) -> r.pathPrefix().length()).reversed());

        return new GatewayConfig(
                s.getInt("server.port", 8080),
                s.get("server.instance-id", defaultInstanceId()),
                s.getBoolean("server.trust-forwarded-for", false),
                Duration.ofMillis(s.getLong("upstream.timeout-ms", 10_000)),
                s.getLong("upstream.max-body-bytes", 10L * 1024 * 1024),
                s.get("redis.host", "localhost"),
                s.getInt("redis.port", 6379),
                s.get("redis.password", ""),
                s.getInt("redis.pool-size", 64),
                Duration.ofMillis(s.getLong("redis.timeout-ms", 200)),
                s.get("limiter.key-prefix", "rl:"),
                FailureMode.valueOf(s.get("limiter.failure-mode", "local_fallback").toUpperCase(Locale.ROOT)),
                s.getDouble("limiter.local-scale", 1.0),
                s.getInt("limiter.breaker.failure-threshold", 5),
                Duration.ofMillis(s.getLong("limiter.breaker.open-ms", 5_000)),
                List.copyOf(routes));
    }

    public Route routeFor(String path) {
        for (Route route : routes) {
            if (route.matches(path)) return route;
        }
        return null;
    }

    private static Route route(Settings s, String name) {
        if (!name.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Route name '" + name + "' may only use letters, digits, '-' and '_'");
        }
        String p = "route." + name + ".";
        String path = s.require(p + "path");
        if (!path.startsWith("/")) throw new IllegalArgumentException(p + "path must start with '/'");
        if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);

        String upstreamText = s.require(p + "upstream");
        if (upstreamText.endsWith("/")) upstreamText = upstreamText.substring(0, upstreamText.length() - 1);
        URI upstream = URI.create(upstreamText);
        if (!"http".equals(upstream.getScheme()) && !"https".equals(upstream.getScheme())) {
            throw new IllegalArgumentException(p + "upstream must be an http or https URL");
        }

        Route.KeyStrategy keyBy = switch (s.get(p + "key", "ip").toLowerCase(Locale.ROOT)) {
            case "ip" -> Route.KeyStrategy.IP;
            case "api-key", "api_key" -> Route.KeyStrategy.API_KEY;
            default -> throw new IllegalArgumentException(p + "key must be 'ip' or 'api-key'");
        };

        String algorithm = s.require(p + "algorithm").toLowerCase(Locale.ROOT).replace('-', '_');
        Policy policy = switch (algorithm) {
            case "token_bucket" -> new Policy.TokenBucket(s.getLong(p + "capacity", -1), s.getDouble(p + "refill-per-second", -1));
            case "fixed_window" -> new Policy.FixedWindow(s.getLong(p + "limit", -1), window(s, p));
            case "sliding_window_log" -> new Policy.SlidingWindowLog(s.getLong(p + "limit", -1), window(s, p));
            case "sliding_window_counter" -> new Policy.SlidingWindowCounter(s.getLong(p + "limit", -1), window(s, p));
            default -> throw new IllegalArgumentException(p + "algorithm '" + algorithm
                    + "' is not one of token_bucket, fixed_window, sliding_window_log, sliding_window_counter");
        };
        return new Route(name, path, upstream, s.getBoolean(p + "strip-prefix", false), keyBy, policy);
    }

    private static Duration window(Settings s, String prefix) {
        return Duration.ofMillis(s.getLong(prefix + "window-ms", -1));
    }

    private static String defaultInstanceId() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "gateway";
        }
    }

    /** Property lookup with environment overrides and typed parsing. */
    private record Settings(Properties properties, Function<String, String> env) {

        String get(String key, String fallback) {
            String fromEnv = env.apply("GATEWAY_" + key.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_'));
            if (fromEnv != null && !fromEnv.isBlank()) return fromEnv.trim();
            String value = properties.getProperty(key);
            return value == null ? fallback : value.trim();
        }

        String require(String key) {
            String value = get(key, null);
            if (value == null || value.isEmpty()) throw new IllegalArgumentException("Missing setting " + key);
            return value;
        }

        int getInt(String key, int fallback) {
            return (int) getLong(key, fallback);
        }

        long getLong(String key, long fallback) {
            String value = get(key, null);
            if (value == null || value.isEmpty()) return fallback;
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Setting " + key + " must be a whole number, got '" + value + "'");
            }
        }

        double getDouble(String key, double fallback) {
            String value = get(key, null);
            if (value == null || value.isEmpty()) return fallback;
            try {
                return Double.parseDouble(value);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Setting " + key + " must be a number, got '" + value + "'");
            }
        }

        boolean getBoolean(String key, boolean fallback) {
            String value = get(key, null);
            if (value == null || value.isEmpty()) return fallback;
            return switch (value.toLowerCase(Locale.ROOT)) {
                case "true", "yes", "1" -> true;
                case "false", "no", "0" -> false;
                default -> throw new IllegalArgumentException("Setting " + key + " must be true or false");
            };
        }
    }

    /** For tests: builds a config straight from key/value pairs. */
    static GatewayConfig of(Map<String, String> values) {
        Properties properties = new Properties();
        properties.putAll(values);
        return from(properties, name -> null);
    }
}
