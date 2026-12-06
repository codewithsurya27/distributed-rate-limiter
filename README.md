# Distributed Rate Limiter & API Gateway

A rate-limiting reverse proxy in Java 21. Several gateway instances share their limits through Redis, so a client
gets exactly its limit no matter which instance it reaches. Four algorithms, each one atomic Lua script. If Redis
goes down, a circuit breaker and a configurable fallback keep the gateway serving.

It comes in two forms:

- **A standalone gateway** in front of any HTTP service. It uses no frameworks and no runtime libraries: the HTTP
  proxy, the Redis protocol client, the connection pool, the circuit breaker and the Prometheus metrics are all in
  this repository, built on the JDK alone.
- **A Spring Boot starter.** Add one dependency to a Spring Boot 4 service and annotate endpoints with
  `@RateLimited`; it brings Actuator health and Micrometer metrics with it. See
  [Use it in a Spring Boot app](#use-it-in-a-spring-boot-app).

**Measured** (2 vCPUs, everything on one machine; details in [Results](#results)):

- **Exact shared limits.** Two instances, 1,000 concurrent requests from one client: exactly the limit allowed,
  for all four algorithms.
- **68,000–83,000 limiter decisions/s** against Redis, depending on the algorithm, at 0.35–0.45 ms p50 with 32
  threads.
- **Survives a Redis outage.** With Redis killed mid-traffic, each instance enforces its share of the limit
  locally, then recovers when Redis returns.

---

## Use it in a Spring Boot app

Add the starter (here as a project dependency; publish it to use it from another repository):

```kotlin
dependencies {
    implementation(project(":spring-boot-starter"))
}
```

Annotate endpoints:

```java
@RestController
@RequestMapping("/books")
public class BookController {

    @RateLimited(limit = 5, window = "1m")                          // 5 per rolling minute, per IP
    @GetMapping("/search")
    public List<Book> search(@RequestParam String q) { ... }

    @RateLimited(name = "reviews", limit = 3, window = "1m",
                 algorithm = Algorithm.TOKEN_BUCKET, key = KeyBy.API_KEY)
    @PostMapping("/{id}/reviews")
    public Review review(@PathVariable int id, @RequestBody String text) { ... }

    @RateLimited(name = "export", limit = 10, window = "1h", permits = 5, key = KeyBy.API_KEY)
    @GetMapping("/export")                                           // each call costs 5 of 10 per hour
    public List<Book> export() { ... }
}
```

What the starter does:

- **Wiring:** auto-configures the Redis limiter, circuit breaker and fallback from `ratelimit.*` properties. If
  those are unset, it reuses `spring.data.redis.host`, `port` and `password`.
- **Request handling:** a Spring MVC interceptor checks the limit before the controller runs. Over the limit, it
  answers `429` with `Retry-After` and the `RateLimit-*` headers.
- **Client identity:** clients are keyed by IP, API key, authenticated user (`request.getUserPrincipal()`), or one
  global allowance shared by everyone. To use something else, such as a tenant ID, declare a
  `RateLimitKeyResolver` bean.
- **Scope:** an annotation on a controller class gives all its endpoints one shared allowance; an annotation on a
  method replaces it for that endpoint.
- **Fails fast:** an invalid limit, such as `limit = 0` or a bad window, stops the application at start-up rather
  than failing on the first request.
- **Tunable without a rebuild:** change a named limit per environment, for example
  `ratelimit.overrides.reviews.limit=10`.
- **Observability:** publishes `ratelimit.requests`, `ratelimit.decision`, `ratelimit.breaker.state` and more to
  Micrometer, and reports `/actuator/health/rateLimit` as UP, DEGRADED (serving without Redis) or DOWN (failing
  closed).
- **Overridable:** every bean backs off if you define your own, and `ratelimit.enabled=false` turns it all off.

```properties
ratelimit.redis.host=redis                         # default: spring.data.redis.host, then localhost
ratelimit.backend=redis                            # or in-memory, for one instance or tests
ratelimit.resilience.failure-mode=local_fallback   # or fail_open, fail_closed
ratelimit.resilience.local-scale=0.5               # 2 instances: each enforces half during an outage
ratelimit.api-key-header=X-API-Key
```

A runnable example is in [`examples/spring-demo`](examples/spring-demo): `./gradlew :spring-demo:run`, then
`curl -i http://localhost:8090/books/search?q=java` six times.

---

## How it works

```mermaid
flowchart LR
    C[Clients] --> LB[nginx<br/>round-robin]
    LB --> G1[gateway-1]
    LB --> G2[gateway-2]
    G1 -- "EVALSHA (one atomic script per check)" --> R[(Redis)]
    G2 -- "EVALSHA" --> R
    G1 --> U[Upstream API]
    G2 --> U
    P[Prometheus] -. scrapes /_gateway/metrics .-> G1
    P -.-> G2
```

For each request, the gateway:

1. Matches the longest route prefix (`/api/orders` wins over `/`). No match → `404`.
2. Identifies the client by its `X-API-Key` (missing → `401`) or its IP address, depending on the route.
3. Runs the route's Lua script in Redis for the key `route:client`. Redis runs the whole script atomically.
4. If denied: `429 Too Many Requests` with `Retry-After`. If allowed: forwards the request upstream and streams the
   response back. Upstream down → `502`; upstream too slow → `504`.

Every response carries `RateLimit-Limit`, `RateLimit-Remaining` and `RateLimit-Reset`, plus `X-Gateway-Instance`.

```
$ curl -i -H "X-API-Key: demo" http://localhost:8080/api/reports
HTTP/1.1 429 Too Many Requests
Retry-After: 37
RateLimit-Limit: 10
RateLimit-Remaining: 0
RateLimit-Reset: 37
X-Gateway-Instance: gateway-2

{"error":"rate_limited","route":"reports","retry_after_seconds":37}
```

---

## Algorithms

| Algorithm | How it works | State per client | Accuracy | Good for |
|---|---|---|---|---|
| **Token bucket** | Bucket of `capacity` tokens refilled at a steady rate; each request takes one | 1 hash, 2 fields | Exact | APIs that should allow short bursts |
| **Fixed window** | One counter per clock-aligned window | 1 hash, 2 fields | Up to 2× the limit across a window edge | Cheap limits where bursts at the edge are fine |
| **Sliding window log** | Sorted set with a timestamp per request in the last window | 1 sorted set, up to `limit` entries | Exact | Strict limits; memory grows with the limit |
| **Sliding window counter** | Current count plus the previous window's count, weighted by its overlap | 1 hash, 3 fields | Close approximation | Smooth limits at constant memory |

All four support weighted requests (one call taking several permits) and give an exact `Retry-After`: the
time until that request would be allowed, not just the end of the window. For the sliding window counter that time
has a closed-form formula, and a test checks it against stepping the clock one millisecond at a time.

---

## Design decisions

**Atomic Lua scripts, not `GET` then `SET`.** Reading a count and then writing it back is a race: two instances
both read 99, both allow, and the limit of 100 becomes 101. `MULTI/EXEC` can't branch on a value it has read. A
Lua script runs in Redis with nothing interleaved, so read, decide and write happen as one step. The
[two-instance test](core/src/test/java/dev/ratelimit/core/redis/RedisRateLimiterTest.java) sends 1,000 concurrent
requests through two separate clients and requires exactly 100 allowed, for every algorithm.

**Redis is the clock.** Every script reads `redis.call('TIME')` instead of taking a timestamp from the gateway.
Two gateway hosts whose clocks differ by 300 ms would otherwise disagree about windows and refill.

**One key per script.** Each check touches exactly one Redis key, so the scripts work unchanged on Redis Cluster
and need no hash tags.

**Every key expires.** Each script sets a TTL equal to the time until the key's state no longer matters. A client
that stops calling leaves nothing behind, so memory scales with active clients, not with every client ever seen.

**`EVALSHA` with a `NOSCRIPT` fallback.** Calls send only the script's 40-character SHA-1. After a Redis restart
or failover the script cache is empty; the client then sends the full script once with `EVAL`, which caches it
again. A test runs `SCRIPT FLUSH` mid-sequence and checks that nothing is lost.

**Redis failures are planned for.** Every Redis call has a short timeout (200 ms by default). After 5 failures in
a row, a circuit breaker stops calling Redis for 5 seconds, then lets one trial call through. In the meantime the
route follows its failure mode:

| `limiter.failure-mode` | During an outage | Trade-off |
|---|---|---|
| `fail_open` | Allow everything | Stays available, no protection |
| `fail_closed` | Deny everything (`429`) | Stays protected, API unavailable |
| `local_fallback` (default) | Each instance enforces `limit × local-scale` in memory | With N instances and scale 1/N, the total stays near the limit |

The in-memory limiter used for the fallback runs the same algorithms step for step, including when state expires,
so behaviour doesn't change shape during an outage.

**Client identity is handled carefully.** API keys are hashed with SHA-256 before use, so keys never sit in Redis in
plain text. `X-Forwarded-For` is ignored unless `server.trust-forwarded-for=true`, because any client can set it.
Behind nginx it is trusted, and nginx *replaces* the header with the real client address rather than appending to
it, so a client can't fake one.

**No framework.** The server is the JDK's `HttpServer` with one virtual thread per request, so a slow upstream ties
up a cheap virtual thread rather than a platform thread. The Redis client speaks RESP2 over a bounded pool: the pool
never grows past its size, a caller waits at most a set time for a connection, and a connection is dropped after
any network error or timeout so a broken socket is never reused.

**A 40 ms lesson.** The first benchmark showed a 44 ms p50 even when calling the upstream directly. The JDK server
writes headers and body separately and leaves `TCP_NODELAY` off, so Nagle's algorithm waits for the client's
delayed ACK, about 40 ms per request. Setting `sun.net.httpserver.nodelay=true` took the direct path from 1,427 to
9,426 requests/s and p50 from 44 ms to 6 ms.

---

## Results

Measured with [`scripts/benchmark.sh`](scripts/benchmark.sh) on a 2-vCPU cloud VM (Intel Xeon), with Java 21 and
Redis 7.0. The load generator, both gateways, the upstream and Redis all shared those 2 vCPUs, so absolute numbers
are conservative. Rerun the script on your own machine for your own figures.

**Shared-limit accuracy:** one client, 1,000 requests per route, 64 at a time, alternating between two gateway
instances.

| Route | Algorithm | Limit | Allowed | Denied |
|---|---|---|---|---|
| `/api/orders` | Token bucket | 20 | **20** | 980 |
| `/api/search` | Sliding window log | 100 | **100** | 900 |
| `/api/reports` | Fixed window | 10 | **10** | 990 |
| `/anything` | Sliding window counter (by IP) | 60 | **60** | 940 |

**Limiter alone:** Redis decisions for 10,000 clients, 32 threads, no HTTP.

| Algorithm | Decisions/s | p50 | p99 |
|---|---|---|---|
| Token bucket | 76,475 | 0.36 ms | 2.88 ms |
| Fixed window | 79,954 | 0.36 ms | 2.47 ms |
| Sliding window log | 67,723 | 0.45 ms | 0.90 ms |
| Sliding window counter | 83,353 | 0.35 ms | 0.63 ms |

With one thread, a single decision takes about 0.05 ms (p50), so the Redis round trip is the main cost.

**End to end:** 50,000 requests from 10,000 clients, 64 at a time.

| Path | Requests/s | p50 | p95 | p99 |
|---|---|---|---|---|
| Upstream called directly | 9,426 | 5.9 ms | 14.3 ms | 20.3 ms |
| Through two gateways + Redis | 2,983 | 19.3 ms | 42.2 ms | 59.4 ms |

Going through the gateway adds a second HTTP hop and a Redis round trip, on the same two cores that are also
generating the load, so this row measures a crowded machine more than the gateway. The gateways' own histograms
put the limiter check at about 3 ms on average under that load.

**Redis outage, observed by hand:** limit 10 per minute, `local_fallback`, scale 0.5. After Redis was killed, the
next requests got `200` with `RateLimit-Remaining` counting 4…0, then `429`. Every request still took under 8 ms,
`/_gateway/health` reported `DEGRADED` with the breaker `OPEN`, and the metrics showed 5 Redis errors before the
breaker opened. Once Redis was restarted, the first request after the 2-second open period was served from Redis
again, and the breaker closed.

---

## Run it

### With Docker

```bash
docker compose up --build
```

This starts Redis, a demo upstream, two gateways (`localhost:8081`, `localhost:8082`), nginx in front of both
(`localhost:8080`), Prometheus (`localhost:9090`) and the Spring Boot demo (`localhost:8090`).

```bash
# Allowed, with rate-limit headers; repeat it and watch X-Gateway-Instance alternate
curl -i -H "X-API-Key: demo" http://localhost:8080/api/orders

# Use up the 10-per-minute limit on reports, through either instance
for i in $(seq 1 12); do
  curl -s -o /dev/null -w "%{http_code} " -H "X-API-Key: demo" http://localhost:8080/api/reports
done

curl http://localhost:8081/_gateway/health
curl http://localhost:8081/_gateway/metrics

# Watch the fallback: stop Redis, keep sending requests, then start it again
docker compose stop redis
docker compose start redis
```

### Without Docker

Needs Java 21 or later and a Redis on `localhost:6379`.

```bash
./gradlew :gateway:jar :loadtest:jar
java -cp gateway/build/libs/gateway.jar dev.ratelimit.gateway.demo.EchoServer 9000 upstream &
java -jar gateway/build/libs/gateway.jar config/gateway.properties
```

### Tests

```bash
docker compose up -d redis     # the Redis integration tests skip themselves without it
./gradlew test
```

There are 99 tests: 73 for the library and gateway, and 26 for the Spring Boot starter.

- **Algorithms:** every algorithm on a manual clock, covering limits, refill, window edges, exact `Retry-After`
  values and weighted requests.
- **Redis:** the protocol client (every reply type, error replies, timeouts, pool bounds, unreachable Redis) and all
  four scripts against a real Redis, including the two-instance exact-limit test, script cache loss and key TTLs.
- **Resilience:** the circuit breaker's states and all three failure modes.
- **Gateway:** the gateway over real HTTP, covering forwarding, headers, `401`/`404`/`413`/`429`/`502`/`504`,
  spoofed `X-Forwarded-For`, prefix stripping, metrics, health and degraded mode.
- **Spring Boot starter:** auto-configuration (defaults, back-off, Spring Redis fallback, switch-off), every
  annotation option through MockMvc, Micrometer and Actuator output, and start-up failure on an invalid limit. Two
  real Spring Boot instances on real ports share one Redis-backed limit; others check local fallback and fail-closed
  with Redis unreachable. Temporarily disabling the `429` path makes 14 of the 26 fail.

CI runs them against a Redis service container with `REQUIRE_REDIS=true`, so missing Redis fails the build rather
than skipping tests.

### Benchmark

```bash
docker compose up -d redis
./gradlew :gateway:jar :loadtest:jar
./scripts/benchmark.sh
```

---

## Configuration

Settings live in [`config/gateway.properties`](config/gateway.properties). Any setting can be overridden with an
environment variable: `GATEWAY_` plus the key in upper case with dots and dashes as underscores, for example
`GATEWAY_REDIS_HOST=redis` or `GATEWAY_ROUTE_SEARCH_LIMIT=50`.

```properties
routes=orders,search

route.orders.path=/api/orders
route.orders.upstream=http://orders-service:8080
route.orders.key=api-key                 # or ip
route.orders.algorithm=token_bucket
route.orders.capacity=20
route.orders.refill-per-second=10

route.search.path=/api/search
route.search.upstream=http://search-service:8080
route.search.strip-prefix=true           # forward /api/search/x as /x
route.search.algorithm=sliding_window_log  # or fixed_window, sliding_window_counter
route.search.limit=100
route.search.window-ms=60000
```

| Setting | Default | Meaning |
|---|---|---|
| `server.port` | 8080 | Listening port |
| `server.trust-forwarded-for` | false | Use `X-Forwarded-For` as the client IP (only behind your own proxy) |
| `upstream.timeout-ms` | 10000 | Upstream connect and response timeout |
| `upstream.max-body-bytes` | 10 MiB | Larger request bodies get `413` |
| `redis.host`, `redis.port`, `redis.password` | localhost, 6379, none | Redis connection |
| `redis.pool-size` | 64 | Most Redis connections per instance |
| `redis.timeout-ms` | 200 | Per-command timeout |
| `limiter.key-prefix` | `rl:` | Prefix for every Redis key, to share one Redis between deployments |
| `limiter.failure-mode` | local_fallback | `fail_open`, `fail_closed` or `local_fallback` |
| `limiter.local-scale` | 1.0 | Share of each limit one instance enforces alone during an outage |
| `limiter.breaker.failure-threshold` | 5 | Failures in a row before the breaker opens |
| `limiter.breaker.open-ms` | 5000 | How long the breaker stays open before a trial call |

## Metrics

`/_gateway/metrics` serves the Prometheus text format:

| Metric | Type | Labels |
|---|---|---|
| `gateway_requests_total` | counter | `route`, `outcome` (allowed, limited, unauthorized, bad_request, not_found, upstream_error, upstream_timeout) |
| `gateway_limiter_duration_seconds` | histogram | `route` |
| `gateway_upstream_duration_seconds` | histogram | `route` |
| `gateway_limiter_degraded_decisions_total` | counter | |
| `gateway_limiter_redis_errors_total` | counter | |
| `gateway_limiter_breaker_state` | gauge | 0 closed, 1 half-open, 2 open |

---

## Project layout

```
core/       Rate limiting library, usable on its own
  Policy, Decision, RateLimiter           the API
  InMemoryRateLimiter                     all four algorithms in memory (tests, fallback)
  redis/RedisRateLimiter, LuaScript       the Redis-backed limiter
  redis/RedisClient, RespConnection       RESP2 client and connection pool
  resilience/CircuitBreaker, ResilientRateLimiter
  resources/.../lua/*.lua                 one atomic script per algorithm
gateway/    The HTTP gateway: config, routing, proxying, headers, metrics, health
  demo/EchoServer                         a stand-in upstream for demos and tests
loadtest/   LoadTest (HTTP load and accuracy checks) and LimiterBenchmark (Redis only)
spring-boot-starter/
  RateLimited                             the annotation
  RateLimitAutoConfiguration              beans, conditions, back-off
  RateLimitInterceptor                    applies limits to Spring MVC endpoints
  RateLimitKeyResolver                    who the client is (IP, API key, user, global, or your own)
  MicrometerRateLimitListener, RateLimitHealthIndicator
examples/spring-demo/                     a Spring Boot service using the starter
config/     Gateway, nginx and Prometheus settings
scripts/    benchmark.sh
```

## Limitations

- HTTP/1.1 only, with no TLS termination: put it behind a TLS-terminating proxy, as in the Compose setup.
- Request bodies are buffered up to `upstream.max-body-bytes` rather than streamed. Responses are streamed.
- Connects to one Redis endpoint. Redis Cluster works for the scripts, but the client doesn't follow `MOVED`
  redirects, and there's no Sentinel support yet.
- Routes are read at start-up; changing them needs a restart.
- The sliding window counter is an estimate: it assumes requests in the previous window were spread evenly.
- The starter supports Spring MVC (servlet) applications, not WebFlux.
