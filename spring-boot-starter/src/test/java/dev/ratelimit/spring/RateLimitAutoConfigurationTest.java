package dev.ratelimit.spring;

import dev.ratelimit.core.Decision;
import dev.ratelimit.core.InMemoryRateLimiter;
import dev.ratelimit.core.RateLimiter;
import dev.ratelimit.core.redis.RedisClient;
import dev.ratelimit.core.resilience.ResilientRateLimiter;
import dev.ratelimit.spring.bad.BadApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Which beans the starter creates under which settings, without starting a web server. */
class RateLimitAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RateLimitAutoConfiguration.class))
            // A closed port, so these tests never depend on a running Redis.
            .withPropertyValues("ratelimit.redis.port=1", "ratelimit.redis.timeout=50ms");

    @Test
    void redisIsTheDefaultBackend() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(RedisClient.class);
            assertThat(context.getBean(RateLimiter.class)).isInstanceOf(ResilientRateLimiter.class);
            ResilientRateLimiter limiter = context.getBean(ResilientRateLimiter.class);
            assertThat(limiter.mode()).isEqualTo(ResilientRateLimiter.FailureMode.LOCAL_FALLBACK);
            assertThat(context).hasSingleBean(RateLimitKeyResolver.class);
            assertThat(context).hasSingleBean(MicrometerRateLimitListener.class);
            assertThat(context).hasSingleBean(RateLimitHealthIndicator.class);
        });
    }

    @Test
    void inMemoryBackendNeedsNoRedis() {
        runner.withPropertyValues("ratelimit.backend=in-memory").run(context -> {
            assertThat(context).doesNotHaveBean(RedisClient.class);
            assertThat(context.getBean(RateLimiter.class)).isInstanceOf(InMemoryRateLimiter.class);
        });
    }

    @Test
    void fallsBackToSpringBootsRedisSettings() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RateLimitAutoConfiguration.class))
                .withPropertyValues("spring.data.redis.host=cache.internal", "spring.data.redis.port=6380",
                        "ratelimit.redis.timeout=50ms")
                .run(context -> {
                    RedisClient.Config config = context.getBean(RedisClient.class).config();
                    assertThat(config.host()).isEqualTo("cache.internal");
                    assertThat(config.port()).isEqualTo(6380);
                });
    }

    @Test
    void ownRedisSettingsWinOverSpringBoots() {
        runner.withPropertyValues("spring.data.redis.host=cache.internal", "ratelimit.redis.host=limits.internal",
                        "ratelimit.redis.pool-size=8", "ratelimit.redis.timeout=75ms")
                .run(context -> {
                    RedisClient.Config config = context.getBean(RedisClient.class).config();
                    assertThat(config.host()).isEqualTo("limits.internal");
                    assertThat(config.poolSize()).isEqualTo(8);
                    assertThat(config.readTimeout()).isEqualTo(Duration.ofMillis(75));
                });
    }

    @Test
    void failureModeAndBreakerAreConfigurable() {
        runner.withPropertyValues("ratelimit.resilience.failure-mode=fail-closed",
                        "ratelimit.resilience.failure-threshold=1")
                .run(context -> {
                    ResilientRateLimiter limiter = context.getBean(ResilientRateLimiter.class);
                    assertThat(limiter.mode()).isEqualTo(ResilientRateLimiter.FailureMode.FAIL_CLOSED);
                });
    }

    @Test
    void canBeSwitchedOff() {
        runner.withPropertyValues("ratelimit.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(RateLimiter.class);
            assertThat(context).doesNotHaveBean(RedisClient.class);
        });
    }

    @Test
    void backsOffWhenTheApplicationDefinesItsOwnBeans() {
        runner.withUserConfiguration(CustomBeans.class).run(context -> {
            assertThat(context.getBean(RateLimiter.class)).isSameAs(context.getBean("customLimiter"));
            assertThat(context.getBean(RateLimitKeyResolver.class)).isSameAs(context.getBean("tenantResolver"));
        });
    }

    @Test
    void webBeansOnlyInWebApplications() {
        runner.run(context -> assertThat(context).doesNotHaveBean(RateLimitInterceptor.class));
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RateLimitAutoConfiguration.class))
                .withPropertyValues("ratelimit.backend=in-memory")
                .run(context -> {
                    assertThat(context).hasSingleBean(RateLimitInterceptor.class);
                    assertThat(context).hasBean("rateLimitWebMvcConfigurer");
                    assertThat(context.getBean("rateLimitWebMvcConfigurer")).isInstanceOf(WebMvcConfigurer.class);
                });
    }

    @Test
    void anInvalidLimitStopsTheApplicationFromStarting() {
        SpringApplication app = new SpringApplication(BadApplication.class);
        assertThatThrownBy(() -> app.run("--server.port=0", "--ratelimit.backend=in-memory"))
                .hasStackTraceContaining("Invalid @RateLimited on BrokenController#broken: limit must be at least 1");
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomBeans {

        @Bean
        RateLimiter customLimiter() {
            return (key, policy, permits) -> new Decision(true, policy.limit(), policy.limit(), 0, 0);
        }

        @Bean
        RateLimitKeyResolver tenantResolver() {
            return (request, limit) -> "tenant:" + request.getHeader("X-Tenant");
        }
    }
}
