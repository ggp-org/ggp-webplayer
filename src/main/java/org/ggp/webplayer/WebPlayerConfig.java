package org.ggp.webplayer;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Runtime configuration for the modernized ggp-webplayer service.
 */
public record WebPlayerConfig(
    int port,
    int maxPlayClockSeconds,
    Duration matchTtl,
    int rateLimitPerMinute,
    int trustedProxyHops,
    long maxBodyBytes,
    Set<String> hybridHosts,
    Set<String> proteusHosts,
    long maxThinkTimeMs,
    Set<String> allowedHosts
) {
    public static final int DEFAULT_PORT = 8080;
    public static final int DEFAULT_MAX_PLAY_CLOCK_SECONDS = 15;
    public static final int DEFAULT_MATCH_TTL_HOURS = 24;
    public static final int DEFAULT_RATE_LIMIT_PER_MIN = 1200;
    public static final int DEFAULT_TRUSTED_PROXY_HOPS = 1;
    public static final long DEFAULT_MAX_BODY_BYTES = 2L * 1024L * 1024L;
    public static final Set<String> DEFAULT_HYBRID_HOSTS = Set.of("0.player.ggp.org", "2.player.ggp.org");
    public static final Set<String> DEFAULT_PROTEUS_HOSTS = Set.of("3.player.ggp.org");
    public static final Set<String> DEFAULT_ALLOWED_HOSTS = Set.of(
        "player.ggp.org",
        "0.player.ggp.org",
        "1.player.ggp.org",
        "2.player.ggp.org",
        "3.player.ggp.org",
        "localhost",
        "127.0.0.1"
    );
    public static final long DEFAULT_MAX_THINK_TIME_MS = 2500L;

    public WebPlayerConfig {
        hybridHosts = hybridHosts == null ? Set.of() : Set.copyOf(hybridHosts);
        proteusHosts = proteusHosts == null ? Set.of() : Set.copyOf(proteusHosts);
        if (allowedHosts == null || allowedHosts.isEmpty()) {
            Set<String> defaults = new LinkedHashSet<>(DEFAULT_ALLOWED_HOSTS);
            defaults.addAll(hybridHosts);
            defaults.addAll(proteusHosts);
            allowedHosts = Set.copyOf(defaults);
        } else {
            Set<String> merged = new LinkedHashSet<>(allowedHosts);
            merged.addAll(hybridHosts);
            merged.addAll(proteusHosts);
            allowedHosts = Set.copyOf(merged);
        }
    }

    public WebPlayerConfig(
        int port,
        int maxPlayClockSeconds,
        Duration matchTtl,
        int rateLimitPerMinute,
        int trustedProxyHops,
        long maxBodyBytes,
        Set<String> hybridHosts,
        Set<String> proteusHosts,
        long maxThinkTimeMs
    ) {
        this(port, maxPlayClockSeconds, matchTtl, rateLimitPerMinute, trustedProxyHops, maxBodyBytes,
            hybridHosts, proteusHosts, maxThinkTimeMs, Set.of());
    }

    public WebPlayerConfig(
        int port,
        int maxPlayClockSeconds,
        Duration matchTtl,
        int rateLimitPerMinute,
        int trustedProxyHops,
        long maxBodyBytes
    ) {
        this(
            port,
            maxPlayClockSeconds,
            matchTtl,
            rateLimitPerMinute,
            trustedProxyHops,
            maxBodyBytes,
            DEFAULT_HYBRID_HOSTS,
            DEFAULT_PROTEUS_HOSTS,
            DEFAULT_MAX_THINK_TIME_MS
        );
    }

    public WebPlayerConfig(
        int port,
        int maxPlayClockSeconds,
        Duration matchTtl,
        int rateLimitPerMinute,
        int trustedProxyHops,
        long maxBodyBytes,
        Set<String> hybridHosts,
        long maxThinkTimeMs
    ) {
        this(
            port,
            maxPlayClockSeconds,
            matchTtl,
            rateLimitPerMinute,
            trustedProxyHops,
            maxBodyBytes,
            hybridHosts,
            subtractHosts(DEFAULT_PROTEUS_HOSTS, hybridHosts),
            maxThinkTimeMs
        );
    }

    private static Set<String> subtractHosts(Set<String> base, Set<String> excluded) {
        if (excluded == null || excluded.isEmpty()) {
            return base;
        }
        Set<String> filtered = new LinkedHashSet<>(base);
        filtered.removeAll(excluded);
        return Set.copyOf(filtered);
    }

    public static WebPlayerConfig fromEnv() {
        int port = parseIntEnv("PORT", DEFAULT_PORT, 1, 65535);
        int maxPlayClock = parseIntEnv("GGP_MAX_PLAY_CLOCK_SECONDS", DEFAULT_MAX_PLAY_CLOCK_SECONDS, 2, 30);
        int ttlHours = parseIntEnv("GGP_MATCH_TTL_HOURS", DEFAULT_MATCH_TTL_HOURS, 1, 168);
        int rateLimit = parseIntEnv("GGP_RATE_LIMIT_PER_MIN", DEFAULT_RATE_LIMIT_PER_MIN, 1, 100_000);
        int trustedHops = parseIntEnv("GGP_TRUSTED_PROXY_HOPS", DEFAULT_TRUSTED_PROXY_HOPS, 1, 10);
        long maxBodyBytes = parseLongEnv("GGP_MAX_BODY_BYTES", DEFAULT_MAX_BODY_BYTES, 1024L, 16L * 1024L * 1024L);
        Set<String> hybridHosts = parseHostSetEnv("GGP_HYBRID_HOSTS", DEFAULT_HYBRID_HOSTS);
        Set<String> proteusHosts = parseHostSetEnv("GGP_PROTEUS_HOSTS", DEFAULT_PROTEUS_HOSTS);
        Set<String> allowedHosts = parseHostSetEnv("GGP_ALLOWED_HOSTS", DEFAULT_ALLOWED_HOSTS);
        long maxThinkTimeMs = parseLongEnv("GGP_MAX_THINK_MS", DEFAULT_MAX_THINK_TIME_MS, 250L, 15_000L);
        return new WebPlayerConfig(
            port,
            maxPlayClock,
            Duration.ofHours(ttlHours),
            rateLimit,
            trustedHops,
            maxBodyBytes,
            hybridHosts,
            proteusHosts,
            maxThinkTimeMs,
            allowedHosts
        );
    }

    static Set<String> parseHostSet(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> parsed = new LinkedHashSet<>();
        for (String token : raw.split(",")) {
            String trimmed = token.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                int colonIdx = trimmed.indexOf(':');
                if (colonIdx > 0) {
                    trimmed = trimmed.substring(0, colonIdx);
                }
                if (!trimmed.isEmpty()) {
                    parsed.add(trimmed);
                }
            }
        }
        return Set.copyOf(parsed);
    }

    private static Set<String> parseHostSetEnv(String name, Set<String> fallback) {
        String raw = System.getenv(name);
        if (raw == null) {
            return fallback;
        }
        return parseHostSet(raw);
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
