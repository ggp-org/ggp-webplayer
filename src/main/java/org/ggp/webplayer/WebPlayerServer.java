package org.ggp.webplayer;

import com.google.cloud.datastore.Datastore;
import io.javalin.Javalin;
import io.javalin.http.Context;
import java.time.Duration;
import java.util.Map;
import org.ggp.cloud.datastore.DatastoreClients;
import org.ggp.cloud.security.RateLimiter;
import org.ggp.cloud.web.SecurityHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Modernized Java 21 / Javalin 6 server for {@code player.ggp.org} and {@code 0..3.player.ggp.org}.
 * Uses streaming body reading (supports chunked transfer encoding without Content-Length)
 * and keeps plain HTTP working for legacy {@code ggp-base} TCP clients.
 */
public final class WebPlayerServer {
    private static final Logger LOG = LoggerFactory.getLogger(WebPlayerServer.class);

    private final WebPlayerConfig config;
    private final WebPlayerService service;
    private final RateLimiter rateLimiter;

    public WebPlayerServer(WebPlayerConfig config, WebPlayerService service) {
        this.config = config;
        this.service = service;
        this.rateLimiter = new RateLimiter(config.rateLimitPerMinute(), Duration.ofMinutes(1));
    }

    public Javalin createApp() {
        Javalin app = Javalin.create(javalinConfig -> {
            javalinConfig.showJavalinBanner = false;
            javalinConfig.http.maxRequestSize = config.maxBodyBytes();
        });

        app.options("/*", ctx -> {
            applyCorsAndDefaultHeaders(ctx);
            ctx.status(204);
        });

        app.get("/health", ctx -> {
            applyCorsAndDefaultHeaders(ctx);
            ctx.contentType("application/json; charset=utf-8")
                .result("{\"status\":\"ok\",\"service\":\"ggp-webplayer\"}");
        });

        app.get("/robots.txt", ctx -> {
            applyCorsAndDefaultHeaders(ctx);
            ctx.contentType("text/plain; charset=utf-8")
                .result("User-agent: *\nDisallow: /\n");
        });

        app.get("/", this::handleGetInfo);
        app.get("/*", this::handleGetInfo);

        app.post("/", this::handlePostRequest);
        app.post("/*", this::handlePostRequest);

        app.exception(Exception.class, (e, ctx) -> {
            LOG.error("Unhandled error on {}", ctx.path(), e);
            applyDefaultHeaders(ctx);
            ctx.status(500).contentType("text/acl; charset=utf-8")
                .result("nil\n");
        });

        return app;
    }

    private void handleGetInfo(Context ctx) {
        applyCorsAndDefaultHeaders(ctx);
        if (!checkRateLimit(ctx)) {
            return;
        }
        String normalizedHost = resolveAllowedHost(ctx);
        String gamerName = service.gamerNameForHost(normalizedHost);
        ctx.status(200)
            .contentType("text/plain; charset=utf-8")
            .result("GGP WebPlayer (" + gamerName + "). Send GGP protocol requests via HTTP POST to /. Host: "
                + normalizedHost + "\n");
    }

    private void handlePostRequest(Context ctx) {
        applyDefaultHeaders(ctx);
        if (!checkRateLimit(ctx)) {
            return;
        }
        String host = resolveAllowedHost(ctx);
        String body = ctx.body();
        String response = service.handleMessage(host, body);
        ctx.status(200)
            .contentType("text/acl; charset=utf-8")
            .result(response + "\n");
    }

    private String resolveAllowedHost(Context ctx) {
        String hostHeader = ctx.header("Host");
        String raw = (hostHeader != null && !hostHeader.isBlank()) ? hostHeader : ctx.host();
        String normalized = WebPlayerService.normalizeHost(raw);
        if (config.allowedHosts().contains(normalized)) {
            return normalized;
        }
        return "player.ggp.org";
    }

    private boolean checkRateLimit(Context ctx) {
        String ip = RateLimiter.extractClientIp(
            ctx.header("X-Forwarded-For"),
            ctx.req().getRemoteAddr(),
            config.trustedProxyHops()
        );
        RateLimiter.Decision decision = rateLimiter.check(ip);
        ctx.header("X-RateLimit-Remaining", String.valueOf(decision.remaining()));
        if (!decision.allowed()) {
            ctx.header("Retry-After", String.valueOf(decision.retryAfterSeconds()));
            ctx.status(429).contentType("text/plain; charset=utf-8")
                .result("busy\n");
            return false;
        }
        return true;
    }

    private static void applyDefaultHeaders(Context ctx) {
        applyHeaders(ctx, SecurityHeaders.apiDefaults());
        ctx.header("X-Robots-Tag", "noindex, nofollow");
    }

    private static void applyCorsAndDefaultHeaders(Context ctx) {
        applyDefaultHeaders(ctx);
        applyHeaders(ctx, SecurityHeaders.publicReadOnlyCorsHeaders());
    }

    private static void applyHeaders(Context ctx, Map<String, String> headers) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            ctx.header(entry.getKey(), entry.getValue());
        }
    }

    public static void main(String[] args) {
        WebPlayerConfig config = WebPlayerConfig.fromEnv();
        Datastore datastore = DatastoreClients.createDefault();
        MatchStore store = new DatastoreMatchStore(datastore);
        WebPlayerService service = new WebPlayerService(
            store,
            config.maxPlayClockSeconds(),
            config.matchTtl(),
            config.hybridHosts(),
            config.proteusHosts(),
            config.maxThinkTimeMs()
        );
        WebPlayerServer server = new WebPlayerServer(config, service);
        LOG.info(
            "Starting ggp-webplayer on port {} (maxPlayClockSeconds={}, maxThinkTimeMs={}, ttlHours={}, hybridHosts={}, proteusHosts={})",
            config.port(),
            config.maxPlayClockSeconds(),
            config.maxThinkTimeMs(),
            config.matchTtl().toHours(),
            config.hybridHosts(),
            config.proteusHosts()
        );
        server.createApp().start(config.port());
    }
}
