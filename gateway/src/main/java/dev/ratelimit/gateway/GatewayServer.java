package dev.ratelimit.gateway;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.ratelimit.core.Decision;
import dev.ratelimit.core.RateLimiter;
import dev.ratelimit.core.resilience.CircuitBreaker;
import dev.ratelimit.core.resilience.ResilientRateLimiter;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

/**
 * The HTTP front door: matches a route, identifies the client, asks the limiter, then either answers 429 or
 * forwards the request upstream and streams the response back.
 *
 * <p>Built on the JDK's HTTP server with one virtual thread per request, so a slow upstream ties up a cheap
 * virtual thread rather than a platform thread.
 */
public final class GatewayServer implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(GatewayServer.class.getName());

    static {
        // The JDK server leaves TCP_NODELAY off by default; with small responses written in two parts (headers,
        // then body), Nagle's algorithm and delayed ACKs add ~40 ms per request. Must be set before the first
        // HttpServer is created.
        if (System.getProperty("sun.net.httpserver.nodelay") == null) {
            System.setProperty("sun.net.httpserver.nodelay", "true");
        }
    }

    /** Headers that describe one connection, not the message, so a proxy must not forward them (RFC 9110 7.6.1). */
    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "proxy-connection",
            "te", "trailer", "transfer-encoding", "upgrade");
    /** Headers the JDK HTTP client sets itself and refuses to accept from callers. */
    private static final Set<String> CLIENT_MANAGED = Set.of("host", "content-length", "expect");

    private static final String API_KEY_HEADER = "X-API-Key";
    private static final int MAX_API_KEY_LENGTH = 256;

    private final GatewayConfig config;
    private final RateLimiter limiter;
    private final BooleanSupplier redisHealthy;
    private final HttpServer server;
    private final ExecutorService executor;
    private final HttpClient upstream;
    private final Metrics metrics = new Metrics();
    private final Metrics.Counter requests;
    private final Metrics.Histogram limiterLatency;
    private final Metrics.Histogram upstreamLatency;

    /**
     * @param redisHealthy reports whether the shared store answers; shown on the health endpoint
     */
    public GatewayServer(GatewayConfig config, RateLimiter limiter, BooleanSupplier redisHealthy) throws IOException {
        this.config = config;
        this.limiter = limiter;
        this.redisHealthy = redisHealthy;
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.upstream = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(config.upstreamTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .executor(executor)
                .build();

        this.requests = metrics.counter("gateway_requests_total",
                "Requests by route and outcome (allowed, limited, unauthorized, bad_request, not_found, upstream_error, upstream_timeout).",
                "route", "outcome");
        this.limiterLatency = metrics.histogram("gateway_limiter_duration_seconds",
                "Time to get a rate-limit decision.", "route");
        this.upstreamLatency = metrics.histogram("gateway_upstream_duration_seconds",
                "Time from forwarding a request to receiving the upstream response headers.", "route");
        if (limiter instanceof ResilientRateLimiter resilient) {
            metrics.counterFunction("gateway_limiter_degraded_decisions_total",
                    "Decisions made without Redis (breaker open or Redis error).", resilient::degradedDecisions);
            metrics.counterFunction("gateway_limiter_redis_errors_total", "Redis calls that failed.", resilient::sharedErrors);
            metrics.gauge("gateway_limiter_breaker_state", "Circuit breaker: 0 closed, 1 half-open, 2 open.",
                    () -> breakerValue(resilient.breaker().state()));
        }

        this.server = HttpServer.create(new InetSocketAddress(config.port()), 1024);
        server.setExecutor(executor);
        server.createContext("/_gateway/health", this::health);
        server.createContext("/_gateway/metrics", this::metricsEndpoint);
        server.createContext("/", this::proxy);
    }

    public void start() {
        server.start();
        LOG.log(System.Logger.Level.INFO, "Gateway {0} listening on port {1}", config.instanceId(), port());
    }

    /** The bound port; useful when started on port 0. */
    public int port() {
        return server.getAddress().getPort();
    }

    public Metrics metrics() {
        return metrics;
    }

    @Override
    public void close() {
        server.stop(1);
        executor.shutdown();
    }

    // ---- request handling ----

    private void proxy(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("X-Gateway-Instance", config.instanceId());
            String path = exchange.getRequestURI().getRawPath();
            Route route = config.routeFor(path);
            if (route == null) {
                requests.inc("none", "not_found");
                sendJson(exchange, 404, "{\"error\":\"not_found\",\"message\":\"No route for this path\"}");
                return;
            }

            String clientKey;
            try {
                clientKey = clientKey(exchange, route);
            } catch (ClientKeyException e) {
                requests.inc(route.name(), e.outcome);
                sendJson(exchange, e.status, "{\"error\":\"" + e.outcome + "\",\"message\":\"" + e.getMessage() + "\"}");
                return;
            }

            long started = System.nanoTime();
            Decision decision = limiter.tryAcquire(route.name() + ":" + clientKey, route.policy());
            limiterLatency.observeNanos(System.nanoTime() - started, route.name());
            addRateLimitHeaders(exchange.getResponseHeaders(), decision);

            if (!decision.allowed()) {
                requests.inc(route.name(), "limited");
                exchange.getResponseHeaders().set("Retry-After", Long.toString(decision.retryAfterSeconds()));
                sendJson(exchange, 429, "{\"error\":\"rate_limited\",\"route\":\"" + route.name()
                        + "\",\"retry_after_seconds\":" + decision.retryAfterSeconds() + "}");
                return;
            }
            forward(exchange, route);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "Unexpected error handling request", e);
            throw e;
        }
    }

    private void forward(HttpExchange exchange, Route route) throws IOException {
        byte[] body = readBody(exchange);
        if (body == null) {
            requests.inc(route.name(), "bad_request");
            sendJson(exchange, 413, "{\"error\":\"payload_too_large\"}");
            return;
        }

        URI target = upstreamUri(route, exchange.getRequestURI());
        HttpRequest.Builder request = HttpRequest.newBuilder(target)
                .timeout(config.upstreamTimeout())
                .method(exchange.getRequestMethod(), body.length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        copyRequestHeaders(exchange.getRequestHeaders(), request);
        String clientIp = remoteIp(exchange);
        String priorForwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
        request.setHeader("X-Forwarded-For", priorForwarded == null ? clientIp : priorForwarded + ", " + clientIp);
        request.setHeader("X-Forwarded-Proto", "http");
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host != null) request.setHeader("X-Forwarded-Host", host);

        long started = System.nanoTime();
        HttpResponse<InputStream> response;
        try {
            response = upstream.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpTimeoutException e) {
            upstreamLatency.observeNanos(System.nanoTime() - started, route.name());
            requests.inc(route.name(), "upstream_timeout");
            sendJson(exchange, 504, "{\"error\":\"upstream_timeout\"}");
            return;
        } catch (IOException e) {
            upstreamLatency.observeNanos(System.nanoTime() - started, route.name());
            requests.inc(route.name(), "upstream_error");
            sendJson(exchange, 502, "{\"error\":\"bad_gateway\"}");
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            requests.inc(route.name(), "upstream_error");
            sendJson(exchange, 502, "{\"error\":\"bad_gateway\"}");
            return;
        }
        upstreamLatency.observeNanos(System.nanoTime() - started, route.name());
        requests.inc(route.name(), "allowed");

        Headers out = exchange.getResponseHeaders();
        response.headers().map().forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (HOP_BY_HOP.contains(lower) || lower.equals("content-length") || lower.startsWith(":")) return;
            for (String value : values) out.add(name, value);
        });

        int status = response.statusCode();
        boolean noBody = exchange.getRequestMethod().equalsIgnoreCase("HEAD") || status == 204 || status == 304;
        try (InputStream upstreamBody = response.body()) {
            if (noBody) {
                exchange.sendResponseHeaders(status, -1);
                return;
            }
            long length = response.headers().firstValueAsLong("content-length").orElse(-1);
            // JDK server: 0 = chunked (unknown length), -1 = no body, n = exactly n bytes.
            exchange.sendResponseHeaders(status, length == 0 ? -1 : length < 0 ? 0 : length);
            if (length != 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    upstreamBody.transferTo(os);
                }
            }
        }
    }

    private void health(HttpExchange exchange) throws IOException {
        try (exchange) {
            boolean redisUp = redisHealthy.getAsBoolean();
            String breaker = limiter instanceof ResilientRateLimiter r ? r.breaker().state().name() : "NONE";
            String mode = limiter instanceof ResilientRateLimiter r ? r.mode().name() : "NONE";
            // The gateway keeps serving when Redis is down (it degrades), so health stays 200 and says DEGRADED.
            String status = redisUp ? "UP" : "DEGRADED";
            sendJson(exchange, 200, "{\"status\":\"" + status + "\",\"instance\":\"" + config.instanceId()
                    + "\",\"redis\":\"" + (redisUp ? "up" : "down") + "\",\"breaker\":\"" + breaker
                    + "\",\"failure_mode\":\"" + mode + "\"}");
        }
    }

    private void metricsEndpoint(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = metrics.render().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    // ---- helpers ----

    private String clientKey(HttpExchange exchange, Route route) {
        if (route.keyBy() == Route.KeyStrategy.IP) return "ip:" + clientIp(exchange);
        String apiKey = exchange.getRequestHeaders().getFirst(API_KEY_HEADER);
        if (apiKey == null || apiKey.isBlank()) {
            throw new ClientKeyException(401, "unauthorized", "Missing X-API-Key header");
        }
        if (apiKey.length() > MAX_API_KEY_LENGTH) {
            throw new ClientKeyException(400, "bad_request", "X-API-Key is too long");
        }
        // Store a hash, not the key itself, so API keys never sit in Redis in plain text.
        return "key:" + sha256(apiKey.trim());
    }

    /** The client's IP. X-Forwarded-For is trusted only behind a known proxy, since clients can set it freely. */
    private String clientIp(HttpExchange exchange) {
        if (config.trustForwardedFor()) {
            String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",")[0].trim();
        }
        return remoteIp(exchange);
    }

    private static String remoteIp(HttpExchange exchange) {
        InetSocketAddress remote = exchange.getRemoteAddress();
        return remote.getAddress() != null ? remote.getAddress().getHostAddress() : remote.getHostString();
    }

    private static URI upstreamUri(Route route, URI incoming) {
        String path = route.upstreamPath(incoming.getRawPath());
        String query = incoming.getRawQuery();
        return URI.create(route.upstream().toString() + path + (query == null ? "" : "?" + query));
    }

    private static void copyRequestHeaders(Headers headers, HttpRequest.Builder request) {
        // Any header named in Connection is also per-connection and must not be forwarded.
        Set<String> connectionScoped = new java.util.HashSet<>();
        List<String> connection = headers.get("Connection");
        if (connection != null) {
            for (String value : connection) {
                for (String token : value.split(",")) connectionScoped.add(token.trim().toLowerCase(Locale.ROOT));
            }
        }
        for (Map.Entry<String, List<String>> header : headers.entrySet()) {
            String lower = header.getKey().toLowerCase(Locale.ROOT);
            if (HOP_BY_HOP.contains(lower) || CLIENT_MANAGED.contains(lower) || connectionScoped.contains(lower)
                    || lower.equals("x-forwarded-for") || lower.equals("x-forwarded-proto")
                    || lower.equals("x-forwarded-host")) {
                continue;
            }
            for (String value : header.getValue()) {
                try {
                    request.header(header.getKey(), value);
                } catch (IllegalArgumentException e) {
                    // Another header the JDK client manages itself; skip it.
                }
            }
        }
    }

    /** The request body, or null if it is larger than the configured limit. */
    private byte[] readBody(HttpExchange exchange) throws IOException {
        long max = config.maxBodyBytes();
        String declared = exchange.getRequestHeaders().getFirst("Content-Length");
        if (declared != null) {
            try {
                if (Long.parseLong(declared.trim()) > max) return null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        try (InputStream in = exchange.getRequestBody()) {
            byte[] data = in.readNBytes((int) Math.min(max + 1, Integer.MAX_VALUE - 8));
            return data.length > max ? null : data;
        }
    }

    static void addRateLimitHeaders(Headers headers, Decision decision) {
        headers.set("RateLimit-Limit", Long.toString(decision.limit()));
        headers.set("RateLimit-Remaining", Long.toString(decision.remaining()));
        headers.set("RateLimit-Reset", Long.toString(decision.resetAfterSeconds()));
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static double breakerValue(CircuitBreaker.State state) {
        return switch (state) {
            case CLOSED -> 0;
            case HALF_OPEN -> 1;
            case OPEN -> 2;
        };
    }

    private static final class ClientKeyException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final int status;
        final String outcome;

        ClientKeyException(int status, String outcome, String message) {
            super(message);
            this.status = status;
            this.outcome = outcome;
        }
    }
}
