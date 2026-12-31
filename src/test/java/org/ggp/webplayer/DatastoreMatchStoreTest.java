package org.ggp.webplayer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.cloud.Timestamp;
import com.google.cloud.datastore.Entity;
import com.google.cloud.datastore.Key;
import com.google.cloud.datastore.StringValue;
import external.JSON.JSONObject;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.ggp.base.player.gamer.statemachine.sample.SampleSearchLightGamer;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.gdl.grammar.GdlPool;
import org.ggp.base.util.match.Match;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.implementation.prover.ProverStateMachine;
import org.junit.jupiter.api.Test;

class DatastoreMatchStoreTest {
    private static final String LONG_GAME = """
        (role hero)
        (init (step 0))
        (init (cell a1 b)) (init (cell a2 b)) (init (cell a3 b))
        (init (cell b1 b)) (init (cell b2 b)) (init (cell b3 b))
        (init (cell c1 b)) (init (cell c2 b)) (init (cell c3 b))
        (legal hero tick)
        (legal hero tock)
        (<= (next (step ?y)) (true (step ?x)) (succ ?x ?y))
        (<= (next (cell ?c ?v)) (true (cell ?c ?v)))
        (succ 0 1) (succ 1 2) (succ 2 3) (succ 3 4) (succ 4 5) (succ 5 6)
        (<= terminal (true (step 6)))
        (<= (goal hero 100) (true (step 6)))
        """;

    @Test
    void compressesOngoingMatchAsBlobAndReadsLegacyUncompressedEntities() throws Exception {
        Key key = Key.newBuilder("test-project", DatastoreMatchStore.KIND, "0.player.ggp.org::m1").build();
        Instant now = Instant.now();
        String matchJson = "{\"matchId\":\"m1\",\"playClock\":10,\"moves\":[[\"a\"],[\"b\"]],\"states\":[\"((step 2))\"]}";
        String gameJson = "{\"rules\":\"" + "x".repeat(5000) + "\"}";
        OngoingMatchRecord original = new OngoingMatchRecord(
            "0.player.ggp.org::m1",
            matchJson,
            gameJson,
            "hero",
            now,
            now.plusSeconds(3600),
            2,
            "tick"
        );

        Entity encoded = DatastoreMatchStore.encodeEntity(key, original);
        assertTrue(encoded.contains(DatastoreMatchStore.PROP_MATCH_ZLIB));
        assertTrue(encoded.contains(DatastoreMatchStore.PROP_GAME_ZLIB));
        assertFalse(encoded.contains(DatastoreMatchStore.PROP_MATCH_LEGACY));
        assertFalse(encoded.contains(DatastoreMatchStore.PROP_GAME_LEGACY));
        assertTrue(encoded.getBlob(DatastoreMatchStore.PROP_GAME_ZLIB).getLength() < 200);

        Optional<OngoingMatchRecord> decodedOpt = DatastoreMatchStore.decodeEntity(original.key(), encoded);
        assertTrue(decodedOpt.isPresent());
        OngoingMatchRecord decoded = decodedOpt.get();
        assertEquals(matchJson, decoded.matchJson());
        assertEquals(gameJson, decoded.gameJson());
        assertEquals("hero", decoded.myRole());
        assertEquals(2, decoded.stepCount());
        assertEquals("tick", decoded.lastChosenMove());

        // Backwards compatibility: legacy uncompressed StringValue entity
        Entity legacy = Entity.newBuilder(key)
            .set(DatastoreMatchStore.PROP_MATCH_LEGACY, StringValue.newBuilder(matchJson).setExcludeFromIndexes(true).build())
            .set(DatastoreMatchStore.PROP_GAME_LEGACY, StringValue.newBuilder(gameJson).setExcludeFromIndexes(true).build())
            .set("myRole", "hero")
            .set("stepCount", 2L)
            .set("updatedAt", Timestamp.ofTimeSecondsAndNanos(now.getEpochSecond(), now.getNano()))
            .build();
        Optional<OngoingMatchRecord> legacyDecoded = DatastoreMatchStore.decodeEntity(original.key(), legacy);
        assertTrue(legacyDecoded.isPresent());
        assertEquals(matchJson, legacyDecoded.get().matchJson());
        assertEquals(gameJson, legacyDecoded.get().gameJson());
    }

    @Test
    void compactLatestStateJsonRoundTripsThroughUnmodifiedGgpBaseMatchAndStaysTiny() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(LONG_GAME));
        Match match = new Match("m-long", -1, 5, 10, game, "test");
        ProverStateMachine sm = new ProverStateMachine();
        sm.initialize(game.getRules());
        MachineState state = sm.getInitialState();
        match.appendState(state.getContents());
        Role hero = sm.getRoles().get(0);
        Move tick = sm.getLegalMoves(state, hero).get(0);

        // Simulate 250 steps (repeated state facts + move history + historical errors)
        for (int i = 0; i < 250; i++) {
            match.appendMoves(List.of(tick.getContents()));
            match.appendState(state.getContents());
            match.appendErrors(List.of("CE"));
        }
        String rawJson = match.toJSON();
        String compactJson = WebPlayerService.compactMatchJsonForStorage(rawJson, 15);
        JSONObject compactObj = new JSONObject(compactJson);
        assertEquals(1, compactObj.getJSONArray("states").length(), "Only latest state should be persisted");
        assertEquals(250, compactObj.getJSONArray("moves").length(), "Move history must be preserved");
        assertEquals(0, compactObj.getJSONArray("errors").length());

        // Compressed payload should stay vastly under Datastore's 1 MB entity limit
        byte[] compressedMatch = DatastoreMatchStore.compressUtf8(compactJson);
        assertTrue(compressedMatch.length < 10_000, "Expected < 10KB compressed, got " + compressedMatch.length);
        assertTrue(compactJson.length() < rawJson.length() / 5);

        // Verify unmodified ggp-base Match constructor + StateMachineGamer.resetStateFromMatch() work cleanly
        Match restored = new Match(compactJson, game, null);
        assertEquals(250, restored.getMoveHistory().size());
        SampleSearchLightGamer gamer = new SampleSearchLightGamer();
        gamer.setMatch(restored);
        gamer.setRoleName(GdlPool.getConstant("hero"));
        gamer.resetStateFromMatch();
        assertEquals(state.getContents(), gamer.getCurrentState().getContents());
    }
}
