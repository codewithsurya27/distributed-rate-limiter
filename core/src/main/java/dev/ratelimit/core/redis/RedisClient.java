package dev.ratelimit.core.redis;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * A small, thread-safe Redis client with a bounded connection pool.
 *
 * <p>Connections are opened lazily, reused, and dropped after any network error so a broken socket is never handed
 * out again. A caller waits at most {@code borrowTimeout} for a free connection; the pool never grows past
 * {@code poolSize}, which protects Redis from a connection storm during a traffic spike.
 */
public final class RedisClient implements AutoCloseable {

    /**
     * @param password       empty for no AUTH
     * @param database       logical database selected on connect
     * @param connectTimeout limit for opening a TCP connection
     * @param readTimeout    limit for each reply; keep it short, since the gateway waits on it per request
     * @param poolSize       most connections open at once
     * @param borrowTimeout  how long a caller waits for a free connection
     */
    public record Config(String host, int port, String password, int database, Duration connectTimeout,
                         Duration readTimeout, int poolSize, Duration borrowTimeout) {

        public Config {
            Objects.requireNonNull(host, "host");
            if (port < 1 || port > 65535) throw new IllegalArgumentException("port out of range");
            if (poolSize < 1) throw new IllegalArgumentException("poolSize must be at least 1");
            password = password == null ? "" : password;
        }

        public static Config of(String host, int port) {
            return new Config(host, port, "", 0, Duration.ofMillis(500), Duration.ofMillis(250), 32,
                    Duration.ofMillis(250));
        }

        public Config withPoolSize(int size) {
            return new Config(host, port, password, database, connectTimeout, readTimeout, size, borrowTimeout);
        }

        public Config withTimeouts(Duration connect, Duration read) {
            return new Config(host, port, password, database, connect, read, poolSize, borrowTimeout);
        }

        public Config withPassword(String pass) {
            return new Config(host, port, pass, database, connectTimeout, readTimeout, poolSize, borrowTimeout);
        }

        public Config withBorrowTimeout(Duration timeout) {
            return new Config(host, port, password, database, connectTimeout, readTimeout, poolSize, timeout);
        }

        public Config withDatabase(int db) {
            return new Config(host, port, password, db, connectTimeout, readTimeout, poolSize, borrowTimeout);
        }
    }

    private final Config config;
    private final ArrayBlockingQueue<RespConnection> idle;
    private final Semaphore slots;
    private volatile boolean closed;

    public RedisClient(Config config) {
        this.config = config;
        this.idle = new ArrayBlockingQueue<>(config.poolSize());
        this.slots = new Semaphore(config.poolSize(), true);
    }

    public Config config() {
        return config;
    }

    /**
     * Runs one command, for example {@code execute("SET", "k", "v")}.
     *
     * @throws RedisErrorException if Redis replies with an error
     * @throws RedisException      if Redis is unreachable, slow, or the pool is exhausted
     */
    public Object execute(String... args) {
        if (closed) throw new RedisException("Client is closed");
        boolean acquired;
        try {
            acquired = slots.tryAcquire(config.borrowTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RedisException("Interrupted while waiting for a connection", e);
        }
        if (!acquired) throw new RedisException("No Redis connection free within " + config.borrowTimeout().toMillis() + " ms");

        RespConnection connection = null;
        boolean reusable = false;
        try {
            connection = idle.poll();
            if (connection == null) connection = open();
            Object reply = connection.command(args);
            reusable = true;
            return reply;
        } catch (RedisErrorException e) {
            reusable = true; // an error reply leaves the connection in a clean state
            throw e;
        } catch (IOException e) {
            throw new RedisException("Redis command " + args[0] + " failed: " + e.getMessage(), e);
        } catch (RedisException e) {
            throw e;
        } catch (RuntimeException e) {
            // A reply we could not parse: the connection's position in the stream is unknown, so drop it.
            throw new RedisException("Redis command " + args[0] + " returned an unreadable reply", e);
        } finally {
            if (connection != null) {
                if (reusable && !closed && idle.offer(connection)) {
                    // returned to the pool
                } else {
                    connection.close();
                }
            }
            slots.release();
        }
    }

    /** True if Redis answers PING. Never throws. */
    public boolean ping() {
        try {
            return "PONG".equals(execute("PING"));
        } catch (RedisException e) {
            return false;
        }
    }

    /** Connections currently idle in the pool. For tests and metrics. */
    public int idleConnections() {
        return idle.size();
    }

    private RespConnection open() throws IOException {
        RespConnection connection = new RespConnection(config.host(), config.port(),
                (int) config.connectTimeout().toMillis(), (int) config.readTimeout().toMillis());
        try {
            if (!config.password().isEmpty()) connection.command("AUTH", config.password());
            if (config.database() != 0) connection.command("SELECT", Integer.toString(config.database()));
            return connection;
        } catch (IOException | RuntimeException e) {
            connection.close();
            throw e;
        }
    }

    @Override
    public void close() {
        closed = true;
        RespConnection connection;
        while ((connection = idle.poll()) != null) connection.close();
    }
}
