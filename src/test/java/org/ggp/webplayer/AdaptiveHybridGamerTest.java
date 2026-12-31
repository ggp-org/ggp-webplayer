package org.ggp.webplayer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.ggp.base.player.gamer.statemachine.StateMachineGamer;
import org.ggp.base.player.gamer.statemachine.sample.SampleSearchLightGamer;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.gdl.grammar.GdlConstant;
import org.ggp.base.util.gdl.grammar.GdlPool;
import org.ggp.base.util.gdl.grammar.GdlTerm;
import org.ggp.base.util.match.Match;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.StateMachine;
import org.ggp.base.util.statemachine.implementation.prover.ProverStateMachine;
import org.junit.jupiter.api.Test;

class AdaptiveHybridGamerTest {
    // 4-step single-player puzzle where only the exact sequence (a -> b -> c -> d) scores 100.
    private static final String FOUR_STEP_PUZZLE = """
        (role hero)
        (init (pos 0))
        (init (step 0))
        (legal hero a)
        (legal hero b)
        (legal hero c)
        (legal hero d)
        (<= (next (pos 1)) (true (pos 0)) (does hero a))
        (<= (next (pos 2)) (true (pos 1)) (does hero b))
        (<= (next (pos 3)) (true (pos 2)) (does hero c))
        (<= (next (pos 4)) (true (pos 3)) (does hero d))
        (<= (next (pos 0)) (true (pos 0)) (not (does hero a)))
        (<= (next (pos 0)) (true (pos 1)) (not (does hero b)))
        (<= (next (pos 0)) (true (pos 2)) (not (does hero c)))
        (<= (next (pos 0)) (true (pos 3)) (not (does hero d)))
        (<= (next (step 1)) (true (step 0)))
        (<= (next (step 2)) (true (step 1)))
        (<= (next (step 3)) (true (step 2)))
        (<= (next (step 4)) (true (step 3)))
        (<= terminal (true (pos 4)))
        (<= terminal (true (step 4)))
        (<= (goal hero 100) (true (pos 4)))
        (<= (goal hero 0) (not (true (pos 4))))
        """;

    // Standard Tic-Tac-Toe (2-player alternating zero-sum game)
    private static final String TIC_TAC_TOE = """
        (role xplayer)
        (role oplayer)
        (init (cell 1 1 b)) (init (cell 1 2 b)) (init (cell 1 3 b))
        (init (cell 2 1 b)) (init (cell 2 2 b)) (init (cell 2 3 b))
        (init (cell 3 1 b)) (init (cell 3 2 b)) (init (cell 3 3 b))
        (init (control xplayer))
        (<= (next (cell ?m ?n x)) (does xplayer (mark ?m ?n)) (true (cell ?m ?n b)))
        (<= (next (cell ?m ?n o)) (does oplayer (mark ?m ?n)) (true (cell ?m ?n b)))
        (<= (next (cell ?m ?n ?w)) (true (cell ?m ?n ?w)) (distinct ?w b))
        (<= (next (cell ?m ?n b)) (does ?w (mark ?j ?k)) (true (cell ?m ?n b)) (or (distinct ?m ?j) (distinct ?n ?k)))
        (<= (next (control xplayer)) (true (control oplayer)))
        (<= (next (control oplayer)) (true (control xplayer)))
        (<= (row ?m ?x) (true (cell ?m 1 ?x)) (true (cell ?m 2 ?x)) (true (cell ?m 3 ?x)))
        (<= (column ?n ?x) (true (cell 1 ?n ?x)) (true (cell 2 ?n ?x)) (true (cell 3 ?n ?x)))
        (<= (diagonal ?x) (true (cell 1 1 ?x)) (true (cell 2 2 ?x)) (true (cell 3 3 ?x)))
        (<= (diagonal ?x) (true (cell 1 3 ?x)) (true (cell 2 2 ?x)) (true (cell 3 1 ?x)))
        (<= (line ?x) (row ?m ?x))
        (<= (line ?x) (column ?m ?x))
        (<= (line ?x) (diagonal ?x))
        (<= open (true (cell ?m ?n b)))
        (<= (legal ?w (mark ?x ?y)) (true (cell ?x ?y b)) (true (control ?w)))
        (<= (legal xplayer noop) (true (control oplayer)))
        (<= (legal oplayer noop) (true (control xplayer)))
        (<= (goal xplayer 100) (line x))
        (<= (goal xplayer 50) (not (line x)) (not (line o)) (not open))
        (<= (goal xplayer 0) (line o))
        (<= (goal xplayer 0) (not (line x)) (not (line o)) open)
        (<= (goal oplayer 100) (line o))
        (<= (goal oplayer 50) (not (line x)) (not (line o)) (not open))
        (<= (goal oplayer 0) (line x))
        (<= (goal oplayer 0) (not (line x)) (not (line o)) open)
        (<= terminal (line x))
        (<= terminal (line o))
        (<= terminal (not open))
        """;

    // Simultaneous 2-player game where 'safe' always scores 80, while 'gamble' scores 100 only if opp plays 'b'
    // and 0 if opp plays 'a' (and opp always prefers 'a' because 'a' scores 100 for opp vs gamble, 50 vs safe).
    private static final String SIMULTANEOUS_DOMINANCE = """
        (role p1)
        (role p2)
        (init (turn 0))
        (<= (legal p1 safe) (true (turn 0)))
        (<= (legal p1 gamble) (true (turn 0)))
        (<= (legal p2 a) (true (turn 0)))
        (<= (legal p2 b) (true (turn 0)))
        (<= (next (outcome ?m1 ?m2)) (does p1 ?m1) (does p2 ?m2))
        (<= terminal (true (outcome ?m1 ?m2)))
        (<= (goal p1 80) (true (outcome safe a)))
        (<= (goal p1 80) (true (outcome safe b)))
        (<= (goal p1 0) (true (outcome gamble a)))
        (<= (goal p1 100) (true (outcome gamble b)))
        (<= (goal p2 50) (true (outcome safe a)))
        (<= (goal p2 20) (true (outcome safe b)))
        (<= (goal p2 100) (true (outcome gamble a)))
        (<= (goal p2 0) (true (outcome gamble b)))
        """;

    @Test
    void solvesMultiStepSinglePlayerPuzzleOptimally() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(FOUR_STEP_PUZZLE));
        BoundedCachedStateMachine.Cache smCache = new BoundedCachedStateMachine.Cache(4, 512);
        MatchSearchMemory memory = new MatchSearchMemory();

        Match match = new Match("puzzle-1", -1, 5, 5, game, null);
        AdaptiveHybridGamer gamer = new AdaptiveHybridGamer(800L, smCache, memory);
        gamer.setMatch(match);
        gamer.setRoleName(GdlPool.getConstant("hero"));
        gamer.metaGame(System.currentTimeMillis() + 5000);

        StateMachine refSm = new ProverStateMachine();
        refSm.initialize(game.getRules());
        MachineState state = refSm.getInitialState();
        Role hero = refSm.getRoles().get(0);

        int steps = 0;
        while (!refSm.isTerminal(state) && steps < 10) {
            GdlTerm chosen = gamer.selectMove(System.currentTimeMillis() + 5000);
            List<GdlTerm> jointTerms = List.of(chosen);
            match.appendMoves(jointTerms);
            state = refSm.getNextState(state, List.of(refSm.getMoveFromTerm(chosen)));
            steps++;
        }

        assertTrue(refSm.isTerminal(state));
        assertEquals(100, refSm.getGoal(state, hero));
        assertEquals(4, steps);
    }

    @Test
    void shortCircuitsSingleLegalMoveQuickly() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(TIC_TAC_TOE));
        BoundedCachedStateMachine.Cache smCache = new BoundedCachedStateMachine.Cache(4, 512);
        AdaptiveHybridGamer gamer = new AdaptiveHybridGamer(2500L, smCache, new MatchSearchMemory());

        Match match = new Match("noop-1", -1, 5, 15, game, null);
        gamer.setMatch(match);
        gamer.setRoleName(GdlPool.getConstant("oplayer")); // oplayer only has noop on turn 1
        gamer.metaGame(System.currentTimeMillis() + 5000);

        long t0 = System.currentTimeMillis();
        GdlTerm move = gamer.selectMove(t0 + 15_000);
        long elapsed = System.currentTimeMillis() - t0;

        assertEquals("noop", move.toString());
        assertTrue(elapsed < 500L, "Expected single-move short-circuit < 500ms, took " + elapsed + "ms");
    }

    @Test
    void respectsMaxThinkTimeCapAndCacheReuse() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(TIC_TAC_TOE));
        BoundedCachedStateMachine.Cache smCache = new BoundedCachedStateMachine.Cache(2, 512);

        BoundedCachedStateMachine first = smCache.getOrCreate(game.getRules());
        BoundedCachedStateMachine second = smCache.getOrCreate(game.getRules());
        assertSame(first, second, "Identical rules should hit BoundedCachedStateMachine.Cache");

        AdaptiveHybridGamer gamer = new AdaptiveHybridGamer(150L, smCache, new MatchSearchMemory());
        Match match = new Match("cap-1", -1, 5, 15, game, null);
        gamer.setMatch(match);
        gamer.setRoleName(GdlPool.getConstant("xplayer"));
        gamer.metaGame(System.currentTimeMillis() + 5000);

        long t0 = System.currentTimeMillis();
        GdlTerm move = gamer.selectMove(t0 + 15_000);
        long elapsed = System.currentTimeMillis() - t0;

        assertNotNull(move);
        assertTrue(elapsed < 800L, "Expected gamer to respect 150ms think cap well below 15s clock, took " + elapsed + "ms");
    }

    @Test
    @org.junit.jupiter.api.Tag("slow")
    void playsStrongTicTacToeHeadToHeadAgainstSampleSearchLight() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(TIC_TAC_TOE));
        BoundedCachedStateMachine.Cache smCache = new BoundedCachedStateMachine.Cache(4, 1024);

        // Run 4 full games (2 as xplayer, 2 as oplayer) with tight 350ms think budget.
        int hybridTotal = 0;
        int baselineTotal = 0;
        for (int i = 0; i < 4; i++) {
            boolean hybridIsX = (i % 2 == 0);
            int[] scores = playTwoPlayerMatch(game, smCache, hybridIsX, 350L);
            int hybridScore = hybridIsX ? scores[0] : scores[1];
            int baselineScore = hybridIsX ? scores[1] : scores[0];
            hybridTotal += hybridScore;
            baselineTotal += baselineScore;
            assertTrue(hybridScore >= 50, "AdaptiveHybridGamer should not lose Tic-Tac-Toe to SampleSearchLightGamer (scored " + hybridScore + ")");
        }
        assertTrue(
            hybridTotal >= baselineTotal,
            "Expected AdaptiveHybridGamer (" + hybridTotal + ") >= SampleSearchLightGamer (" + baselineTotal + ")"
        );
    }

    @Test
    void picksHighExpectedValueMoveInSimultaneousGame() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(SIMULTANEOUS_DOMINANCE));
        BoundedCachedStateMachine.Cache smCache = new BoundedCachedStateMachine.Cache(4, 512);
        AdaptiveHybridGamer gamer = new AdaptiveHybridGamer(120L, smCache, new MatchSearchMemory());

        Match match = new Match("sim-1", -1, 5, 5, game, null);
        gamer.setMatch(match);
        gamer.setRoleName(GdlPool.getConstant("p1"));
        gamer.metaGame(System.currentTimeMillis() + 5000);

        // Because p2 strongly prefers 'a' (100 vs gamble, 50 vs safe), decoupled UCT converges p1 to 'safe' (80 vs 0).
        GdlTerm move = gamer.selectMove(System.currentTimeMillis() + 5000);
        assertEquals("safe", move.toString());
    }

    private static int[] playTwoPlayerMatch(
        Game game,
        BoundedCachedStateMachine.Cache smCache,
        boolean hybridIsFirst,
        long hybridThinkMs
    ) throws Exception {
        StateMachine refSm = new ProverStateMachine();
        refSm.initialize(game.getRules());
        List<Role> roles = refSm.getRoles();
        GdlConstant role0 = roles.get(0).getName();
        GdlConstant role1 = roles.get(1).getName();

        StateMachineGamer p0 = hybridIsFirst
            ? new AdaptiveHybridGamer(hybridThinkMs, smCache, new MatchSearchMemory())
            : new SampleSearchLightGamer();
        StateMachineGamer p1 = hybridIsFirst
            ? new SampleSearchLightGamer()
            : new AdaptiveHybridGamer(hybridThinkMs, smCache, new MatchSearchMemory());

        Match m0 = new Match("h2h-0", -1, 5, 5, game, null);
        Match m1 = new Match("h2h-1", -1, 5, 5, game, null);
        p0.setMatch(m0);
        p0.setRoleName(role0);
        p1.setMatch(m1);
        p1.setRoleName(role1);

        long now = System.currentTimeMillis();
        p0.metaGame(now + 5000);
        p1.metaGame(now + 5000);

        MachineState state = refSm.getInitialState();
        while (!refSm.isTerminal(state)) {
            long deadline = System.currentTimeMillis() + 5000;
            GdlTerm t0 = p0.selectMove(deadline);
            GdlTerm t1 = p1.selectMove(deadline);
            List<GdlTerm> jointTerms = Arrays.asList(t0, t1);
            m0.appendMoves(jointTerms);
            m1.appendMoves(jointTerms);
            List<Move> jointMoves = Arrays.asList(refSm.getMoveFromTerm(t0), refSm.getMoveFromTerm(t1));
            state = refSm.getNextState(state, jointMoves);
        }
        return new int[] {
            refSm.getGoal(state, roles.get(0)),
            refSm.getGoal(state, roles.get(1))
        };
    }
}
