package dev.ratelimit.gateway.demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * A stand-in backend for demos, tests and load tests. Answers every request with JSON describing it.
 * Add {@code ?delay_ms=50} to simulate a slow backend.
 *
 * <p>Run: {@code java -cp gateway.jar dev.ratelimit.gateway.demo.EchoServer [port] [name]}
 */
public final class EchoServer implements AutoCloseable {

    static {
        // The JDK server leaves TCP_NODELAY off by default; with small responses written in two parts (headers,
        // then body), Nagle's algorithm and delayed ACKs add ~40 ms per request. Must be set before the first
        // HttpServer is created.
        if (System.getProperty("sun.net.httpserver.nodelay") == null) {
            System.setProperty("sun.net.httpserver.nodelay", "true");
        }
    }

    private final HttpServer server;
    private final String name;

    public EchoServer(int port, String name) throws IOException {
        this.name = name;
        this.server = HttpServer.create(new InetSocketAddress(port), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
    }

    public EchoServer start() {
        server.start();
        return this;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] requestBody;
            try (InputStream in = exchange.getRequestBody()) {
                requestBody = in.readAllBytes();
            }
            String query = exchange.getRequestURI().getRawQuery();
            long delay = delayMillis(query);
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String forwardedFor = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            String json = "{\"service\":\"" + escape(name) + "\""
                    + ",\"method\":\"" + escape(exchange.getRequestMethod()) + "\""
                    + ",\"path\":\"" + escape(exchange.getRequestURI().getRawPath()) + "\""
                    + ",\"query\":" + (query == null ? "null" : "\"" + escape(query) + "\"")
                    + ",\"body_bytes\":" + requestBody.length
                    + ",\"body\":\"" + escape(new String(requestBody, StandardCharsets.UTF_8)) + "\""
                    + ",\"forwarded_for\":" + (forwardedFor == null ? "null" : "\"" + escape(forwardedFor) + "\"")
                    + "}";
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("X-Upstream", name);
            if (exchange.getRequestMethod().equalsIgnoreCase("HEAD")) {
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static long delayMillis(String query) {
        if (query == null) return 0;
        for (String part : query.split("&")) {
            if (part.startsWith("delay_ms=")) {
                try {
                    return Math.min(30_000, Long.parseLong(part.substring(9)));
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static String escape(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 9000;
        String name = args.length > 1 ? args[1] : "echo";
        EchoServer echo = new EchoServer(port, name).start();
        System.out.println("Echo server '" + name + "' listening on port " + echo.port());
    }
}
