package dev.ratelimit.spring.bad;

import dev.ratelimit.spring.RateLimited;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** An application with an invalid limit, which must fail to start. Kept in its own package so nothing else scans it. */
@SpringBootApplication
public class BadApplication {

    @RestController
    public static class BrokenController {

        @RateLimited(limit = 0)
        @GetMapping("/broken")
        public String broken() {
            return "never";
        }
    }
}
