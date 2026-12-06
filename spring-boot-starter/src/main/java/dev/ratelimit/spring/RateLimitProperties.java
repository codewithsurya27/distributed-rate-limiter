package dev.ratelimit.spring;

import dev.ratelimit.core.resilience.ResilientRateLimiter.FailureMode;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Settings under {@code ratelimit.*}. */
@ConfigurationProperties(prefix = "ratelimit")
public class RateLimitProperties {

    /** Whether rate limiting is active. */
    private boolean enabled = true;

    /** Where limiter state lives: REDIS (shared by every instance) or IN_MEMORY (this instance only). */
    private Backend backend = Backend.REDIS;

    /** Prefix for every Redis key, so several applications can share one Redis. */
    private String keyPrefix = "rl:";

    /** Header that carries the API key for endpoints limited by API key. */
    private String apiKeyHeader = "X-API-Key";

    private final Redis redis = new Redis();

    private final Resilience resilience = new Resilience();

    /**
     * Per-limit changes without recompiling, keyed by the limit's name. Give the annotation an explicit name to
     * use this, for example {@code ratelimit.overrides.orders.limit=50}.
     */
    private final Map<String, LimitOverride> overrides = new LinkedHashMap<>();

    public enum Backend { REDIS, IN_MEMORY }

    public static class Redis {

        /** Redis host. Defaults to spring.data.redis.host, then localhost. */
        private String host;

        /** Redis port. Defaults to spring.data.redis.port, then 6379. */
        private Integer port;

        /** Redis password. Defaults to spring.data.redis.password. */
        private String password;

        /** Logical database. */
        private int database = 0;

        /** Timeout for each Redis command. Keep it short: every limited request waits on it. */
        private Duration timeout = Duration.ofMillis(200);

        /** Most connections open at once. */
        private int poolSize = 64;

        public String getHost() {
            return host;
        }

        public void setHost(String host) {
            this.host = host;
        }

        public Integer getPort() {
            return port;
        }

        public void setPort(Integer port) {
            this.port = port;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public int getDatabase() {
            return database;
        }

        public void setDatabase(int database) {
            this.database = database;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }

        public int getPoolSize() {
            return poolSize;
        }

        public void setPoolSize(int poolSize) {
            this.poolSize = poolSize;
        }
    }

    public static class Resilience {

        /** What happens while Redis is unavailable: FAIL_OPEN, FAIL_CLOSED or LOCAL_FALLBACK. */
        private FailureMode failureMode = FailureMode.LOCAL_FALLBACK;

        /** Share of each limit this instance enforces alone during an outage. With N instances, use 1/N. */
        private double localScale = 1.0;

        /** Redis failures in a row before the circuit breaker opens. */
        private int failureThreshold = 5;

        /** How long the breaker stays open before letting a trial call through. */
        private Duration openDuration = Duration.ofSeconds(5);

        public FailureMode getFailureMode() {
            return failureMode;
        }

        public void setFailureMode(FailureMode failureMode) {
            this.failureMode = failureMode;
        }

        public double getLocalScale() {
            return localScale;
        }

        public void setLocalScale(double localScale) {
            this.localScale = localScale;
        }

        public int getFailureThreshold() {
            return failureThreshold;
        }

        public void setFailureThreshold(int failureThreshold) {
            this.failureThreshold = failureThreshold;
        }

        public Duration getOpenDuration() {
            return openDuration;
        }

        public void setOpenDuration(Duration openDuration) {
            this.openDuration = openDuration;
        }
    }

    /** Replaces parts of an annotation's settings. Unset fields keep the annotation's value. */
    public static class LimitOverride {

        private Long limit;
        private Duration window;
        private RateLimited.Algorithm algorithm;

        public Long getLimit() {
            return limit;
        }

        public void setLimit(Long limit) {
            this.limit = limit;
        }

        public Duration getWindow() {
            return window;
        }

        public void setWindow(Duration window) {
            this.window = window;
        }

        public RateLimited.Algorithm getAlgorithm() {
            return algorithm;
        }

        public void setAlgorithm(RateLimited.Algorithm algorithm) {
            this.algorithm = algorithm;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Backend getBackend() {
        return backend;
    }

    public void setBackend(Backend backend) {
        this.backend = backend;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public String getApiKeyHeader() {
        return apiKeyHeader;
    }

    public void setApiKeyHeader(String apiKeyHeader) {
        this.apiKeyHeader = apiKeyHeader;
    }

    public Redis getRedis() {
        return redis;
    }

    public Resilience getResilience() {
        return resilience;
    }

    public Map<String, LimitOverride> getOverrides() {
        return overrides;
    }
}
