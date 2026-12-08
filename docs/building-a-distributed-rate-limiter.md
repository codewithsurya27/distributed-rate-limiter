# How I built a rate limiter that never lets request 101 through

Rate limiting looks like a counter: count requests, refuse the ones over the limit. With one server, it is.
With several servers behind a load balancer, it turns into a distributed-systems problem: they have to agree on one
count, they don't share a clock, and the store they share can go down.

I built a [distributed rate limiter](https://github.com/codewithsurya27/distributed-rate-limiter) in Java 21 to work
through those problems properly. This post covers the decisions that mattered, and one bug that cost 40 ms per
request.

## The goal

Several gateway instances sit behind nginx. A client gets, say, 100 requests a minute, and it must get exactly
100, no matter which instance each request lands on. Not 101, not "about 100".

So the count has to live somewhere shared. I used Redis: it's fast, single-threaded per command, and already in
most stacks.

## Attempt one: GET, then SET

The obvious version:

1. `GET count`
2. If it's below the limit, allow the request and `SET count count+1`.

It's wrong as soon as two instances run it at the same time. Both read 99, both decide "allowed", and both write
100. Two requests got through on one slot, so the limit of 100 becomes 101. Under real load this isn't a rare edge
case; it happens constantly.

`INCR` fixes plain counting, because it's atomic, but real algorithms need more than one step. A token bucket has
to read its tokens, refill them based on elapsed time, decide, and write back. `MULTI/EXEC` can batch commands, but
it can't branch on a value it has just read.

## The fix: one Lua script per decision

Redis runs a Lua script to completion with no other command in between. So the whole read, decide and write
becomes one atomic step. Here's the fixed-window version, close to what's in the repo:

```lua
local limit   = tonumber(ARGV[1])
local size    = tonumber(ARGV[2])   -- window length in ms
local permits = tonumber(ARGV[3])

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local index = math.floor(now / size)

local state = redis.call('HMGET', KEYS[1], 'w', 'c')
local count = 0
if tonumber(state[1]) == index then count = tonumber(state[2]) or 0 end

local reset = (index + 1) * size - now
if count + permits <= limit then
  count = count + permits
  redis.call('HSET', KEYS[1], 'w', string.format('%d', index), 'c', count)
  redis.call('PEXPIRE', KEYS[1], reset)
  return { 1, limit - count, 0, reset }
end
return { 0, limit - count, reset, reset }
```

Two gateways calling this at the same moment are simply run one after the other. The first gets the last slot;
the second is told exactly how long to wait.

To prove it rather than assume it, there's a test that starts two separate Redis clients, as if they were two
gateway instances, and fires 1,000 concurrent requests at one key with a limit of 100. It requires **exactly** 100
allowed, for every algorithm. In an end-to-end run through two real gateway processes, all four algorithms let
through exactly their limit out of 1,000 requests.

## Three smaller decisions that mattered

**Redis is the clock.** Notice `redis.call('TIME')` in the script. If each gateway passed in its own timestamp, two
machines whose clocks differ by 300 ms would disagree about which window a request belongs to and how many tokens
have refilled. Using the Redis server's time gives every instance the same clock.

**One key per script.** Every check touches exactly one Redis key. That keeps the scripts compatible with Redis
Cluster, where a script may only touch keys on one node.

**Every key expires.** Each script sets a TTL for when its state stops mattering, such as the end of the window. A
client that stops calling leaves nothing behind, so memory grows with active clients, not with every client ever seen.

## Four algorithms, four trade-offs

I implemented all four common algorithms, because each makes a different trade:

| Algorithm | Accuracy | Memory per client | Good for |
|---|---|---|---|
| Token bucket | Exact | 2 fields | APIs that should allow short bursts |
| Fixed window | Up to 2× the limit at a window edge | 2 fields | Cheap limits where edge bursts are fine |
| Sliding window log | Exact | One entry per request in the window | Strict limits |
| Sliding window counter | Close approximation | 3 fields | Smooth limits in constant memory |

The fixed window's weakness is easy to show: 100 requests at 11:59:59.9 and 100 more at 12:00:00.0 are both
allowed, which is 200 in a tenth of a second. There's a test that documents this on purpose, so the trade-off stays
visible.

Every algorithm also returns an exact `Retry-After`: the time until *this* request would fit, not just "the end of
the window". For the sliding window counter that needed a closed-form formula. A test checks it against stepping a
fake clock forward one millisecond at a time until the request is allowed.

## When Redis goes down

A shared store is a shared point of failure. If every request waits 200 ms for a Redis timeout during an outage,
the rate limiter becomes the outage.

So the Redis call sits behind a circuit breaker:

```java
if (breaker.tryAcquirePermission()) {
    try {
        Decision decision = shared.tryAcquire(key, policy, permits);
        breaker.onSuccess();
        return decision;
    } catch (RedisException e) {
        breaker.onFailure();      // 5 failures in a row: stop calling Redis for a while
    }
}
return degraded(key, policy, permits);
```

After 5 failures in a row, the breaker opens and requests skip Redis entirely. After a few seconds it lets one trial
call through, and closes again if that succeeds.

What "degraded" means is a configured choice, because there's no single right answer:

- **Fail open:** allow everything. You stay available but unprotected.
- **Fail closed:** deny everything. You stay protected, but the API is effectively down.
- **Local fallback** (the default): each instance enforces its own share of the limit in memory. With two
  instances, each allows half, so the total stays close to the real limit.

The in-memory fallback runs the same algorithms as the Lua scripts, step for step, so limits keep the same shape
during an outage. I tested it by killing Redis mid-traffic. Requests kept being answered in under 8 ms, each
instance counted down its half of the limit, and health reported `DEGRADED`. When Redis came back, the breaker's
trial call succeeded and everything returned to the shared limit.

## The 40 ms bug

My first benchmark looked terrible: a p50 of 44 ms, even when calling the test upstream **directly**, without the
gateway at all.

A flat 40-something milliseconds is a classic signature: **Nagle's algorithm meeting delayed ACKs**. The JDK's
built-in HTTP server writes a response in two parts, the headers and then the body. With `TCP_NODELAY` off, which
is the JDK server's default, the kernel holds the second small write until the first is acknowledged. The client
delays its ACK by up to about 40 ms, hoping to piggyback it on data. Each side waits for the other.

The fix is one line, set before the first server is created:

```java
System.setProperty("sun.net.httpserver.nodelay", "true");
```

Direct calls went from **1,427 to 9,426 requests a second**, and p50 dropped from **44 ms to 6 ms**. The lesson I
took away: when latency sits at a suspiciously round number, suspect the network stack before your own code.

## Results

All measured on a 2-vCPU machine, with the load generator, both gateways, the upstream and Redis sharing those two
cores, so the numbers are conservative:

- **Exact shared limits:** 20 of 20, 100 of 100, 10 of 10 and 60 of 60 allowed, one route per algorithm, each from
  1,000 concurrent requests alternating between two instances.
- **The limiter alone:** 68,000 to 83,000 decisions a second depending on the algorithm, about 0.35–0.45 ms at p50
  with 32 threads.
- **99 automated tests**, run in CI against a real Redis, including two real Spring Boot instances sharing one limit.

## Using it

The core library is framework-free. I also packaged it as a Spring Boot starter, so in a Spring service it's one
annotation:

```java
@RateLimited(limit = 100, window = "1m", key = KeyBy.API_KEY)
@GetMapping("/search")
public List<Result> search(@RequestParam String q) { ... }
```

The starter wires up Redis, the circuit breaker, Micrometer metrics and an Actuator health check. An invalid limit
stops the application at start-up instead of failing on the first request.

## What I'd do next

- Follow Redis Cluster `MOVED` redirects in the client, so it can run against a full cluster, not just one endpoint.
- Stream request bodies instead of buffering them in the gateway.
- Add a Grafana dashboard on top of the Prometheus metrics.

The code, tests and benchmark script are on
[GitHub](https://github.com/codewithsurya27/distributed-rate-limiter). If you've solved this differently, I'd like
to hear how.
