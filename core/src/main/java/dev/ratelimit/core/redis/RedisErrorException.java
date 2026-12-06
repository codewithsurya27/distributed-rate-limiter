package dev.ratelimit.core.redis;

/** Redis answered with an error reply (for example {@code NOSCRIPT} or {@code WRONGTYPE}). The connection is fine. */
public class RedisErrorException extends RedisException {

    private static final long serialVersionUID = 1L;

    public RedisErrorException(String message) {
        super(message);
    }

    /** The error code: the first word of the reply, such as {@code NOSCRIPT}. */
    public String code() {
        String message = getMessage();
        int space = message.indexOf(' ');
        return space < 0 ? message : message.substring(0, space);
    }
}
