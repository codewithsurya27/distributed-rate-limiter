package dev.ratelimit.spring;

import dev.ratelimit.spring.app.TestApplication;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The full Spring Boot application with the starter auto-configured, using the in-memory backend. Each test uses
 * its own client address or key, because limiter state is shared across tests in one application context.
 */
@SpringBootTest(classes = TestApplication.class, properties = {
        "ratelimit.backend=in-memory",
        "ratelimit.overrides.tunable.limit=2",
        "management.endpoint.health.show-details=always",
})
@AutoConfigureMockMvc
class RateLimitedEndpointsTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private MeterRegistry meters;

    @Test
    void allowsTheLimitThenAnswers429WithHeaders() throws Exception {
        for (int remaining = 2; remaining >= 0; remaining--) {
            mvc.perform(get("/api/search").with(ip("10.0.0.1")))
                    .andExpect(status().isOk())
                    .andExpect(content().string("results"))
                    .andExpect(header().string("RateLimit-Limit", "3"))
                    .andExpect(header().string("RateLimit-Remaining", String.valueOf(remaining)));
        }
        mvc.perform(get("/api/search").with(ip("10.0.0.1")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error").value("rate_limited"))
                .andExpect(jsonPath("$.limit").value("ApiController#search"));
    }

    @Test
    void eachIpHasItsOwnAllowance() throws Exception {
        for (int i = 0; i < 3; i++) mvc.perform(get("/api/search").with(ip("10.0.0.2")));
        mvc.perform(get("/api/search").with(ip("10.0.0.2"))).andExpect(status().isTooManyRequests());
        mvc.perform(get("/api/search").with(ip("10.0.0.3"))).andExpect(status().isOk());
    }

    @Test
    void apiKeyEndpointsNeedAKeyAndLimitPerKey() throws Exception {
        mvc.perform(post("/api/orders"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Missing or invalid X-API-Key header"));
        mvc.perform(post("/api/orders").header("X-API-Key", "alice")).andExpect(status().isOk());
        mvc.perform(post("/api/orders").header("X-API-Key", "alice")).andExpect(status().isOk());
        mvc.perform(post("/api/orders").header("X-API-Key", "alice")).andExpect(status().isTooManyRequests());
        mvc.perform(post("/api/orders").header("X-API-Key", "bob")).andExpect(status().isOk());
    }

    @Test
    void globalLimitsAreSharedByEveryClient() throws Exception {
        mvc.perform(get("/api/fragile").with(ip("10.0.1.1"))).andExpect(status().isOk());
        mvc.perform(get("/api/fragile").with(ip("10.0.1.2"))).andExpect(status().isTooManyRequests());
    }

    @Test
    void userLimitsFollowThePrincipal() throws Exception {
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/me").principal(() -> "carol")).andExpect(status().isOk());
        mvc.perform(get("/api/me").principal(() -> "carol")).andExpect(status().isOk());
        mvc.perform(get("/api/me").principal(() -> "carol")).andExpect(status().isTooManyRequests());
        mvc.perform(get("/api/me").principal(() -> "dave")).andExpect(status().isOk());
    }

    @Test
    void expensiveEndpointsUseSeveralPermits() throws Exception {
        mvc.perform(get("/api/export").with(ip("10.0.2.1"))).andExpect(header().string("RateLimit-Remaining", "6"));
        mvc.perform(get("/api/export").with(ip("10.0.2.1"))).andExpect(header().string("RateLimit-Remaining", "2"));
        mvc.perform(get("/api/export").with(ip("10.0.2.1"))).andExpect(status().isTooManyRequests());
    }

    @Test
    void tokenBucketRefillsAtLimitPerWindow() throws Exception {
        mvc.perform(get("/api/burst").with(ip("10.0.3.1"))).andExpect(status().isOk());
        mvc.perform(get("/api/burst").with(ip("10.0.3.1"))).andExpect(status().isOk());
        mvc.perform(get("/api/burst").with(ip("10.0.3.1")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1")); // 2 per 2 s = one token per second
    }

    @Test
    void classLevelLimitIsSharedAcrossTheControllersEndpoints() throws Exception {
        mvc.perform(get("/admin/users").with(ip("10.0.4.1"))).andExpect(status().isOk());
        mvc.perform(get("/admin/stats").with(ip("10.0.4.1"))).andExpect(status().isOk());
        mvc.perform(get("/admin/users").with(ip("10.0.4.1"))).andExpect(status().isTooManyRequests());
        mvc.perform(get("/admin/stats").with(ip("10.0.4.1"))).andExpect(status().isTooManyRequests());
    }

    @Test
    void methodLevelAnnotationReplacesTheClassLevelOne() throws Exception {
        for (int i = 0; i < 5; i++) {
            mvc.perform(get("/admin/special").with(ip("10.0.5.1"))).andExpect(status().isOk());
        }
        mvc.perform(get("/admin/special").with(ip("10.0.5.1"))).andExpect(status().isTooManyRequests());
    }

    @Test
    void propertiesCanOverrideANamedLimit() throws Exception {
        mvc.perform(get("/api/tunable").with(ip("10.0.6.1"))).andExpect(header().string("RateLimit-Limit", "2"));
        mvc.perform(get("/api/tunable").with(ip("10.0.6.1"))).andExpect(status().isOk());
        mvc.perform(get("/api/tunable").with(ip("10.0.6.1"))).andExpect(status().isTooManyRequests());
    }

    @Test
    void endpointsWithoutTheAnnotationAreUntouched() throws Exception {
        for (int i = 0; i < 20; i++) {
            mvc.perform(get("/api/open").with(ip("10.0.7.1")))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("RateLimit-Limit"));
        }
    }

    @Test
    void decisionsArePublishedToMicrometer() throws Exception {
        mvc.perform(post("/api/orders").header("X-API-Key", "metrics-key"));
        mvc.perform(post("/api/orders").header("X-API-Key", "metrics-key"));
        mvc.perform(post("/api/orders").header("X-API-Key", "metrics-key"));
        assertThat(meters.get("ratelimit.requests").tags("limit", "orders", "outcome", "limited").counter().count())
                .isGreaterThanOrEqualTo(1);
        assertThat(meters.get("ratelimit.decision").tags("limit", "orders").timer().count()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void healthEndpointReportsTheLimiter() throws Exception {
        mvc.perform(get("/actuator/health/rateLimit"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.details.backend").value("in-memory"));
    }

    private static RequestPostProcessor ip(String address) {
        return request -> {
            request.setRemoteAddr(address);
            return request;
        };
    }
}
