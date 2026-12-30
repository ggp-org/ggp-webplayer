package org.ggp.webplayer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.javalin.Javalin;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.ggp.base.server.request.RequestBuilder;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.gdl.factory.GdlFactory;
import org.ggp.base.util.gdl.scrambler.NoOpGdlScrambler;
import org.ggp.base.util.presence.InfoResponse;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Replays standard GGP protocol transcripts (INFO, PREVIEW, START, PLAY, STOP, ABORT)
 * built by unmodified ggp-base RequestBuilder against WebPlayerServer over plain HTTP.
 */
class GgpProtocolComplianceTest {
    private static final String TWO_STEP_RULESHEET = """
        (role xplayer)
        (role oplayer)
        (init (cell 1 1 b))
        (init (cell 1 2 b))
        (init (control xplayer))
        (<= (legal xplayer (mark ?m ?n)) (true (cell ?m ?n b)) (true (control xplayer)))
        (<= (legal xplayer noop) (true (control oplayer)))
        (<= (legal oplayer (mark ?m ?n)) (true (cell ?m ?n b)) (true (control oplayer)))
        (<= (legal oplayer noop) (true (control xplayer)))
        (<= (next (cell ?m ?n x)) (does xplayer (mark ?m ?n)))
        (<= (next (cell ?m ?n o)) (does oplayer (mark ?m ?n)))
        (<= (next (cell ?m ?n ?c)) (true (cell ?m ?n ?c)) (distinct ?c b))
        (<= (next (cell ?m ?n b)) (true (cell ?m ?n b)) (not (does xplayer (mark ?m ?n))) (not (does oplayer (mark ?m ?n))))
        (<= (next (control oplayer)) (true (control xplayer)))
        (<= (next (control xplayer)) (true (control oplayer)))
        (<= terminal (not (true (cell 1 1 b))) (not (true (cell 1 2 b))))
        (goal xplayer 100)
        (goal oplayer 0)
        """;

    private InMemoryStore store;
    private Javalin app;
    private String baseUrl;
    private HttpClient client;

    private static final class InMemoryStore implements MatchStore {
        private final Map<String, OngoingMatchRecord> records = new ConcurrentHashMap<>();

        @Override
        public Optional<OngoingMatchRecord> load(String key) {
            return Optional.ofNullable(records.get(key));
        }

        @Override
        public void save(OngoingMatchRecord record) {
            records.put(record.key(), record);
        }

        @Override
        public boolean saveIfStepAdvances(OngoingMatchRecord record) {
            OngoingMatchRecord prev = records.get(record.key());
            if (prev != null && record.stepCount() <= prev.stepCount()) {
                return false;
            }
            records.put(record.key(), record);
            return true;
        }

        @Override
        public void delete(String key) {
            records.remove(key);
        }
    }

    @BeforeEach
    void setUp() {
        store = new InMemoryStore();
        WebPlayerConfig cfg = new WebPlayerConfig(
            0, 15, Duration.ofHours(1), 500, 1, 2 * 1024 * 1024,
            Set.of("0.player.ggp.org"), Set.of("3.player.ggp.org"), 1000L
        );
        WebPlayerService service = new WebPlayerService(
            store, cfg.maxPlayClockSeconds(), cfg.matchTtl(),
            cfg.hybridHosts(), cfg.proteusHosts(), cfg.maxThinkTimeMs()
        );
        app = new WebPlayerServer(cfg, service).createApp().start(0);
        baseUrl = "http://127.0.0.1:" + app.port();
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    @AfterEach
    void tearDown() {
        if (app != null) {
            app.stop();
        }
    }

    private HttpResponse<String> postGgp(String body) throws Exception {
        return client.send(
            HttpRequest.newBuilder(URI.create(baseUrl + "/"))
                .header("Content-Type", "text/acl")
                .header("Accept", "text/delim")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
    }

    @Test
    void replaysFullGgpTranscriptAndReturnsSpecCompliantTextAclResponses() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(TWO_STEP_RULESHEET));
        NoOpGdlScrambler scrambler = new NoOpGdlScrambler();
        Role xRole = Role.computeRoles(game.getRules()).get(0);

        // 1. INFO
        HttpResponse<String> infoResp = postGgp(RequestBuilder.getInfoRequest());
        assertEquals(200, infoResp.statusCode());
        assertTrue(infoResp.headers().firstValue("Content-Type").orElse("").startsWith("text/acl"));
        assertNull(infoResp.headers().firstValue("Strict-Transport-Security").orElse(null));
        InfoResponse parsedInfo = InfoResponse.create(infoResp.body().trim());
        assertNotNull(parsedInfo.getName());
        assertEquals("available", parsedInfo.getStatus());

        // 2. PREVIEW (with excessive 120s clock -> safely clamped, responds done promptly)
        HttpResponse<String> previewResp = postGgp(RequestBuilder.getPreviewRequest(game.getRules(), 120, scrambler));
        assertEquals(200, previewResp.statusCode());
        assertEquals("done", previewResp.body().trim().toLowerCase());

        // 3. START (with excessive 120s startClock and 90s playClock -> safely clamped)
        String matchId = "spec.replay.1";
        HttpResponse<String> startResp = postGgp(
            RequestBuilder.getStartRequest(matchId, xRole, game.getRules(), 120, 90, scrambler)
        );
        assertEquals(200, startResp.statusCode());
        assertTrue(startResp.headers().firstValue("Content-Type").orElse("").startsWith("text/acl"));
        assertEquals("ready", startResp.body().trim().toLowerCase());

        OngoingMatchRecord stored = store.records.values().iterator().next();
        assertTrue(stored.matchJson().contains("\"startClock\":30"), "startClock=120 must be clamped <= 30");
        assertTrue(stored.matchJson().contains("\"playClock\":15"), "playClock=90 must be clamped <= 15");

        // 4. PLAY turn 1 (NIL)
        HttpResponse<String> play1Resp = postGgp(RequestBuilder.getPlayRequest(matchId, null, scrambler));
        assertEquals(200, play1Resp.statusCode());
        String move1 = play1Resp.body().trim().toLowerCase();
        assertTrue(move1.equals("( mark 1 1 )") || move1.equals("( mark 1 2 )")
            || move1.equals("(mark 1 1)") || move1.equals("(mark 1 2)"),
            "Expected legal mark move on turn 1, got: " + move1);

        // 5. PLAY turn 2 (prior joint moves) -> xplayer must return noop
        List<Move> turn1Moves = List.of(
            new Move(GdlFactory.createTerm(move1)),
            new Move(GdlFactory.createTerm("noop"))
        );
        HttpResponse<String> play2Resp = postGgp(RequestBuilder.getPlayRequest(matchId, turn1Moves, scrambler));
        assertEquals(200, play2Resp.statusCode());
        assertEquals("noop", play2Resp.body().trim().toLowerCase());

        // 6. STOP -> done & state cleaned up
        String otherCell = move1.contains("1 1") ? "(mark 1 2)" : "(mark 1 1)";
        List<Move> turn2Moves = List.of(
            new Move(GdlFactory.createTerm("noop")),
            new Move(GdlFactory.createTerm(otherCell))
        );
        HttpResponse<String> stopResp = postGgp(RequestBuilder.getStopRequest(matchId, turn2Moves, scrambler));
        assertEquals(200, stopResp.statusCode());
        assertEquals("done", stopResp.body().trim().toLowerCase());
        assertTrue(store.records.isEmpty(), "STOP must clean up stored ongoing match");

        // 7. Case-insensitive lowercase INFO & ABORT
        HttpResponse<String> lowerInfo = postGgp("( info )");
        assertEquals(200, lowerInfo.statusCode());
        assertEquals("available", InfoResponse.create(lowerInfo.body().trim()).getStatus());

        String abortMatchId = "spec.replay.abort";
        assertEquals("ready", postGgp(
            RequestBuilder.getStartRequest(abortMatchId, xRole, game.getRules(), 5, 5, scrambler)
        ).body().trim().toLowerCase());
        HttpResponse<String> abortResp = postGgp(RequestBuilder.getAbortRequest(abortMatchId));
        assertEquals(200, abortResp.statusCode());
        assertEquals("aborted", abortResp.body().trim().toLowerCase());
        assertTrue(store.records.isEmpty(), "ABORT must clean up stored ongoing match");
    }
}
