package org.ggp.webplayer;

import external.JSON.JSONException;
import external.JSON.JSONObject;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.ggp.base.player.gamer.statemachine.StateMachineGamer;
import org.ggp.base.player.gamer.statemachine.sample.SampleSearchLightGamer;
import org.ggp.base.player.request.factory.RequestFactory;
import org.ggp.base.player.request.grammar.AbortRequest;
import org.ggp.base.player.request.grammar.Request;
import org.ggp.base.player.request.grammar.StartRequest;
import org.ggp.base.player.request.grammar.StopRequest;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.gdl.grammar.GdlPool;
import org.ggp.base.util.match.Match;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stateless GGP protocol handler backed by {@code MatchStore}.
 * <p>
 * Routes configured hosts (by default {@code 0.player.ggp.org} and {@code 2.player.ggp.org})
 * to {@link AdaptiveHybridGamer} with bounded instance-local state-machine and search caching,
 * while keeping all other hosts (including {@code 1.player.ggp.org} and {@code 3.player.ggp.org})
 * on unmodified {@link SampleSearchLightGamer} for side-by-side comparison.
 */
public final class WebPlayerService {
    private static final Logger LOG = LoggerFactory.getLogger(WebPlayerService.class);
    private static final String DEFAULT_HOST = "player.ggp.org";
    private static final int MAX_CACHED_GAMES = 6;
    private static final int MAX_CACHED_MATCH_MEMORIES = 8;

    private final MatchStore store;
    private final int maxPlayClockSeconds;
    private final Duration matchTtl;
    private final Set<String> hybridHosts;
    private final long maxThinkTimeMs;
    private final BoundedCachedStateMachine.Cache stateMachineCache;
    private final MatchSearchMemory.Cache matchSearchCache;

    public WebPlayerService(MatchStore store, int maxPlayClockSeconds, Duration matchTtl) {
        this(
            store,
            maxPlayClockSeconds,
            matchTtl,
            WebPlayerConfig.DEFAULT_HYBRID_HOSTS,
            WebPlayerConfig.DEFAULT_MAX_THINK_TIME_MS
        );
    }

    public WebPlayerService(
        MatchStore store,
        int maxPlayClockSeconds,
        Duration matchTtl,
        Set<String> hybridHosts,
        long maxThinkTimeMs
    ) {
        this.store = store;
        this.maxPlayClockSeconds = maxPlayClockSeconds;
        this.matchTtl = matchTtl;
        this.hybridHosts = hybridHosts == null ? Set.of() : Set.copyOf(hybridHosts);
        this.maxThinkTimeMs = maxThinkTimeMs;
        this.stateMachineCache = new BoundedCachedStateMachine.Cache(
            MAX_CACHED_GAMES,
            BoundedCachedStateMachine.DEFAULT_MAX_CACHED_STATES
        );
        this.matchSearchCache = new MatchSearchMemory.Cache(MAX_CACHED_MATCH_MEMORIES);
    }

    public boolean isHybridHost(String rawHost) {
        return hybridHosts.contains(normalizeHost(rawHost));
    }

    public String gamerNameForHost(String rawHost) {
        return isHybridHost(rawHost) ? "AdaptiveHybridGamer" : "SampleSearchLightGamer";
    }

    public String handleMessage(String rawHost, String rawMessage) {
        String host = normalizeHost(rawHost);
        String message = rawMessage == null ? "" : rawMessage.trim();
        if (message.isEmpty()) {
            return "ERROR: Empty request";
        }

        boolean useHybrid = hybridHosts.contains(host);
        StateMachineGamer gamer = useHybrid
            ? new AdaptiveHybridGamer(maxThinkTimeMs, stateMachineCache, null)
            : new SampleSearchLightGamer();

        try {
            Request request = new RequestFactory().create(gamer, message);
            String rawMatchId = request.getMatchId();
            if (rawMatchId == null || rawMatchId.isBlank()) {
                // INFO (and other matchless requests) require zero Datastore access.
                return request.process(System.currentTimeMillis());
            }

            String storeKey = host + "::" + rawMatchId;
            if (useHybrid) {
                ((AdaptiveHybridGamer) gamer).attachMemory(matchSearchCache.getOrCreate(storeKey));
            }

            Optional<OngoingMatchRecord> existingOpt = store.load(storeKey);
            if (existingOpt.isPresent()) {
                OngoingMatchRecord existing = existingOpt.get();
                Game game = Game.loadFromJSON(existing.gameJson());
                String clampedMatchJson = clampPlayClockJson(existing.matchJson(), maxPlayClockSeconds);
                Match match = new Match(clampedMatchJson, game, null);
                gamer.setMatch(match);
                gamer.setRoleName(GdlPool.getConstant(existing.myRole()));
                gamer.resetStateFromMatch();
            }

            String out = request.process(System.currentTimeMillis());
            Instant now = Instant.now();
            Instant expireAt = now.plus(matchTtl);

            if (existingOpt.isEmpty() && request instanceof StartRequest && gamer.getMatch() != null) {
                Match startedMatch = gamer.getMatch();
                String gameJson = startedMatch.getGame().serializeToJSON();
                String clampedMatchJson = clampPlayClockJson(startedMatch.toJSON(), maxPlayClockSeconds);
                Match clampedMatch = new Match(clampedMatchJson, startedMatch.getGame(), null);
                gamer.setMatch(clampedMatch);

                String role = gamer.getRoleName().getValue().toString();
                store.save(new OngoingMatchRecord(storeKey, clampedMatch.toJSON(), gameJson, role, now, expireAt));
                return out;
            }

            if (gamer.getMatch() == null && (request instanceof StopRequest || request instanceof AbortRequest)) {
                store.delete(storeKey);
                if (useHybrid) {
                    matchSearchCache.remove(storeKey);
                }
                return out;
            }

            if (existingOpt.isPresent() && gamer.getMatch() != null) {
                OngoingMatchRecord existing = existingOpt.get();
                String clampedMatchJson = clampPlayClockJson(gamer.getMatch().toJSON(), maxPlayClockSeconds);
                store.save(new OngoingMatchRecord(
                    storeKey,
                    clampedMatchJson,
                    existing.gameJson(),
                    existing.myRole(),
                    now,
                    expireAt
                ));
            }
            return out;
        } catch (Exception e) {
            String detail = (e.getMessage() == null || e.getMessage().isBlank())
                ? e.getClass().getSimpleName()
                : e.getMessage();
            LOG.warn("WebPlayer request failed for host {}: {}", host, detail);
            return "ERROR: " + detail;
        }
    }

    static String clampPlayClockJson(String matchJson, int maxPlayClockSeconds) throws JSONException {
        JSONObject obj = new JSONObject(matchJson);
        if (obj.has("playClock") && obj.getInt("playClock") > maxPlayClockSeconds) {
            obj.put("playClock", maxPlayClockSeconds);
        }
        return obj.toString();
    }

    public static String normalizeHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) {
            return DEFAULT_HOST;
        }
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        int colonIdx = host.indexOf(':');
        if (colonIdx > 0) {
            host = host.substring(0, colonIdx);
        }
        return host.isBlank() ? DEFAULT_HOST : host;
    }
}
