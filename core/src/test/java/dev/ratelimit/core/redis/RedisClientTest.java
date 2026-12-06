package dev.ratelimit.core.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedisClientTest {

    private RedisClient client;
    private String prefix;

    @BeforeEach
    void setUp() {
        client = RedisTestSupport.connect();
        prefix = RedisTestSupport.uniquePrefix();
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            RedisTestSupport.deleteKeys(client, prefix);
            client.close();
        }
    }

    @Test
    void mapsEveryReplyType() {
        assertEquals("OK", client.execute("SET", prefix + "a", "hello"));
        assertEquals("hello", client.execute("GET", prefix + "a"));
        assertNull(client.execute("GET", prefix + "missing"));
        assertEquals(1L, client.execute("INCR", prefix + "n"));
        client.execute("RPUSH", prefix + "list", "x", "y");
        assertEquals(List.of("x", "y"), client.execute("LRANGE", prefix + "list", "0", "-1"));
    }

    @Test
    void handlesUnicodeAndBinarySafeLengths() {
        String value = "₹ नमस्ते \r\n with CRLF inside";
        client.execute("SET", prefix + "u", value);
        assertEquals(value, client.execute("GET", prefix + "u"));
    }

    @Test
    void errorReplyThrowsButKeepsTheConnection() {
        RedisErrorException e = assertThrows(RedisErrorException.class, () -> client.execute("NOT_A_COMMAND"));
        assertEquals("ERR", e.code());
        assertTrue(client.ping());
        assertEquals(1, client.idleConnections(), "the same connection was reused");
    }

    @Test
    void reusesConnectionsAndStaysWithinThePool() throws Exception {
        // 1,000 callers share 4 connections, so most of them queue. Give them ample time, since Redis in Docker
        // Desktop can be much slower per command than a local Redis; the point here is reuse, not speed.
        RedisClient small = new RedisClient(RedisClient.Config.of(RedisTestSupport.HOST, RedisTestSupport.PORT)
                .withPoolSize(4).withBorrowTimeout(Duration.ofSeconds(30)));
        List<Future<Object>> calls = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 1000; i++) calls.add(pool.submit(() -> small.execute("INCR", prefix + "counter")));
        }
        for (Future<Object> call : calls) call.get(); // surfaces any failed call instead of a bare count
        assertEquals("1000", small.execute("GET", prefix + "counter"));
        assertTrue(small.idleConnections() <= 4);
        small.close();
    }

    @Test
    void unreachableRedisFailsFast() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        RedisClient dead = new RedisClient(RedisClient.Config.of("127.0.0.1", closedPort)
                .withTimeouts(Duration.ofMillis(200), Duration.ofMillis(200)));
        long start = System.nanoTime();
        assertThrows(RedisException.class, () -> dead.execute("PING"));
        assertFalse(dead.ping());
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(2).toNanos());
        dead.close();
    }

    @Test
    void slowReplyTimesOut() {
        RedisClient impatient = new RedisClient(RedisClient.Config.of(RedisTestSupport.HOST, RedisTestSupport.PORT)
                .withTimeouts(Duration.ofMillis(200), Duration.ofMillis(100)));
        // BLPOP on an empty list blocks for 1 s on the server, longer than the 100 ms read timeout.
        assertThrows(RedisException.class, () -> impatient.execute("BLPOP", prefix + "empty", "1"));
        assertEquals(0, impatient.idleConnections(), "a timed-out connection is dropped, not reused");
        assertTrue(impatient.ping());
        impatient.close();
    }
}
