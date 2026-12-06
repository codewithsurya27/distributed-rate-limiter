package dev.ratelimit.loadtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Sends load to one or more gateway instances and reports throughput, latency percentiles and status codes.
 *
 * <pre>
 * Throughput (many clients, mostly allowed):
 *   --mode throughput --targets http://localhost:8081,http://localhost:8082 --path /api/orders
 *   --requests 50000 --concurrency 64 --keys 10000
 *
 * Accuracy (one client spread across every instance, checks the shared limit):
 *   --mode accuracy --targets http://localhost:8081,http://localhost:8082 --path /api/search
 *   --requests 1000 --concurrency 64 --expect 100
 * </pre>
 *
 * Requests go round-robin across the targets. Each client is identified by an X-API-Key header.
 */
public final class LoadTest {

    private LoadTest() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parse(args);
        String mode = opts.getOrDefault("mode", "throughput");
        String[] targets = opts.getOrDefault("targets", "http://localhost:8080").split(",");
        String path = opts.getOrDefault("path", "/");
        int requests = Integer.parseInt(opts.getOrDefault("requests", "10000"));
        int concurrency = Integer.parseInt(opts.getOrDefault("concurrency", "32"));
        int keys = Integer.parseInt(opts.getOrDefault("keys", mode.equals("accuracy") ? "1" : "10000"));
        int warmup = Integer.parseInt(opts.getOrDefault("warmup", mode.equals("accuracy") ? "0" : "2000"));
        String keyPrefix = opts.getOrDefault("key-prefix", "load-" + System.currentTimeMillis() + "-");

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        if (warmup > 0) {
            // Separate keys, so warm-up traffic does not use up the measured clients' limits.
            run(client, targets, path, warmup, concurrency, keys, "warmup-" + keyPrefix);
        }
        Result result = run(client, targets, path, requests, concurrency, keys, keyPrefix);
        print(mode, targets, path, requests, concurrency, keys, result);

        if (mode.equals("accuracy") && opts.containsKey("expect")) {
            long expected = Long.parseLong(opts.get("expect"));
            long allowed = result.statuses.getOrDefault(200, 0L);
            System.out.printf(Locale.ROOT, "%nShared limit check: expected %d allowed, got %d -> %s%n",
                    expected, allowed, allowed == expected ? "PASS" : "FAIL");
            if (allowed != expected) System.exit(1);
        }
    }

    record Result(long elapsedNanos, long[] latencies, Map<Integer, Long> statuses, long errors) {
    }

    static Result run(HttpClient client, String[] targets, String path, int requests, int concurrency, int keys,
                      String keyPrefix) throws InterruptedException {
        long[] latencies = new long[requests];
        AtomicInteger next = new AtomicInteger();
        Map<Integer, LongAdder> statuses = new ConcurrentHashMap<>();
        LongAdder errors = new LongAdder();
        URI[] uris = new URI[targets.length];
        for (int i = 0; i < targets.length; i++) uris[i] = URI.create(targets[i].trim() + path);

        long start = System.nanoTime();
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int w = 0; w < concurrency; w++) {
                workers.submit(() -> {
                    int i;
                    while ((i = next.getAndIncrement()) < requests) {
                        HttpRequest request = HttpRequest.newBuilder(uris[i % uris.length])
                                .timeout(Duration.ofSeconds(30))
                                .header("X-API-Key", keyPrefix + (i % keys))
                                .GET()
                                .build();
                        long t0 = System.nanoTime();
                        try {
                            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
                            latencies[i] = System.nanoTime() - t0;
                            statuses.computeIfAbsent(response.statusCode(), k -> new LongAdder()).increment();
                        } catch (Exception e) {
                            latencies[i] = System.nanoTime() - t0;
                            errors.increment();
                        }
                    }
                    return null;
                });
            }
        }
        long elapsed = System.nanoTime() - start;
        Map<Integer, Long> counts = new TreeMap<>();
        statuses.forEach((code, adder) -> counts.put(code, adder.sum()));
        return new Result(elapsed, latencies, counts, errors.sum());
    }

    private static void print(String mode, String[] targets, String path, int requests, int concurrency, int keys,
                              Result r) {
        long[] sorted = r.latencies.clone();
        Arrays.sort(sorted);
        double seconds = r.elapsedNanos / 1e9;
        System.out.printf(Locale.ROOT, "Mode:        %s%n", mode);
        System.out.printf(Locale.ROOT, "Targets:     %s%s%n", String.join(", ", targets), path);
        System.out.printf(Locale.ROOT, "Requests:    %d with %d concurrent workers, %d client key(s)%n", requests, concurrency, keys);
        System.out.printf(Locale.ROOT, "Duration:    %.2f s%n", seconds);
        System.out.printf(Locale.ROOT, "Throughput:  %.0f requests/s%n", requests / seconds);
        System.out.printf(Locale.ROOT, "Latency:     p50 %.2f ms | p95 %.2f ms | p99 %.2f ms | max %.2f ms%n",
                ms(percentile(sorted, 50)), ms(percentile(sorted, 95)), ms(percentile(sorted, 99)),
                ms(sorted[sorted.length - 1]));
        System.out.printf(Locale.ROOT, "Statuses:    %s%n", r.statuses);
        if (r.errors > 0) System.out.printf(Locale.ROOT, "Errors:      %d (connection failures or timeouts)%n", r.errors);
    }

    static long percentile(long[] sorted, double p) {
        int index = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))];
    }

    private static double ms(long nanos) {
        return nanos / 1e6;
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) throw new IllegalArgumentException("Unexpected argument " + args[i]);
            String name = args[i].substring(2);
            if (i + 1 >= args.length) throw new IllegalArgumentException("Missing value for --" + name);
            opts.put(name, args[++i]);
        }
        return opts;
    }
}
