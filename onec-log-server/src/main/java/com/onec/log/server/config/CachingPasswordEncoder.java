package com.onec.log.server.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * A {@link PasswordEncoder} decorator that caches {@link #matches(CharSequence, String)} results
 * to avoid repeated BCrypt computation on every HTTP request.
 *
 * <p>The cache key is a SHA-256 hash of {@code rawPassword + ":" + encodedPassword},
 * so the raw password is never stored in the cache.
 */
final class CachingPasswordEncoder implements PasswordEncoder {

    private final PasswordEncoder delegate;
    private final Cache<String, Boolean> cache;

    CachingPasswordEncoder(PasswordEncoder delegate) {
        this.delegate = delegate;
        this.cache = Caffeine.newBuilder()
                .maximumSize(100)
                .expireAfterWrite(Duration.ofSeconds(60))
                .build();
    }

    @Override
    public String encode(CharSequence rawPassword) {
        return delegate.encode(rawPassword);
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
        String cacheKey = computeCacheKey(rawPassword, encodedPassword);
        Boolean cached = cache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }
        boolean result = delegate.matches(rawPassword, encodedPassword);
        if (result) {
            cache.put(cacheKey, result);
        }
        return result;
    }

    private static String computeCacheKey(CharSequence rawPassword, String encodedPassword) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(rawPassword.toString().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) ':');
            digest.update(encodedPassword.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
