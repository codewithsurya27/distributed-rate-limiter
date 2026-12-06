package dev.ratelimit.spring.app;

import dev.ratelimit.spring.RateLimited;
import dev.ratelimit.spring.RateLimited.Algorithm;
import dev.ratelimit.spring.RateLimited.KeyBy;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A small application whose endpoints exercise every way of using {@link RateLimited}. */
@SpringBootApplication
public class TestApplication {

    @RestController
    @RequestMapping("/api")
    public static class ApiController {

        @RateLimited(limit = 3, window = "1h")
        @GetMapping("/search")
        public String search() {
            return "results";
        }

        @RateLimited(name = "orders", limit = 2, window = "1h", key = KeyBy.API_KEY)
        @PostMapping("/orders")
        public String createOrder() {
            return "created";
        }

        @RateLimited(limit = 1, window = "1h", key = KeyBy.GLOBAL)
        @GetMapping("/fragile")
        public String fragile() {
            return "ok";
        }

        @RateLimited(limit = 2, window = "1h", key = KeyBy.USER)
        @GetMapping("/me")
        public String me() {
            return "me";
        }

        @RateLimited(limit = 10, window = "1h", permits = 4)
        @GetMapping("/export")
        public String export() {
            return "export";
        }

        @RateLimited(limit = 2, window = "2s", algorithm = Algorithm.TOKEN_BUCKET)
        @GetMapping("/burst")
        public String burst() {
            return "burst";
        }

        @RateLimited(name = "tunable", limit = 100, window = "1h")
        @GetMapping("/tunable")
        public String tunable() {
            return "tunable";
        }

        @GetMapping("/open")
        public String open() {
            return "open";
        }
    }

    /** Class-level limit: both endpoints share one allowance; /admin/special has its own. */
    @RestController
    @RequestMapping("/admin")
    @RateLimited(limit = 2, window = "1h", algorithm = Algorithm.FIXED_WINDOW)
    public static class AdminController {

        @GetMapping("/users")
        public String users() {
            return "users";
        }

        @GetMapping("/stats")
        public String stats() {
            return "stats";
        }

        @RateLimited(limit = 5, window = "1h", algorithm = Algorithm.SLIDING_WINDOW_COUNTER)
        @GetMapping("/special")
        public String special() {
            return "special";
        }
    }
}
