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
