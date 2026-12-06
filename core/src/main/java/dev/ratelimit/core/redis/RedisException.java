package dev.ratelimit.core.redis;

/** Redis could not be reached, timed out, or the connection failed mid-command. */
public class RedisException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RedisException(String message) {
        super(message);
    }

    public RedisException(String message, Throwable cause) {
        super(message, cause);
    }
}
