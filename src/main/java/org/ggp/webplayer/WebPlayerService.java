package org.ggp.webplayer;

import external.JSON.JSONArray;
import external.JSON.JSONException;
import external.JSON.JSONObject;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.ggp.base.player.event.PlayerTimeEvent;
import org.ggp.base.player.gamer.statemachine.StateMachineGamer;
import org.ggp.base.player.gamer.statemachine.sample.SampleSearchLightGamer;
import org.ggp.base.player.request.factory.RequestFactory;
import org.ggp.base.player.request.grammar.AbortRequest;
import org.ggp.base.player.request.grammar.PlayRequest;
import org.ggp.base.player.request.grammar.Request;
import org.ggp.base.player.request.grammar.StartRequest;
import org.ggp.base.player.request.grammar.StopRequest;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.gdl.factory.GdlFactory;
import org.ggp.base.util.gdl.grammar.GdlPool;
import org.ggp.base.util.gdl.grammar.GdlTerm;
import org.ggp.base.util.match.Match;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.StateMachine;
import org.ggp.base.util.symbol.factory.SymbolFactory;
import org.ggp.base.util.symbol.grammar.Symbol;
import org.ggp.base.util.symbol.grammar.SymbolAtom;
import org.ggp.base.util.symbol.grammar.SymbolList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stateless GGP protocol handler backed by {@code MatchStore}.
 * <p>
 * Supports 3-way A/B routing across subdomains:
 * <ul>
 *   <li>{@code proteusHosts} (default {@code 3.player.ggp.org}): {@link ProteusGamer} with isolated caches.</li>
 *   <li>{@code hybridHosts} (default {@code 0.player.ggp.org}, {@code 2.player.ggp.org}): {@link AdaptiveHybridGamer}.</li>
 *   <li>All other hosts (including {@code 1.player.ggp.org} and {@code player.ggp.org}): unmodified {@link SampleSearchLightGamer}.</li>
 * </ul>
 *
 * <p>Coordinates {@link GdlPool#drainPool()} with a read/write lock so concurrent requests never
 * race with cache/pool reclamation while keeping F1 heap usage bounded under scrambled GDL matches.
 */
public final class WebPlayerService {
    private static final Logger LOG = LoggerFactory.getLogger(WebPlayerService.class);
    private static final String DEFAULT_HOST = "player.ggp.org";
    private static final int MAX_CACHED_GAMES = 2;
    private static final int MAX_PARSED_GAMES = 32;
    private static final int MAX_CACHED_MATCH_MEMORIES = 3;
    private static final int MAX_RETRY_MOVES_CACHED = 128;
    private static final double OLD_GEN_RECLAIM_THRESHOLD = 0.78;
    private static final double TERMINAL_OLD_GEN_RECLAIM_THRESHOLD = 0.60;
    private static final double FALLBACK_HEAP_RECLAIM_THRESHOLD = 0.85;
    private static final long RECLAIM_COOLDOWN_MS = 30_000L;
    private static final long OUT_OF_ORDER_POLL_INTERVAL_MS = 100L;
    private static final long MAX_OUT_OF_ORDER_WAIT_MS = 1_200L;

    private record CachedRetryMove(int stepCount, String move) {}

    private final MatchStore store;
    private final int maxPlayClockSeconds;
    private final Duration matchTtl;
    private final Set<String> hybridHosts;
    private final Set<String> proteusHosts;
    private final long maxThinkTimeMs;
    private final BoundedCachedStateMachine.Cache stateMachineCache;
    private final MatchSearchMemory.Cache matchSearchCache;
    private final ProteusGameProfile.Cache proteusProfileCache;
    private final ProteusMatchMemory.Cache proteusMatchCache;
    private final Map<String, Game> parsedGameCache = Collections.synchronizedMap(
        new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Game> eldest) {
                return size() > MAX_PARSED_GAMES;
            }
        }
    );
    private final ConcurrentHashMap<String, CachedRetryMove> retryMoveCache = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock gdlPoolLock = new ReentrantReadWriteLock();
    private final AtomicLong lastReclaimAtMs = new AtomicLong(0L);

    public WebPlayerService(MatchStore store, int maxPlayClockSeconds, Duration matchTtl) {
        this(
            store,
            maxPlayClockSeconds,
            matchTtl,
            WebPlayerConfig.DEFAULT_HYBRID_HOSTS,
            WebPlayerConfig.DEFAULT_PROTEUS_HOSTS,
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
        this(store, maxPlayClockSeconds, matchTtl, hybridHosts, Set.of(), maxThinkTimeMs);
    }

    public WebPlayerService(
        MatchStore store,
        int maxPlayClockSeconds,
        Duration matchTtl,
        Set<String> hybridHosts,
        Set<String> proteusHosts,
        long maxThinkTimeMs
    ) {
        this.store = store;
        this.maxPlayClockSeconds = maxPlayClockSeconds;
        this.matchTtl = matchTtl;
        this.hybridHosts = hybridHosts == null ? Set.of() : Set.copyOf(hybridHosts);
        this.proteusHosts = proteusHosts == null ? Set.of() : Set.copyOf(proteusHosts);
        this.maxThinkTimeMs = maxThinkTimeMs;
        this.stateMachineCache = new BoundedCachedStateMachine.Cache(
            MAX_CACHED_GAMES,
            BoundedCachedStateMachine.DEFAULT_MAX_CACHED_STATES
        );
        this.matchSearchCache = new MatchSearchMemory.Cache(MAX_CACHED_MATCH_MEMORIES);
        this.proteusProfileCache = new ProteusGameProfile.Cache(
            ProteusGameProfile.DEFAULT_MAX_CACHED_GAMES,
            ProteusGameProfile.DEFAULT_MAX_CACHED_STATES
        );
        this.proteusMatchCache = new ProteusMatchMemory.Cache(MAX_CACHED_MATCH_MEMORIES);
    }

    public boolean isProteusHost(String rawHost) {
        return proteusHosts.contains(normalizeHost(rawHost));
    }

    public boolean isHybridHost(String rawHost) {
        String host = normalizeHost(rawHost);
        return !proteusHosts.contains(host) && hybridHosts.contains(host);
    }

    public String gamerNameForHost(String rawHost) {
        if (isProteusHost(rawHost)) {
            return "ProteusGamer";
        }
        return isHybridHost(rawHost) ? "AdaptiveHybridGamer" : "SampleSearchLightGamer";
    }

    public String handleMessage(String rawHost, String rawMessage) {
        long requestReceivedAtMs = System.currentTimeMillis();
        String host = normalizeHost(rawHost);
        String message = rawMessage == null ? "" : rawMessage.trim();
        if (message.isEmpty()) {
            return "nil";
        }

        boolean useProteus = proteusHosts.contains(host);
        boolean useHybrid = !useProteus && hybridHosts.contains(host);
        boolean hitOom = false;
        boolean isTerminalRequest = false;
        String response;

        gdlPoolLock.readLock().lock();
        try {
            StateMachineGamer gamer;
            if (useProteus) {
                gamer = new ProteusGamer(maxThinkTimeMs, proteusProfileCache, null);
            } else if (useHybrid) {
                gamer = new AdaptiveHybridGamer(maxThinkTimeMs, stateMachineCache, null);
            } else {
                gamer = new SampleSearchLightGamer();
            }

            Optional<String> previewResult = tryHandlePreviewRequest(gamer, message, requestReceivedAtMs, maxStartClockSeconds());
            if (previewResult.isPresent()) {
                return previewResult.get();
            }

            String effectiveMessage = clampIncomingStartOrPreviewClock(message, maxStartClockSeconds());
            Request request = new RequestFactory().create(gamer, effectiveMessage);
            isTerminalRequest = (request instanceof StopRequest || request instanceof AbortRequest);
            String rawMatchId = request.getMatchId();
            if (rawMatchId == null || rawMatchId.isBlank()) {
                // INFO (and other matchless requests) require zero Datastore access.
                return request.process(requestReceivedAtMs);
            }

            String storeKey = host + "::" + rawMatchId;
            if (useProteus) {
                ((ProteusGamer) gamer).attachMemory(proteusMatchCache.getOrCreate(storeKey));
            } else if (useHybrid) {
                ((AdaptiveHybridGamer) gamer).attachMemory(matchSearchCache.getOrCreate(storeKey));
            }

            Optional<OngoingMatchRecord> existingOpt = store.load(storeKey);
            if (existingOpt.isPresent()) {
                if (request instanceof StartRequest) {
                    OngoingMatchRecord existing = existingOpt.get();
                    String requestedRole = extractStartRole(effectiveMessage);
                    if (!requestedRole.isEmpty() && existing.myRole().equalsIgnoreCase(requestedRole) && existing.stepCount() == 0) {
                        return "ready";
                    }
                    LOG.warn("Rejecting duplicate START for active match {} (storedRole={}, requestedRole={}, step={})",
                        storeKey, existing.myRole(), requestedRole, existing.stepCount());
                    return "busy";
                }
                loadRecordIntoGamer(gamer, existingOpt.get());
            }

            if (request instanceof PlayRequest && existingOpt.isPresent()) {
                response = handlePlayRequest(gamer, storeKey, message, existingOpt.get(), requestReceivedAtMs);
            } else if (request instanceof PlayRequest) {
                // PLAY with no stored record: reply spec-compliant nil instead of mutating or returning ERROR.
                return "nil";
            } else if (isTerminalRequest && existingOpt.isEmpty()) {
                retryMoveCache.remove(storeKey);
                return "done";
            } else {
                String out = request.process(requestReceivedAtMs);
                Instant now = Instant.now();
                Instant expireAt = now.plus(matchTtl);

                if (existingOpt.isEmpty() && request instanceof StartRequest && gamer.getMatch() != null) {
                    Match startedMatch = gamer.getMatch();
                    String gameJson = startedMatch.getGame().serializeToJSON();
                    String clampedMatchJson = clampPlayClockJson(startedMatch.toJSON(), maxPlayClockSeconds);
                    Match clampedMatch = new Match(clampedMatchJson, startedMatch.getGame(), null);
                    gamer.setMatch(clampedMatch);

                    String role = gamer.getRoleName().getValue().toString();
                    String compactJson = compactMatchJsonForStorage(clampedMatch.toJSON(), maxPlayClockSeconds);
                    store.save(new OngoingMatchRecord(storeKey, compactJson, gameJson, role, now, expireAt, 0));
                    response = out;
                } else if (gamer.getMatch() == null && isTerminalRequest) {
                    store.delete(storeKey);
                    retryMoveCache.remove(storeKey);
                    if (useProteus) {
                        proteusMatchCache.remove(storeKey);
                    } else if (useHybrid) {
                        matchSearchCache.remove(storeKey);
                    }
                    response = out;
                } else {
                    if (existingOpt.isPresent() && gamer.getMatch() != null) {
                        OngoingMatchRecord existing = existingOpt.get();
                        Match currentMatch = gamer.getMatch();
                        String compactJson = compactMatchJsonForStorage(currentMatch.toJSON(), maxPlayClockSeconds);
                        store.saveIfStepAdvances(new OngoingMatchRecord(
                            storeKey,
                            compactJson,
                            existing.gameJson(),
                            existing.myRole(),
                            now,
                            expireAt,
                            currentMatch.getMoveHistory().size(),
                            existing.lastChosenMove()
                        ));
                    }
                    response = out;
                }
            }
        } catch (OutOfMemoryError oom) {
            hitOom = true;
            LOG.error("OutOfMemoryError servicing WebPlayer request for host {}; reclaiming caches and GdlPool.", host);
            response = fallbackProtocolResponse(rawMessage);
        } catch (Exception e) {
            String detail = (e.getMessage() == null || e.getMessage().isBlank())
                ? e.getClass().getSimpleName()
                : e.getMessage();
            LOG.warn("WebPlayer request failed for host {}: {}", host, detail);
            response = fallbackProtocolResponse(rawMessage);
        } finally {
            gdlPoolLock.readLock().unlock();
            HeapPressure pressure = currentRetainedHeapRatio();
            double threshold = pressure.hasOldGen() ? OLD_GEN_RECLAIM_THRESHOLD : FALLBACK_HEAP_RECLAIM_THRESHOLD;
            long nowMs = System.currentTimeMillis();
            boolean cooldownElapsed = (nowMs - lastReclaimAtMs.get()) >= RECLAIM_COOLDOWN_MS;
            if (hitOom
                || (isTerminalRequest && pressure.ratio() >= TERMINAL_OLD_GEN_RECLAIM_THRESHOLD)
                || (pressure.ratio() >= threshold && cooldownElapsed)) {
                reclaimCachesAndGdlPool(hitOom, pressure.ratio(), pressure.poolName());
            }
        }
        return response;
    }

    private static String fallbackProtocolResponse(String rawRequest) {
        if (rawRequest == null) {
            return "nil";
        }
        String trimmed = rawRequest.trim().toLowerCase(java.util.Locale.ROOT);
        if (trimmed.startsWith("(start ") || trimmed.startsWith("( start ")) {
            return "busy";
        }
        if (trimmed.startsWith("(stop ") || trimmed.startsWith("( stop ")
            || trimmed.startsWith("(abort ") || trimmed.startsWith("( abort ")) {
            return "done";
        }
        return "nil";
    }

    private String handlePlayRequest(
        StateMachineGamer gamer,
        String storeKey,
        String message,
        OngoingMatchRecord initialRecord,
        long requestReceivedAtMs
    ) throws Exception {
        OngoingMatchRecord activeRecord = initialRecord;
        int loadedStep = activeRecord.stepCount();
        long deadlineMs = requestReceivedAtMs + gamer.getMatch().getPlayClock() * 1000L;

        List<GdlTerm> incomingMoves = parsePlayMoves(message);
        if (incomingMoves != null) {
            boolean legal = areMovesLegal(gamer.getStateMachine(), gamer.getCurrentState(), incomingMoves);
            boolean advancedWhileWaiting = false;

            if (!legal) {
                long waitBudgetMs = Math.min(
                    MAX_OUT_OF_ORDER_WAIT_MS,
                    Math.max(0L, deadlineMs - 1_200L - System.currentTimeMillis())
                );
                long waitUntil = System.currentTimeMillis() + waitBudgetMs;
                while (!legal && System.currentTimeMillis() < waitUntil) {
                    try {
                        Thread.sleep(OUT_OF_ORDER_POLL_INTERVAL_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    Optional<OngoingMatchRecord> reloadedOpt = store.load(storeKey);
                    if (reloadedOpt.isEmpty()) {
                        break;
                    }
                    OngoingMatchRecord reloaded = reloadedOpt.get();
                    if (reloaded.stepCount() > loadedStep) {
                        activeRecord = reloaded;
                        loadedStep = reloaded.stepCount();
                        advancedWhileWaiting = true;
                        loadRecordIntoGamer(gamer, activeRecord);
                        legal = areMovesLegal(gamer.getStateMachine(), gamer.getCurrentState(), incomingMoves);
                    }
                }
            }

            if (legal) {
                StateMachine sm = gamer.getStateMachine();
                List<Move> moveList = new ArrayList<>(incomingMoves.size());
                for (GdlTerm term : incomingMoves) {
                    moveList.add(sm.getMoveFromTerm(term));
                }
                MachineState nextState = sm.getNextState(gamer.getCurrentState(), moveList);
                Match match = gamer.getMatch();
                match.appendMoves(incomingMoves);
                match.appendState(nextState.getContents());

                Instant now = Instant.now();
                String compactJson = compactMatchJsonForStorage(match.toJSON(), maxPlayClockSeconds);
                int newStep = match.getMoveHistory().size();
                OngoingMatchRecord updated = new OngoingMatchRecord(
                    storeKey,
                    compactJson,
                    activeRecord.gameJson(),
                    activeRecord.myRole(),
                    now,
                    now.plus(matchTtl),
                    newStep
                );
                store.saveIfStepAdvances(updated);
                loadedStep = newStep;
                activeRecord = updated;
                gamer.resetStateFromMatch();
            } else {
                // Distinguish a retry of the already-applied step from a genuinely desynced state.
                if (isRetryOfLastAppliedStep(gamer.getMatch(), incomingMoves)) {
                    CachedRetryMove cached = retryMoveCache.get(storeKey);
                    if (cached != null && cached.stepCount() == loadedStep && !cached.move().isBlank()) {
                        return cached.move();
                    }
                    if (activeRecord.lastChosenMove() != null && !activeRecord.lastChosenMove().isBlank()) {
                        return activeRecord.lastChosenMove();
                    }
                    LOG.info("Retry detected for {} at step {} without cached move; recomputing from current state.", storeKey, loadedStep);
                } else {
                    LOG.warn(
                        "PLAY moves for {} were not legal in stored state at step {} (advancedWhileWaiting={}); returning nil instead of moving from stale state.",
                        storeKey,
                        loadedStep,
                        advancedWhileWaiting
                    );
                    return "nil";
                }
            }
        }

        try {
            gamer.getStateMachine().doPerMoveWork();
            gamer.notifyObservers(new PlayerTimeEvent(gamer.getMatch().getPlayClock() * 1000L));
            Move selected = gamer.stateMachineSelectMove(deadlineMs);
            String moveStr = selected.getContents().toString();
            if (retryMoveCache.size() > MAX_RETRY_MOVES_CACHED) {
                retryMoveCache.clear();
            }
            retryMoveCache.put(storeKey, new CachedRetryMove(loadedStep, moveStr));
            return moveStr;
        } catch (Exception e) {
            LOG.warn("Move selection failed for {}: {}", storeKey, e.getMessage());
            return "nil";
        }
    }

    private static boolean isRetryOfLastAppliedStep(Match match, List<GdlTerm> incomingMoves) {
        if (match == null || incomingMoves == null) {
            return false;
        }
        List<List<GdlTerm>> history = match.getMoveHistory();
        if (history == null || history.isEmpty()) {
            return false;
        }
        List<GdlTerm> last = history.get(history.size() - 1);
        return last.equals(incomingMoves);
    }

    private void loadRecordIntoGamer(StateMachineGamer gamer, OngoingMatchRecord record) throws Exception {
        Game game = loadCachedGame(record.gameJson());
        String clampedMatchJson = clampPlayClockJson(record.matchJson(), maxPlayClockSeconds);
        Match match = new Match(clampedMatchJson, game, null);
        gamer.setMatch(match);
        gamer.setRoleName(GdlPool.getConstant(record.myRole()));
        gamer.resetStateFromMatch();
    }

    private Game loadCachedGame(String gameJson) {
        String key = sha256Hex(gameJson);
        Game cached = parsedGameCache.get(key);
        if (cached != null) {
            return cached;
        }
        Game loaded = Game.loadFromJSON(gameJson);
        parsedGameCache.put(key, loaded);
        return loaded;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(value == null ? 0 : value.hashCode());
        }
    }

    static String extractStartRole(String message) {
        try {
            Symbol parsed = SymbolFactory.create(message);
            if (parsed instanceof SymbolList list && list.size() == 6 && "START".equalsIgnoreCase(list.get(0).toString())) {
                return list.get(2).toString();
            }
        } catch (Exception ignored) {
            // Fall through
        }
        return "";
    }

    private static boolean areMovesLegal(StateMachine sm, MachineState state, List<GdlTerm> rawMoves) {
        try {
            List<Role> roles = sm.getRoles();
            if (rawMoves.size() != roles.size()) {
                return false;
            }
            for (int r = 0; r < roles.size(); r++) {
                Move move = sm.getMoveFromTerm(rawMoves.get(r));
                if (!sm.getLegalMoves(state, roles.get(r)).contains(move)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static List<GdlTerm> parsePlayMoves(String message) throws Exception {
        Symbol parsed = SymbolFactory.create(message);
        if (!(parsed instanceof SymbolList list) || list.size() != 3) {
            throw new IllegalArgumentException("Invalid PLAY request structure");
        }
        Symbol movesSym = list.get(2);
        if (movesSym instanceof SymbolAtom) {
            return null;
        }
        if (!(movesSym instanceof SymbolList movesList)) {
            throw new IllegalArgumentException("Invalid PLAY moves list");
        }
        List<GdlTerm> terms = new ArrayList<>(movesList.size());
        for (int i = 0; i < movesList.size(); i++) {
            terms.add(GdlFactory.createTerm(movesList.get(i)));
        }
        return terms;
    }

    void reclaimCachesAndGdlPool(boolean forceWait) {
        HeapPressure pressure = currentRetainedHeapRatio();
        reclaimCachesAndGdlPool(forceWait, pressure.ratio(), pressure.poolName());
    }

    private void reclaimCachesAndGdlPool(boolean forceWait, double usedRatioBefore, String poolName) {
        boolean locked;
        if (forceWait) {
            gdlPoolLock.writeLock().lock();
            locked = true;
        } else {
            locked = gdlPoolLock.writeLock().tryLock();
        }
        if (!locked) {
            return;
        }
        try {
            stateMachineCache.clear();
            proteusProfileCache.clear();
            matchSearchCache.clear();
            proteusMatchCache.clear();
            parsedGameCache.clear();
            GdlPool.drainPool();
            lastReclaimAtMs.set(System.currentTimeMillis());
            LOG.info(
                "Reclaimed WebPlayer caches and GdlPool (force={}, pool={}, usedPct={})",
                forceWait,
                poolName,
                Math.round(usedRatioBefore * 100.0)
            );
        } finally {
            gdlPoolLock.writeLock().unlock();
        }
    }

    private record HeapPressure(double ratio, boolean hasOldGen, String poolName) {}

    private static HeapPressure currentRetainedHeapRatio() {
        double maxOldRatio = -1.0;
        String oldPoolName = "old";
        for (MemoryPoolMXBean bean : ManagementFactory.getMemoryPoolMXBeans()) {
            if (bean.getType() != MemoryType.HEAP) {
                continue;
            }
            String lowerName = bean.getName().toLowerCase(Locale.ROOT);
            if (!lowerName.contains("old") && !lowerName.contains("tenured")) {
                continue;
            }
            MemoryUsage usage = bean.getUsage();
            if (usage != null && usage.getMax() > 0L) {
                double ratio = Math.max(0.0, Math.min(1.0, (double) usage.getUsed() / (double) usage.getMax()));
                if (ratio > maxOldRatio) {
                    maxOldRatio = ratio;
                    oldPoolName = bean.getName();
                }
            }
        }
        if (maxOldRatio >= 0.0) {
            return new HeapPressure(maxOldRatio, true, oldPoolName);
        }
        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory();
        if (max <= 0L) {
            return new HeapPressure(0.0, false, "heap");
        }
        long used = rt.totalMemory() - rt.freeMemory();
        return new HeapPressure(Math.max(0.0, Math.min(1.0, (double) used / (double) max)), false, "heap");
    }

    int maxStartClockSeconds() {
        return Math.min(Math.max(maxPlayClockSeconds * 2, 1), 45);
    }

    static Optional<String> tryHandlePreviewRequest(
        StateMachineGamer gamer,
        String message,
        long requestReceivedAtMs,
        int maxPreviewClockSeconds
    ) {
        if (message == null || message.isBlank()) {
            return Optional.empty();
        }
        try {
            Symbol parsed = SymbolFactory.create(message);
            if (!(parsed instanceof SymbolList list) || list.size() != 3) {
                return Optional.empty();
            }
            if (!"PREVIEW".equalsIgnoreCase(list.get(0).toString())) {
                return Optional.empty();
            }
            int requestedClock = Integer.parseInt(list.get(2).toString());
            int effectiveClock = Math.max(0, Math.min(requestedClock, maxPreviewClockSeconds));
            String rulesExpr = list.get(1).toString();
            Game game = Game.createEphemeralGame(rulesExpr);
            long timeoutMs = requestReceivedAtMs + (effectiveClock * 1000L);
            gamer.preview(game, timeoutMs);
            return Optional.of("done");
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    static String clampIncomingStartOrPreviewClock(String message, int maxStartClockSeconds) {
        if (message == null || message.isBlank() || maxStartClockSeconds <= 0) {
            return message;
        }
        try {
            Symbol parsed = SymbolFactory.create(message);
            if (!(parsed instanceof SymbolList list) || list.size() < 3) {
                return message;
            }
            String verb = list.get(0).toString();
            if (list.size() == 6 && "START".equalsIgnoreCase(verb)) {
                int startClock = Integer.parseInt(list.get(4).toString());
                if (startClock > maxStartClockSeconds) {
                    return "( " + verb + " " + list.get(1) + " " + list.get(2) + " " + list.get(3)
                        + " " + maxStartClockSeconds + " " + list.get(5) + " )";
                }
            } else if (list.size() == 3 && "PREVIEW".equalsIgnoreCase(verb)) {
                int previewClock = Integer.parseInt(list.get(2).toString());
                if (previewClock > maxStartClockSeconds) {
                    return "( " + verb + " " + list.get(1) + " " + maxStartClockSeconds + " )";
                }
            }
        } catch (Exception ignored) {
            // Fall through so RequestFactory handles malformed messages normally.
        }
        return message;
    }

    static String clampPlayClockJson(String matchJson, int maxPlayClockSeconds) throws JSONException {
        JSONObject obj = new JSONObject(matchJson);
        if (obj.has("playClock") && obj.getInt("playClock") > maxPlayClockSeconds) {
            obj.put("playClock", maxPlayClockSeconds);
        }
        int maxStart = Math.min(Math.max(maxPlayClockSeconds * 2, 1), 45);
        if (obj.has("startClock") && obj.getInt("startClock") > maxStart) {
            obj.put("startClock", maxStart);
        }
        return obj.toString();
    }

    /**
     * Compacts match JSON for Datastore storage by keeping only the most recent state
     * (all {@code StateMachineGamer.resetStateFromMatch()} needs), retaining full {@code moves}
     * history for {@code ProteusGamer.buildOpponentHistory()}, and clearing historical
     * {@code stateTimes}/{@code errors} arrays so storage and per-turn parsing stay small.
     */
    static String compactMatchJsonForStorage(String matchJson, int maxPlayClockSeconds) throws JSONException {
        JSONObject obj = new JSONObject(clampPlayClockJson(matchJson, maxPlayClockSeconds));
        JSONArray states = obj.optJSONArray("states");
        if (states != null && states.length() > 1) {
            JSONArray latestOnly = new JSONArray();
            latestOnly.put(states.get(states.length() - 1));
            obj.put("states", latestOnly);
        }
        JSONArray stateTimes = obj.optJSONArray("stateTimes");
        if (stateTimes != null && stateTimes.length() > 1) {
            JSONArray latestTime = new JSONArray();
            latestTime.put(stateTimes.get(stateTimes.length() - 1));
            obj.put("stateTimes", latestTime);
        }
        if (obj.has("errors")) {
            obj.put("errors", new JSONArray());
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
