package org.ggp.webplayer;

import java.time.Duration;

/**
 * Runtime configuration for the modernized ggp-webplayer service.
 */
public record WebPlayerConfig(
    int port,
    int maxPlayClockSeconds,
    Duration matchTtl,
    int rateLimitPerMinute,
    int trustedProxyHops,
    long maxBodyBytes
) {
    public static final int DEFAULT_PORT = 8080;
    public static final int DEFAULT_MAX_PLAY_CLOCK_SECONDS = 15;
    public static final int DEFAULT_MATCH_TTL_HOURS = 24;
    public static final int DEFAULT_RATE_LIMIT_PER_MIN = 120;
    public static final int DEFAULT_TRUSTED_PROXY_HOPS = 1;
    public static final long DEFAULT_MAX_BODY_BYTES = 2L * 1024L * 1024L;

    public static WebPlayerConfig fromEnv() {
        int port = parseIntEnv("PORT", DEFAULT_PORT, 1, 65535);
        int maxPlayClock = parseIntEnv("GGP_MAX_PLAY_CLOCK_SECONDS", DEFAULT_MAX_PLAY_CLOCK_SECONDS, 2, 30);
        int ttlHours = parseIntEnv("GGP_MATCH_TTL_HOURS", DEFAULT_MATCH_TTL_HOURS, 1, 168);
        int rateLimit = parseIntEnv("GGP_RATE_LIMIT_PER_MIN", DEFAULT_RATE_LIMIT_PER_MIN, 1, 100_000);
        int trustedHops = parseIntEnv("GGP_TRUSTED_PROXY_HOPS", DEFAULT_TRUSTED_PROXY_HOPS, 1, 10);
        long maxBodyBytes = parseLongEnv("GGP_MAX_BODY_BYTES", DEFAULT_MAX_BODY_BYTES, 1024L, 16L * 1024L * 1024L);
        return new WebPlayerConfig(
            port,
            maxPlayClock,
            Duration.ofHours(ttlHours),
            rateLimit,
            trustedHops,
            maxBodyBytes
        );
    }

    private static int parseIntEnv(String name, int fallback, int min, int max) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parseLongEnv(String name, long fallback, long min, long max) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
