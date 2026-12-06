package dev.ratelimit.spring;

import jakarta.servlet.http.HttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.util.HexFormat;

/**
 * Identifies clients by IP, API key, user or not at all, following {@link RateLimited#key()}.
 * API keys are hashed, so they never reach Redis in plain text.
 */
public class DefaultRateLimitKeyResolver implements RateLimitKeyResolver {

    private static final int MAX_API_KEY_LENGTH = 256;

    private final String apiKeyHeader;

    public DefaultRateLimitKeyResolver(String apiKeyHeader) {
        this.apiKeyHeader = apiKeyHeader;
    }

    @Override
    public String resolve(HttpServletRequest request, RateLimited limit) {
        return switch (limit.key()) {
            case IP -> "ip:" + request.getRemoteAddr();
            case API_KEY -> {
                String key = request.getHeader(apiKeyHeader);
                if (key == null || key.isBlank() || key.length() > MAX_API_KEY_LENGTH) yield null;
                yield "key:" + sha256(key.trim());
            }
            case USER -> {
                Principal user = request.getUserPrincipal();
                yield user == null ? null : "user:" + user.getName();
            }
            case GLOBAL -> "global";
        };
    }

    public String apiKeyHeader() {
        return apiKeyHeader;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
