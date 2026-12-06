package dev.ratelimit.gateway;

import dev.ratelimit.core.InMemoryRateLimiter;
import dev.ratelimit.core.TimeSource;
import dev.ratelimit.core.redis.RedisClient;
import dev.ratelimit.core.redis.RedisRateLimiter;
import dev.ratelimit.core.resilience.CircuitBreaker;
import dev.ratelimit.core.resilience.ResilientRateLimiter;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

/** Starts the gateway: {@code java -jar gateway.jar [config file]} (default: gateway.properties). */
public final class Main {

    private static final System.Logger LOG = System.getLogger(Main.class.getName());

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Path configFile = Path.of(args.length > 0 ? args[0] : "gateway.properties");
        GatewayConfig config = GatewayConfig.load(configFile);

        RedisClient redis = new RedisClient(new RedisClient.Config(
                config.redisHost(), config.redisPort(), config.redisPassword(), 0,
                Duration.ofMillis(Math.max(100, config.redisTimeout().toMillis())), config.redisTimeout(),
                config.redisPoolSize(), config.redisTimeout()));

        CircuitBreaker breaker = new CircuitBreaker(config.breakerFailureThreshold(),
                config.breakerOpenDuration().toMillis(), TimeSource.system());
        ResilientRateLimiter limiter = new ResilientRateLimiter(new RedisRateLimiter(redis, config.limiterKeyPrefix()), breaker,
                config.failureMode(), new InMemoryRateLimiter(), config.localScale());

        if (!redis.ping()) {
            LOG.log(System.Logger.Level.WARNING, "Redis at {0}:{1} is not reachable; starting in {2} mode until it is",
                    config.redisHost(), config.redisPort(), config.failureMode());
        }

        GatewayServer server = new GatewayServer(config, limiter, redis::ping);
        server.start();
        for (Route route : config.routes()) {
            LOG.log(System.Logger.Level.INFO, "Route {0}: {1} -> {2} limited by {3} per {4}",
                    route.name(), route.pathPrefix(), route.upstream(), route.policy(), route.keyBy());
        }

        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            redis.close();
            stopped.countDown();
        }, "shutdown"));
        stopped.await();
    }
}
