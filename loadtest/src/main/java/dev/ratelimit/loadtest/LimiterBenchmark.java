package dev.ratelimit.loadtest;

import dev.ratelimit.core.Policy;
import dev.ratelimit.core.redis.RedisClient;
import dev.ratelimit.core.redis.RedisRateLimiter;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Measures the Redis limiter on its own, with no HTTP: decisions per second and latency for each algorithm.
 *
 * <pre>
 * java -cp loadtest/build/libs/loadtest.jar dev.ratelimit.loadtest.LimiterBenchmark [host] [port] [calls] [threads]
 * </pre>
 *
 * Each call uses one of 10,000 client keys, like real traffic. Keys use a throwaway prefix and expire on their own.
 */
public final class LimiterBenchmark {

    private LimiterBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        String host = args.length > 0 ? args[0] : "localhost";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 6379;
        int calls = args.length > 2 ? Integer.parseInt(args[2]) : 100_000;
        int threads = args.length > 3 ? Integer.parseInt(args[3]) : 32;

        List<Policy> policies = List.of(
                new Policy.TokenBucket(100, 10),
                new Policy.FixedWindow(100, Duration.ofMinutes(1)),
                new Policy.SlidingWindowLog(100, Duration.ofMinutes(1)),
                new Policy.SlidingWindowCounter(100, Duration.ofMinutes(1)));

        try (RedisClient redis = new RedisClient(RedisClient.Config.of(host, port).withPoolSize(threads))) {
            if (!redis.ping()) {
                System.err.println("Redis is not reachable at " + host + ":" + port);
                System.exit(1);
            }
            RedisRateLimiter limiter = new RedisRateLimiter(redis, "bench-" + System.currentTimeMillis() + ":");
            System.out.printf(Locale.ROOT, "%d calls per algorithm, %d threads, 10,000 keys, Redis at %s:%d%n%n",
                    calls, threads, host, port);
            System.out.printf(Locale.ROOT, "%-24s %12s %10s %10s %10s%n", "Algorithm", "decisions/s", "p50 ms", "p99 ms", "max ms");
            for (Policy policy : policies) {
                run(limiter, policy, calls / 10, threads); // warm-up
                long[] latencies = new long[calls];
                long elapsed = run(limiter, policy, calls, threads, latencies);
                Arrays.sort(latencies);
                System.out.printf(Locale.ROOT, "%-24s %12.0f %10.3f %10.3f %10.3f%n",
                        policy.getClass().getSimpleName(), calls / (elapsed / 1e9),
                        LoadTest.percentile(latencies, 50) / 1e6, LoadTest.percentile(latencies, 99) / 1e6,
                        latencies[latencies.length - 1] / 1e6);
            }
        }
    }

    private static void run(RedisRateLimiter limiter, Policy policy, int calls, int threads) throws InterruptedException {
        run(limiter, policy, calls, threads, new long[calls]);
    }

    private static long run(RedisRateLimiter limiter, Policy policy, int calls, int threads, long[] latencies)
            throws InterruptedException {
        AtomicInteger next = new AtomicInteger();
        long start = System.nanoTime();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    int i;
                    while ((i = next.getAndIncrement()) < calls) {
                        long t0 = System.nanoTime();
                        limiter.tryAcquire("client-" + (i % 10_000), policy);
                        latencies[i] = System.nanoTime() - t0;
                    }
                    return null;
                });
            }
        }
        return System.nanoTime() - start;
    }
}
