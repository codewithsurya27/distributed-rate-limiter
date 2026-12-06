package dev.ratelimit.spring;

import dev.ratelimit.core.InMemoryRateLimiter;
import dev.ratelimit.core.RateLimiter;
import dev.ratelimit.core.TimeSource;
import dev.ratelimit.core.redis.RedisClient;
import dev.ratelimit.core.redis.RedisRateLimiter;
import dev.ratelimit.core.resilience.CircuitBreaker;
import dev.ratelimit.core.resilience.ResilientRateLimiter;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.time.Duration;
import java.util.Objects;

/**
 * Sets up rate limiting when the starter is on the classpath. Every bean backs off if the application defines its
 * own, and {@code ratelimit.enabled=false} turns it all off.
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "ratelimit", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(RateLimitProperties.class)
public class RateLimitAutoConfiguration {

    private static final System.Logger LOG = System.getLogger(RateLimitAutoConfiguration.class.getName());

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ratelimit", name = "backend", havingValue = "redis", matchIfMissing = true)
    public RedisClient rateLimitRedisClient(RateLimitProperties properties, Environment env) {
        RateLimitProperties.Redis redis = properties.getRedis();
        // Fall back to Spring Boot's own Redis settings, so an app that already uses Redis needs no extra config.
        String host = Objects.requireNonNullElse(redis.getHost(), env.getProperty("spring.data.redis.host", "localhost"));
        int port = redis.getPort() != null ? redis.getPort() : env.getProperty("spring.data.redis.port", Integer.class, 6379);
        String password = Objects.requireNonNullElse(redis.getPassword(), env.getProperty("spring.data.redis.password", ""));
        Duration timeout = redis.getTimeout();
        return new RedisClient(new RedisClient.Config(host, port, password, redis.getDatabase(),
                Duration.ofMillis(Math.max(100, timeout.toMillis())), timeout, redis.getPoolSize(), timeout));
    }

    @Bean
    @ConditionalOnMissingBean
    public RateLimiter rateLimiter(RateLimitProperties properties, ObjectProvider<RedisClient> redis) {
        if (properties.getBackend() == RateLimitProperties.Backend.IN_MEMORY) {
            return new InMemoryRateLimiter();
        }
        RedisClient client = redis.getObject();
        RateLimitProperties.Resilience resilience = properties.getResilience();
        CircuitBreaker breaker = new CircuitBreaker(resilience.getFailureThreshold(),
                resilience.getOpenDuration().toMillis(), TimeSource.system());
        if (!client.ping()) {
            LOG.log(System.Logger.Level.WARNING, "Redis at {0}:{1} is not reachable; rate limiting runs in {2} mode until it is",
                    client.config().host(), client.config().port(), resilience.getFailureMode());
        }
        return new ResilientRateLimiter(new RedisRateLimiter(client, properties.getKeyPrefix()), breaker,
                resilience.getFailureMode(), new InMemoryRateLimiter(), resilience.getLocalScale());
    }

    @Bean
    @ConditionalOnMissingBean
    public RateLimitKeyResolver rateLimitKeyResolver(RateLimitProperties properties) {
        return new DefaultRateLimitKeyResolver(properties.getApiKeyHeader());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass(name = "org.springframework.web.servlet.HandlerInterceptor")
    static class WebMvcConfiguration {

        @Bean
        @ConditionalOnMissingBean
        RateLimitInterceptor rateLimitInterceptor(RateLimiter limiter, RateLimitKeyResolver keyResolver,
                                                  ObjectProvider<RateLimitListener> listeners,
                                                  RateLimitProperties properties) {
            return new RateLimitInterceptor(limiter, keyResolver, listeners.orderedStream().toList(),
                    properties.getOverrides());
        }

        @Bean
        WebMvcConfigurer rateLimitWebMvcConfigurer(RateLimitInterceptor interceptor) {
            return new WebMvcConfigurer() {
                @Override
                public void addInterceptors(InterceptorRegistry registry) {
                    registry.addInterceptor(interceptor);
                }
            };
        }

        /** Checks every @RateLimited endpoint once the app has started, so a bad limit fails fast. */
        @Bean
        SmartInitializingSingleton rateLimitEndpointValidator(RateLimitInterceptor interceptor, ListableBeanFactory beans) {
            return () -> {
                int limited = 0;
                for (RequestMappingHandlerMapping mapping : beans.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
                    limited += interceptor.validate(mapping.getHandlerMethods().values());
                }
                LOG.log(System.Logger.Level.INFO, "Rate limiting {0} endpoint(s)", limited);
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    static class MicrometerConfiguration {

        @Bean
        @ConditionalOnMissingBean
        MicrometerRateLimitListener micrometerRateLimitListener(RateLimiter limiter) {
            return new MicrometerRateLimitListener(limiter);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.health.contributor.HealthIndicator")
    static class HealthConfiguration {

        @Bean
        @ConditionalOnMissingBean(name = "rateLimitHealthIndicator")
        RateLimitHealthIndicator rateLimitHealthIndicator(RateLimiter limiter, ObjectProvider<RedisClient> redis) {
            return new RateLimitHealthIndicator(limiter, redis.getIfAvailable());
        }
    }
}
