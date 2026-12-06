package dev.ratelimit.demo;

import dev.ratelimit.spring.RateLimited;
import dev.ratelimit.spring.RateLimited.Algorithm;
import dev.ratelimit.spring.RateLimited.KeyBy;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/books")
public class BookController {

    private static final List<Map<String, Object>> BOOKS = List.of(
            Map.of("id", 1, "title", "Designing Data-Intensive Applications"),
            Map.of("id", 2, "title", "Java Concurrency in Practice"),
            Map.of("id", 3, "title", "Release It!"));

    /** 5 searches per rolling minute, per client IP. */
    @RateLimited(limit = 5, window = "1m")
    @GetMapping("/search")
    public List<Map<String, Object>> search(@RequestParam(defaultValue = "") String q) {
        String query = q.toLowerCase();
        return BOOKS.stream().filter(b -> b.get("title").toString().toLowerCase().contains(query)).toList();
    }

    /** Bursts of 3 reviews, refilling at 3 per minute, per API key. */
    @RateLimited(name = "reviews", limit = 3, window = "1m", algorithm = Algorithm.TOKEN_BUCKET, key = KeyBy.API_KEY)
    @PostMapping("/{id}/reviews")
    public Map<String, Object> review(@PathVariable int id, @RequestBody(required = false) String text) {
        return Map.of("book", id, "status", "review accepted");
    }

    /** Exports are expensive: each one costs 5 of the 10 permits per hour. */
    @RateLimited(name = "export", limit = 10, window = "1h", permits = 5, key = KeyBy.API_KEY)
    @GetMapping("/export")
    public List<Map<String, Object>> export() {
        return BOOKS;
    }

    /** Not limited. */
    @GetMapping("/{id}")
    public Map<String, Object> book(@PathVariable int id) {
        return BOOKS.stream().filter(b -> b.get("id").equals(id)).findFirst().orElse(Map.of());
    }
}
