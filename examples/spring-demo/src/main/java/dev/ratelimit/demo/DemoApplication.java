package dev.ratelimit.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * A Spring Boot service that uses the starter: add the dependency, annotate endpoints, done.
 *
 * <pre>
 * ./gradlew :spring-demo:run          (needs Redis on localhost:6379)
 * curl -i http://localhost:8090/books/search?q=java
 * </pre>
 */
@SpringBootApplication
public class DemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }
}
