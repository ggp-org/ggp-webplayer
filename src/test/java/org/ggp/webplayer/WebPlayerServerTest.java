package org.ggp.webplayer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import external.JSON.JSONObject;
import io.javalin.Javalin;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WebPlayerServerTest {
    // Minimal 1-role, 1-step game for fast deterministic unit tests
    private static final String MINIMAL_GAME = """
        (
          (role hero)
          (init (step 0))
          (legal hero advance)
          (legal hero wait)
          (<= (next (step 1)) (does hero advance))
          (<= (next (step 0)) (does hero wait))
          (<= terminal (true (step 1)))
          (<= (goal hero 100) (true (step 1)))
          (<= (goal hero 0) (true (step 0)))
        )
        """;

    private CountingInMemoryStore store;
    private Javalin app;
    private String baseUrl;
    private HttpClient client;

    private static final class CountingInMemoryStore implements MatchStore {
        private final Map<String, OngoingMatchRecord> records = new ConcurrentHashMap<>();
        final AtomicInteger loadCount = new AtomicInteger();
        final AtomicInteger saveCount = new AtomicInteger();
        final AtomicInteger deleteCount = new AtomicInteger();

        @Override
        public Optional<OngoingMatchRecord> load(String key) {
            loadCount.incrementAndGet();
            return Optional.ofNullable(records.get(key));
        }

        @Override
        public void save(OngoingMatchRecord record) {
            saveCount.incrementAndGet();
            records.put(record.key(), record);
        }

        @Override
        public boolean saveIfStepAdvances(OngoingMatchRecord record) {
            boolean[] saved = { false };
            records.compute(record.key(), (k, existing) -> {
                if (existing == null || record.stepCount() <= existing.stepCount()) {
                    return existing;
                }
                saved[0] = true;
                saveCount.incrementAndGet();
                return record;
            });
            return saved[0];
        }

        @Override
        public void delete(String key) {
            deleteCount.incrementAndGet();
            records.remove(key);
        }
    }

    @BeforeEach
    void setUp() {
        store = new CountingInMemoryStore();
        WebPlayerConfig config = new WebPlayerConfig(
            0,
            15,
            Duration.ofHours(24),
            1000,
            1,
            2L * 1024L * 1024L
        );
        WebPlayerService service = new WebPlayerService(store, config.maxPlayClockSeconds(), config.matchTtl());
        app = new WebPlayerServer(config, service).createApp().start(0);
        baseUrl = "http://127.0.0.1:" + app.port();
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    @AfterEach
    void tearDown() {
        if (app != null) {
            app.stop();
        }
    }

    @Test
    void healthReturnsOkAndFixedCorsHeader() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/health")).GET().build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("\"service\":\"ggp-webplayer\""));
        assertEquals("86400", resp.headers().firstValue("Access-Control-Max-Age").orElse(""));
        assertEquals("noindex, nofollow", resp.headers().firstValue("X-Robots-Tag").orElse(""));

        HttpResponse<String> robots = client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/robots.txt")).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, robots.statusCode());
        assertTrue(robots.body().contains("Disallow: /"));
        assertEquals("noindex, nofollow", robots.headers().firstValue("X-Robots-Tag").orElse(""));
    }

    @Test
    void infoRequestSkipsDatastoreAndWorksWithChunkedBody() throws Exception {
        byte[] payload = "( INFO )".getBytes(StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/"))
            .header("Content-Type", "text/plain")
            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(payload)))
            .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("SampleSearchLight"));
        assertTrue(resp.body().contains("available"));
        assertEquals(0, store.loadCount.get());
        assertEquals(0, store.saveCount.get());
    }

    @Test
    void startClampsPlayClockPlayMovesAndStopDeletes() throws Exception {
        String startMsg = "( START m1 hero " + MINIMAL_GAME + " 5 999 )";
        HttpResponse<String> startResp = post(startMsg);
        assertEquals(200, startResp.statusCode());
        assertEquals("ready", startResp.body().trim());

        String key = "127.0.0.1::m1";
        Optional<OngoingMatchRecord> saved = store.load(key);
        assertTrue(saved.isPresent());
        JSONObject storedMatch = new JSONObject(saved.get().matchJson());
        assertEquals(15, storedMatch.getInt("playClock"));

        HttpResponse<String> playResp = post("( PLAY m1 NIL )");
        assertEquals(200, playResp.statusCode());
        String move = playResp.body().trim();
        assertTrue(move.equals("advance") || move.equals("wait"), "Unexpected move: " + move);

        HttpResponse<String> stopResp = post("( STOP m1 ( advance ) )");
        assertEquals(200, stopResp.statusCode());
        assertEquals("done", stopResp.body().trim());
        assertFalse(store.records.containsKey(key));
    }

    @Test
    void abortDeletesOngoingMatch() throws Exception {
        String startMsg = "( START m2 hero " + MINIMAL_GAME + " 5 10 )";
        assertEquals("ready", post(startMsg).body().trim());
        String key = "127.0.0.1::m2";
        assertTrue(store.records.containsKey(key));

        HttpResponse<String> abortResp = post("( ABORT m2 )");
        assertEquals(200, abortResp.statusCode());
        assertEquals("aborted", abortResp.body().trim());
        assertFalse(store.records.containsKey(key));
    }

    @Test
    void multiHostIsolationByNormalizedHost() {
        WebPlayerService service = new WebPlayerService(store, 15, Duration.ofHours(24));
        assertEquals("ready", service.handleMessage("0.player.ggp.org:80", "( START shared hero " + MINIMAL_GAME + " 5 10 )"));
        assertEquals("ready", service.handleMessage("1.player.ggp.org", "( START shared hero " + MINIMAL_GAME + " 5 10 )"));
        assertTrue(store.records.containsKey("0.player.ggp.org::shared"));
        assertTrue(store.records.containsKey("1.player.ggp.org::shared"));

        assertEquals("aborted", service.handleMessage("0.player.ggp.org", "( ABORT shared )"));
        assertFalse(store.records.containsKey("0.player.ggp.org::shared"));
        assertTrue(store.records.containsKey("1.player.ggp.org::shared"));
    }

    @Test
    void hostBasedRoutingEnablesHybridOn0And2AndProteusOn3() throws Exception {
        WebPlayerService service = new WebPlayerService(store, 15, Duration.ofHours(24));

        // Webplayer0 and Webplayer2 -> AdaptiveHybridGamer
        assertTrue(service.isHybridHost("0.player.ggp.org"));
        assertTrue(service.isHybridHost("0.player.ggp.org:80"));
        assertTrue(service.isHybridHost("2.PLAYER.GGP.ORG"));
        assertFalse(service.isProteusHost("0.player.ggp.org"));
        assertFalse(service.isProteusHost("2.player.ggp.org"));
        assertEquals("AdaptiveHybridGamer", service.gamerNameForHost("0.player.ggp.org"));
        assertEquals("AdaptiveHybridGamer", service.gamerNameForHost("2.player.ggp.org"));

        String info0 = service.handleMessage("0.player.ggp.org", "( INFO )");
        String info2 = service.handleMessage("2.player.ggp.org", "( INFO )");
        assertTrue(info0.contains("AdaptiveHybrid"), "Expected AdaptiveHybrid on 0.player.ggp.org, got: " + info0);
        assertTrue(info2.contains("AdaptiveHybrid"), "Expected AdaptiveHybrid on 2.player.ggp.org, got: " + info2);

        // Webplayer3 -> ProteusGamer
        assertTrue(service.isProteusHost("3.player.ggp.org"));
        assertTrue(service.isProteusHost("3.PLAYER.GGP.ORG:80"));
        assertFalse(service.isHybridHost("3.player.ggp.org"));
        assertEquals("ProteusGamer", service.gamerNameForHost("3.player.ggp.org"));

        String info3 = service.handleMessage("3.player.ggp.org", "( INFO )");
        assertTrue(info3.contains("Proteus"), "Expected Proteus on 3.player.ggp.org, got: " + info3);

        // Webplayer1 and default player.ggp.org -> unmodified SampleSearchLightGamer
        assertFalse(service.isHybridHost("1.player.ggp.org"));
        assertFalse(service.isProteusHost("1.player.ggp.org"));
        assertFalse(service.isHybridHost("player.ggp.org"));
        assertFalse(service.isProteusHost("player.ggp.org"));
        assertEquals("SampleSearchLightGamer", service.gamerNameForHost("1.player.ggp.org"));
        assertEquals("SampleSearchLightGamer", service.gamerNameForHost("player.ggp.org"));

        String info1 = service.handleMessage("1.player.ggp.org", "( INFO )");
        String infoDefault = service.handleMessage("player.ggp.org", "( INFO )");
        assertTrue(info1.contains("SampleSearchLight"), "Expected SampleSearchLight on 1.player.ggp.org, got: " + info1);
        assertTrue(infoDefault.contains("SampleSearchLight"), "Expected SampleSearchLight on player.ggp.org, got: " + infoDefault);
        assertEquals(0, store.loadCount.get());
        assertEquals(0, store.saveCount.get());

        // Full match lifecycle on 0.player.ggp.org (hybrid)
        assertEquals("ready", service.handleMessage("0.player.ggp.org", "( START h1 hero " + MINIMAL_GAME + " 5 10 )"));
        String move0 = service.handleMessage("0.player.ggp.org", "( PLAY h1 NIL )").trim();
        assertEquals("advance", move0);
        assertEquals("done", service.handleMessage("0.player.ggp.org", "( STOP h1 ( advance ) )"));
        assertFalse(store.records.containsKey("0.player.ggp.org::h1"));

        // Full match lifecycle on 3.player.ggp.org (Proteus)
        assertEquals("ready", service.handleMessage("3.player.ggp.org", "( START p1 hero " + MINIMAL_GAME + " 5 10 )"));
        String move3 = service.handleMessage("3.player.ggp.org", "( PLAY p1 NIL )").trim();
        assertEquals("advance", move3);
        assertEquals("done", service.handleMessage("3.player.ggp.org", "( STOP p1 ( advance ) )"));
        assertFalse(store.records.containsKey("3.player.ggp.org::p1"));

        // Verify GET / reports per-host gamer name over real HTTP Host header
        String get0Body = rawHttpGet("/", "0.player.ggp.org");
        String get1Body = rawHttpGet("/", "1.player.ggp.org");
        String get3Body = rawHttpGet("/", "3.player.ggp.org");
        assertTrue(get0Body.contains("AdaptiveHybridGamer"), "Expected AdaptiveHybridGamer on GET 0.player.ggp.org: " + get0Body);
        assertTrue(get1Body.contains("SampleSearchLightGamer"), "Expected SampleSearchLightGamer on GET 1.player.ggp.org: " + get1Body);
        assertTrue(get3Body.contains("ProteusGamer"), "Expected ProteusGamer on GET 3.player.ggp.org: " + get3Body);

        assertEquals(
            java.util.Set.of("0.player.ggp.org", "2.player.ggp.org"),
            WebPlayerConfig.parseHostSet(" 0.player.ggp.org:80 , 2.PLAYER.GGP.ORG ")
        );
        assertTrue(WebPlayerConfig.parseHostSet("").isEmpty());
    }

    @Test
    void reclaimCachesAndGdlPoolKeepsSubsequentMatchesHealthy() {
        WebPlayerService service = new WebPlayerService(store, 15, Duration.ofHours(24));
        assertEquals("ready", service.handleMessage("2.player.ggp.org", "( START r1 hero " + MINIMAL_GAME + " 5 10 )"));
        assertEquals("advance", service.handleMessage("2.player.ggp.org", "( PLAY r1 NIL )").trim());
        service.reclaimCachesAndGdlPool(true);
        // Active match continues cleanly from Datastore even after cache + GdlPool drain
        assertEquals("done", service.handleMessage("2.player.ggp.org", "( STOP r1 ( advance ) )"));
        assertFalse(store.records.containsKey("2.player.ggp.org::r1"));

        // New Proteus match starts, plays, and finishes cleanly after reclaim
        assertEquals("ready", service.handleMessage("3.player.ggp.org", "( START r2 hero " + MINIMAL_GAME + " 5 10 )"));
        assertEquals("advance", service.handleMessage("3.player.ggp.org", "( PLAY r2 NIL )").trim());
        assertEquals("done", service.handleMessage("3.player.ggp.org", "( STOP r2 ( advance ) )"));
        assertFalse(store.records.containsKey("3.player.ggp.org::r2"));
    }

    private static final String ALTERNATING_TWO_PLAYER_GAME = """
        (
          (role white)
          (role black)
          (init (turn white))
          (init (step 0))
          (<= (legal white a) (true (turn white)))
          (<= (legal white b) (true (turn white)))
          (<= (legal white c) (true (turn white)))
          (<= (legal white noop) (true (turn black)))
          (<= (legal black x) (true (turn black)))
          (<= (legal black y) (true (turn black)))
          (<= (legal black noop) (true (turn white)))
          (<= (next (turn black)) (true (turn white)))
          (<= (next (turn white)) (true (turn black)))
          (<= (next (step 1)) (true (step 0)))
          (<= (next (step 2)) (true (step 1)))
          (<= (next (step 3)) (true (step 2)))
          (<= (next (step 4)) (true (step 3)))
          (<= (next (step 5)) (true (step 4)))
          (<= terminal (true (step 5)))
          (<= (goal white 100) (true (step 5)))
          (<= (goal black 0) (true (step 5)))
        )
        """;

    @Test
    void playPersistsStateBeforeThinkingAndPreventsStaleOverwrite() throws Exception {
        java.util.concurrent.CountDownLatch turn3SavedLatch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseTurn3Latch = new java.util.concurrent.CountDownLatch(1);
        MatchStore hookingStore = new MatchStore() {
            @Override
            public Optional<OngoingMatchRecord> load(String key) {
                return store.load(key);
            }

            @Override
            public void save(OngoingMatchRecord record) {
                store.save(record);
            }

            @Override
            public boolean saveIfStepAdvances(OngoingMatchRecord record) {
                boolean saved = store.saveIfStepAdvances(record);
                if (saved && record.stepCount() == 2) {
                    turn3SavedLatch.countDown();
                    try {
                        releaseTurn3Latch.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return saved;
            }

            @Override
            public void delete(String key) {
                store.delete(key);
            }
        };

        WebPlayerService service = new WebPlayerService(hookingStore, 15, Duration.ofHours(24));
        String key = "3.player.ggp.org::alt1";
        assertEquals(
            "ready",
            service.handleMessage("3.player.ggp.org", "( START alt1 white " + ALTERNATING_TWO_PLAYER_GAME + " 5 5 )")
        );
        assertEquals(0, store.load(key).orElseThrow().stepCount());

        // Turn 1: white moves on step 0
        String m1 = service.handleMessage("3.player.ggp.org", "( PLAY alt1 NIL )").trim();
        assertTrue(java.util.Set.of("a", "b", "c").contains(m1), "Expected white move on turn 1, got " + m1);
        assertEquals(0, store.load(key).orElseThrow().stepCount());

        // Turn 2: advance to step 1 (black's turn), white returns noop
        String m2 = service.handleMessage("3.player.ggp.org", "( PLAY alt1 ( " + m1 + " noop ) )").trim();
        assertEquals("noop", m2);
        assertEquals(1, store.load(key).orElseThrow().stepCount());

        // Turn 3 stalls after pre-think save at step 2; Turn 4 arrives concurrently and must see step 2 immediately.
        var exec = java.util.concurrent.Executors.newCachedThreadPool();
        try {
            var turn3Future = exec.submit(() ->
                service.handleMessage("3.player.ggp.org", "( PLAY alt1 ( noop x ) )").trim()
            );
            assertTrue(turn3SavedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS), "Turn 3 should persist step 2 before thinking");
            assertEquals(2, store.load(key).orElseThrow().stepCount());

            // Simulate Turn 4 completing while Turn 3 is still blocked inside think/post-save phase.
            // Release Turn 3 only after Turn 4 has already saved step 3.
            releaseTurn3Latch.countDown();
            String m3 = turn3Future.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(java.util.Set.of("a", "b", "c").contains(m3), "Expected legal white move on turn 3, got " + m3);

            String m4 = service.handleMessage("3.player.ggp.org", "( PLAY alt1 ( " + m3 + " noop ) )").trim();
            assertEquals("noop", m4);
            assertEquals(3, store.load(key).orElseThrow().stepCount());

            // Stale overwrite attempt at stepCount 2 must be rejected cleanly.
            OngoingMatchRecord current = store.load(key).orElseThrow();
            assertFalse(hookingStore.saveIfStepAdvances(
                new OngoingMatchRecord(key, current.matchJson(), current.gameJson(), current.myRole(), current.updatedAt(), current.expireAt(), 2)
            ));
            assertEquals(3, store.load(key).orElseThrow().stepCount());

            String m5 = service.handleMessage("3.player.ggp.org", "( PLAY alt1 ( noop y ) )").trim();
            assertTrue(java.util.Set.of("a", "b", "c").contains(m5), "Expected legal white move on turn 5, got " + m5);
            assertEquals(4, store.load(key).orElseThrow().stepCount());
        } finally {
            releaseTurn3Latch.countDown();
            exec.shutdownNow();
        }
    }

    @Test
    void outOfOrderPlayWaitsBrieflyForPreThinkSaveInsteadOfDesyncing() throws Exception {
        WebPlayerService service = new WebPlayerService(store, 15, Duration.ofHours(24));
        String key = "3.player.ggp.org::ooo1";
        assertEquals(
            "ready",
            service.handleMessage("3.player.ggp.org", "( START ooo1 white " + ALTERNATING_TWO_PLAYER_GAME + " 5 5 )")
        );

        var exec = java.util.concurrent.Executors.newCachedThreadPool();
        try {
            // Launch Turn 3 BEFORE Turn 2 has saved step 1; Turn 2 saves 150ms later.
            var turn3Future = exec.submit(() ->
                service.handleMessage("3.player.ggp.org", "( PLAY ooo1 ( noop x ) )").trim()
            );
            Thread.sleep(150L);
            String m2 = service.handleMessage("3.player.ggp.org", "( PLAY ooo1 ( a noop ) )").trim();
            assertEquals("noop", m2);

            String m3 = turn3Future.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(java.util.Set.of("a", "b", "c").contains(m3), "Expected legal white move after waiting for step 1, got " + m3);
            assertEquals(2, store.load(key).orElseThrow().stepCount());
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void proteusPass1bSieveRespectsDeadlineEvenWhenSafeMovesEmpty() throws Exception {
        String trimmed = ALTERNATING_TWO_PLAYER_GAME.trim();
        String rulesText = trimmed.substring(1, trimmed.length() - 1);
        var game = org.ggp.base.util.game.Game.createEphemeralGame(
            org.ggp.base.util.game.Game.preprocessRulesheet(rulesText)
        );
        var profileCache = new ProteusGameProfile.Cache(2, 512);
        var gamer = new ProteusGamer(2500L, profileCache, new ProteusMatchMemory());
        var match = new org.ggp.base.util.match.Match("deadline-test", -1, 5, 5, game, "test");
        gamer.setMatch(match);
        gamer.setRoleName(org.ggp.base.util.gdl.grammar.GdlPool.getConstant("white"));
        gamer.metaGame(System.currentTimeMillis() + 2000L);

        long t0 = System.nanoTime();
        var move = gamer.stateMachineSelectMove(System.currentTimeMillis() + 50L);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertTrue(java.util.Set.of("a", "b", "c").contains(move.toString()), "Unexpected move: " + move);
        assertTrue(elapsedMs < 500L, "Expected fast exit on tight deadline, took " + elapsedMs + "ms");
        assertFalse(game.getRules().isEmpty());
    }

    @Test
    void handlesPreviewAndClampsStartClock() {
        WebPlayerService service = new WebPlayerService(store, 5, Duration.ofHours(24));
        long t0 = System.nanoTime();
        String previewResp = service.handleMessage("player.ggp.org", "( PREVIEW " + MINIMAL_GAME + " 999 )");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals("done", previewResp);
        assertTrue(elapsedMs < 15_000L);

        String clamped = WebPlayerService.clampIncomingStartOrPreviewClock("( START m9 hero " + MINIMAL_GAME + " 999 5 )", 10);
        assertTrue(clamped.contains(" 10 5 )"), "Expected clamped startClock=10, got: " + clamped);
    }

    @Test
    void duplicateStartAndMissingRecordAndEmptyRequestReturnSpecTokens() {
        WebPlayerService service = new WebPlayerService(store, 15, Duration.ofHours(24));
        assertEquals("nil", service.handleMessage("player.ggp.org", "   "));
        assertEquals("nil", service.handleMessage("player.ggp.org", "( PLAY unknown NIL )"));
        assertEquals("done", service.handleMessage("player.ggp.org", "( STOP unknown ( noop ) )"));

        assertEquals("ready", service.handleMessage("player.ggp.org", "( START dup1 hero " + MINIMAL_GAME + " 5 10 )"));
        assertEquals("ready", service.handleMessage("player.ggp.org", "( START dup1 hero " + MINIMAL_GAME + " 5 10 )"));
        assertEquals("busy", service.handleMessage("player.ggp.org", "( START dup1 villain " + MINIMAL_GAME + " 5 10 )"));
        assertEquals("hero", store.records.get("player.ggp.org::dup1").myRole());

        // Illegal/desynced PLAY moves return nil rather than playing from stale state
        assertEquals("nil", service.handleMessage("player.ggp.org", "( PLAY dup1 ( bogus_illegal_move ) )"));
    }

    @Test
    void postOmitsCorsAndNormalizesUnknownHostAndEnforces429() throws Exception {
        HttpResponse<String> postResp = post("( INFO )");
        assertEquals(200, postResp.statusCode());
        assertTrue(postResp.headers().firstValue("Access-Control-Allow-Origin").isEmpty(),
            "Protocol POST responses must not emit CORS headers");

        String unknownHostInfo = rawHttpGet("/", "evil.example.org");
        assertTrue(unknownHostInfo.contains("Host: player.ggp.org"),
            "Unrecognized Host header should fall back to player.ggp.org, got: " + unknownHostInfo);

        assertTrue(WebPlayerConfig.DEFAULT_RATE_LIMIT_PER_MIN >= 1000);
        WebPlayerConfig tightCfg = new WebPlayerConfig(
            0, 15, Duration.ofHours(24), 1, 1, 1024 * 1024,
            WebPlayerConfig.DEFAULT_HYBRID_HOSTS, WebPlayerConfig.DEFAULT_PROTEUS_HOSTS, 500L
        );
        WebPlayerServer tightServer = new WebPlayerServer(tightCfg, new WebPlayerService(new CountingInMemoryStore(), 15, Duration.ofHours(24)));
        Javalin tightApp = tightServer.createApp().start(0);
        try {
            String tightUrl = "http://127.0.0.1:" + tightApp.port() + "/";
            HttpResponse<String> first = client.send(
                HttpRequest.newBuilder(URI.create(tightUrl)).header("Content-Type", "text/plain")
                    .POST(HttpRequest.BodyPublishers.ofString("( INFO )")).build(),
                HttpResponse.BodyHandlers.ofString()
            );
            HttpResponse<String> second = client.send(
                HttpRequest.newBuilder(URI.create(tightUrl)).header("Content-Type", "text/plain")
                    .POST(HttpRequest.BodyPublishers.ofString("( INFO )")).build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, first.statusCode());
            assertEquals(429, second.statusCode());
        } finally {
            tightApp.stop();
        }
    }

    private String rawHttpGet(String path, String hostHeader) throws Exception {
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", app.port())) {
            String req = "GET " + path + " HTTP/1.1\r\nHost: " + hostHeader + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(req.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private HttpResponse<String> post(String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/"))
            .header("Content-Type", "text/plain")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
