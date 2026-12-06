package dev.ratelimit.core.redis;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * A Lua script run atomically inside Redis.
 *
 * <p>Calls use {@code EVALSHA}, sending only the 40-character hash. If Redis has lost the script (after a restart,
 * failover or {@code SCRIPT FLUSH}), it answers {@code NOSCRIPT}, and the call is retried once with the full
 * source via {@code EVAL}, which also caches it again.
 */
public final class LuaScript {

    private final String name;
    private final String source;
    private final String sha;

    public LuaScript(String name, String source) {
        this.name = name;
        this.source = source;
        this.sha = sha1(source);
    }

    /** Loads a script from the classpath. */
    public static LuaScript fromResource(String path) {
        try (InputStream in = LuaScript.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("Missing Lua script " + path);
            String name = path.substring(path.lastIndexOf('/') + 1);
            return new LuaScript(name, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String name() {
        return name;
    }

    public String sha() {
        return sha;
    }

    /** Runs the script on one key. */
    public Object run(RedisClient redis, String key, String... args) {
        // EVALSHA <sha> 1 <key> <args...>
        String[] command = new String[4 + args.length];
        command[0] = "EVALSHA";
        command[1] = sha;
        command[2] = "1";
        command[3] = key;
        System.arraycopy(args, 0, command, 4, args.length);
        try {
            return redis.execute(command);
        } catch (RedisErrorException e) {
            if (!"NOSCRIPT".equals(e.code())) throw e;
            command[0] = "EVAL";
            command[1] = source;
            return redis.execute(command);
        }
    }

    private static String sha1(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 is not available", e);
        }
    }
}
