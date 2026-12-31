package org.ggp.webplayer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.ggp.base.player.gamer.statemachine.StateMachineGamer;
import org.ggp.base.player.gamer.statemachine.sample.SampleSearchLightGamer;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.gdl.grammar.GdlPool;
import org.ggp.base.util.gdl.grammar.GdlTerm;
import org.ggp.base.util.match.Match;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.StateMachine;
import org.ggp.base.util.statemachine.implementation.prover.ProverStateMachine;
import org.ggp.webplayer.ProteusMatchMemory.OnlineSymbolicValueLearner;
import org.junit.jupiter.api.Test;

class ProteusGamerTest {
    // Embedded 5x5 Mini-Breakthrough (no sibling repo dependency, preserves distinctCell + plusplus structure).
    private static final String MINI_BREAKTHROUGH = """
        (role white)
        (role black)
        (init (cell 1 1 white)) (init (cell 2 1 white)) (init (cell 3 1 white)) (init (cell 4 1 white)) (init (cell 5 1 white))
        (init (cell 1 2 white)) (init (cell 2 2 white)) (init (cell 3 2 white)) (init (cell 4 2 white)) (init (cell 5 2 white))
        (init (cell 1 4 black)) (init (cell 2 4 black)) (init (cell 3 4 black)) (init (cell 4 4 black)) (init (cell 5 4 black))
        (init (cell 1 5 black)) (init (cell 2 5 black)) (init (cell 3 5 black)) (init (cell 4 5 black)) (init (cell 5 5 black))
        (init (control white))
        (<= (legal white (move ?x ?y1 ?x ?y2))
            (true (control white)) (true (cell ?x ?y1 white)) (plusplus ?y1 ?y2) (cellEmpty ?x ?y2))
        (<= (legal white (move ?x1 ?y1 ?x2 ?y2))
            (true (control white)) (true (cell ?x1 ?y1 white)) (plusplus ?y1 ?y2) (plusplus ?x1 ?x2) (not (true (cell ?x2 ?y2 white))))
        (<= (legal white (move ?x1 ?y1 ?x2 ?y2))
            (true (control white)) (true (cell ?x1 ?y1 white)) (plusplus ?y1 ?y2) (plusplus ?x2 ?x1) (not (true (cell ?x2 ?y2 white))))
        (<= (legal black (move ?x ?y1 ?x ?y2))
            (true (control black)) (true (cell ?x ?y1 black)) (plusplus ?y2 ?y1) (cellEmpty ?x ?y2))
        (<= (legal black (move ?x1 ?y1 ?x2 ?y2))
            (true (control black)) (true (cell ?x1 ?y1 black)) (plusplus ?y2 ?y1) (plusplus ?x1 ?x2) (not (true (cell ?x2 ?y2 black))))
        (<= (legal black (move ?x1 ?y1 ?x2 ?y2))
            (true (control black)) (true (cell ?x1 ?y1 black)) (plusplus ?y2 ?y1) (plusplus ?x2 ?x1) (not (true (cell ?x2 ?y2 black))))
        (<= (legal white noop) (true (control black)))
        (<= (legal black noop) (true (control white)))
        (<= (next (cell ?x2 ?y2 ?player))
            (role ?player) (does ?player (move ?x1 ?y1 ?x2 ?y2)))
        (<= (next (cell ?x3 ?y3 ?state))
            (true (cell ?x3 ?y3 ?state))
            (role ?player)
            (does ?player (move ?x1 ?y1 ?x2 ?y2))
            (distinctCell ?x1 ?y1 ?x3 ?y3)
            (distinctCell ?x2 ?y2 ?x3 ?y3))
        (<= (next (control white)) (true (control black)))
        (<= (next (control black)) (true (control white)))
        (<= terminal whiteWin)
        (<= terminal blackWin)
        (<= (goal white 100) whiteWin)
        (<= (goal white 0) (not whiteWin))
        (<= (goal black 100) blackWin)
        (<= (goal black 0) (not blackWin))
        (<= (cell ?x ?y) (index ?x) (index ?y))
        (<= (cellEmpty ?x ?y) (cell ?x ?y) (not (true (cell ?x ?y white))) (not (true (cell ?x ?y black))))
        (<= (distinctCell ?x1 ?y1 ?x2 ?y2) (cell ?x1 ?y1) (cell ?x2 ?y2) (distinct ?x1 ?x2))
        (<= (distinctCell ?x1 ?y1 ?x2 ?y2) (cell ?x1 ?y1) (cell ?x2 ?y2) (distinct ?y1 ?y2))
        (<= whiteWin (index ?x) (true (cell ?x 5 white)))
        (<= blackWin (index ?x) (true (cell ?x 1 black)))
        (<= whiteWin (not blackCell))
        (<= blackWin (not whiteCell))
        (<= whiteCell (cell ?x ?y) (true (cell ?x ?y white)))
        (<= blackCell (cell ?x ?y) (true (cell ?x ?y black)))
        (index 1) (index 2) (index 3) (index 4) (index 5)
        (plusplus 1 2) (plusplus 2 3) (plusplus 3 4) (plusplus 4 5)
        """;

    // Embedded Connect Four (7x6)
    private static final String CONNECT_FOUR = """
        (role red)
        (role black)
        (init (control red))
        (<= (legal red noop) (true (control black)))
        (<= (legal red (drop ?x)) (true (control red)) (columnOpen ?x))
        (<= (legal black noop) (true (control red)))
        (<= (legal black (drop ?x)) (true (control black)) (columnOpen ?x))
        (<= (next (cell ?x 1 ?player)) (does ?player (drop ?x)) (columnEmpty ?x))
        (<= (next (cell ?x ?y2 ?player))
            (does ?player (drop ?x)) (cellOpen ?x ?y2) (succ ?y1 ?y2) (not (cellOpen ?x ?y1)))
        (<= (next (cell ?x ?y ?player)) (true (cell ?x ?y ?player)))
        (<= (next (control red)) (true (control black)))
        (<= (next (control black)) (true (control red)))
        (<= terminal (line red))
        (<= terminal (line black))
        (<= terminal (not boardOpen))
        (<= (goal red 100) (line red))
        (<= (goal red 50) (not (line red)) (not (line black)) (not boardOpen))
        (<= (goal red 0) (line black))
        (<= (goal red 0) (not (line red)) (not (line black)) boardOpen)
        (<= (goal black 100) (line black))
        (<= (goal black 50) (not (line red)) (not (line black)) (not boardOpen))
        (<= (goal black 0) (line red))
        (<= (goal black 0) (not (line red)) (not (line black)) boardOpen)
        (<= (cellOpen ?x ?y) (x ?x) (y ?y) (not (true (cell ?x ?y red))) (not (true (cell ?x ?y black))))
        (<= (columnOpen ?x) (cellOpen ?x 6))
        (<= (columnEmpty ?x) (cellOpen ?x 1))
        (<= boardOpen (x ?x) (columnOpen ?x))
        (<= (line ?p) (true (cell ?x1 ?y ?p)) (succ ?x1 ?x2) (succ ?x2 ?x3) (succ ?x3 ?x4)
            (true (cell ?x2 ?y ?p)) (true (cell ?x3 ?y ?p)) (true (cell ?x4 ?y ?p)))
        (<= (line ?p) (true (cell ?x ?y1 ?p)) (succ ?y1 ?y2) (succ ?y2 ?y3) (succ ?y3 ?y4)
            (true (cell ?x ?y2 ?p)) (true (cell ?x ?y3 ?p)) (true (cell ?x ?y4 ?p)))
        (<= (line ?p) (true (cell ?x1 ?y1 ?p)) (succ ?x1 ?x2) (succ ?x2 ?x3) (succ ?x3 ?x4)
            (succ ?y1 ?y2) (succ ?y2 ?y3) (succ ?y3 ?y4)
            (true (cell ?x2 ?y2 ?p)) (true (cell ?x3 ?y3 ?p)) (true (cell ?x4 ?y4 ?p)))
        (<= (line ?p) (true (cell ?x1 ?y4 ?p)) (succ ?x1 ?x2) (succ ?x2 ?x3) (succ ?x3 ?x4)
            (succ ?y3 ?y4) (succ ?y2 ?y3) (succ ?y1 ?y2)
            (true (cell ?x2 ?y3 ?p)) (true (cell ?x3 ?y2 ?p)) (true (cell ?x4 ?y1 ?p)))
        (succ 1 2) (succ 2 3) (succ 3 4) (succ 4 5) (succ 5 6) (succ 6 7)
        (x 1) (x 2) (x 3) (x 4) (x 5) (x 6) (x 7)
        (y 1) (y 2) (y 3) (y 4) (y 5) (y 6)
        """;

    // 7-step puzzle with branching factor 5 (5^7 = 78,125 leaf paths >> 1,200 plain BFS cap).
    // IW(1) discovers each new (pos k) atom cleanly and solves it rapidly.
    private static final String DEEP_COMBINATORIAL_PUZZLE = """
        (role hero)
        (init (pos 0))
        (init (step 0))
        (legal hero a) (legal hero b) (legal hero c) (legal hero d) (legal hero e)
        (<= (next (pos 1)) (true (pos 0)) (does hero a))
        (<= (next (pos 2)) (true (pos 1)) (does hero b))
        (<= (next (pos 3)) (true (pos 2)) (does hero c))
        (<= (next (pos 4)) (true (pos 3)) (does hero d))
        (<= (next (pos 5)) (true (pos 4)) (does hero e))
        (<= (next (pos 6)) (true (pos 5)) (does hero a))
        (<= (next (pos 7)) (true (pos 6)) (does hero b))
        (<= (next (pos ?p)) (true (pos ?p)) (not (advances ?p)))
        (<= (advances 0) (does hero a))
        (<= (advances 1) (does hero b))
        (<= (advances 2) (does hero c))
        (<= (advances 3) (does hero d))
        (<= (advances 4) (does hero e))
        (<= (advances 5) (does hero a))
        (<= (advances 6) (does hero b))
        (<= (next (step ?s2)) (true (step ?s1)) (succ ?s1 ?s2))
        (succ 0 1) (succ 1 2) (succ 2 3) (succ 3 4) (succ 4 5) (succ 5 6) (succ 6 7)
        (<= terminal (true (pos 7)))
        (<= terminal (true (step 7)))
        (<= (goal hero 100) (true (pos 7)))
        (<= (goal hero 0) (not (true (pos 7))))
        """;

    // Repeated Rock-Paper-Scissors (5 rounds) to test RM+ opponent history exploitation.
    private static final String REPEATED_RPS = """
        (role p1)
        (role p2)
        (init (round 0))
        (init (score 0))
        (legal p1 rock) (legal p1 paper) (legal p1 scissors)
        (legal p2 rock) (legal p2 paper) (legal p2 scissors)
        (<= (next (round ?r2)) (true (round ?r1)) (succ ?r1 ?r2))
        (<= (next (last ?m1 ?m2)) (does p1 ?m1) (does p2 ?m2))
        (<= (next (score 100)) (does p1 paper) (does p2 rock))
        (<= (next (score 100)) (does p1 rock) (does p2 scissors))
        (<= (next (score 100)) (does p1 scissors) (does p2 paper))
        (<= (next (score 50)) (does p1 ?m) (does p2 ?m))
        (<= (next (score 0)) (does p1 rock) (does p2 paper))
        (<= (next (score 0)) (does p1 paper) (does p2 scissors))
        (<= (next (score 0)) (does p1 scissors) (does p2 rock))
        (succ 0 1) (succ 1 2) (succ 2 3) (succ 3 4) (succ 4 5)
        (<= terminal (true (round 5)))
        (<= (goal p1 ?s) (true (score ?s)))
        (<= (goal p2 100) (true (score 0)))
        (<= (goal p2 50) (true (score 50)))
        (<= (goal p2 0) (true (score 100)))
        """;

    @Test
    void joinOptimizerPreservesSemanticsOnBreakthroughAndConnectFourGdl() throws Exception {
        verifyJoinOptimizationEquivalence(MINI_BREAKTHROUGH, 3);
        verifyJoinOptimizationEquivalence(CONNECT_FOUR, 3);
    }

    // Embedded Pentago rulesheet preserving exact row/col/diag + globalIndex + ++ + cellHolds structure.
    private static final String CROWDED_PENTAGO_RULES = """
        (role red)
        (role black)
        (init (placeControl red))
        (<= (legal ?player (place ?q ?x ?y)) (role ?player) (true (placeControl ?player)) (cellEmpty ?q ?x ?y))
        (<= (legal ?player (rotate ?q ?dir)) (quadrant ?q) (direction ?dir) (role ?player) (true (rotateControl ?player)))
        (<= (legal ?player noop) (role ?player) (not (true (placeControl ?player))) (not (true (rotateControl ?player))))
        (<= (next (cellHolds ?q ?x ?y ?player)) (role ?player) (does ?player (place ?q ?x ?y)))
        (<= (next (cellHolds ?q ?x ?y ?state)) (true (cellHolds ?q ?x ?y ?state)) (role ?player) (does ?player (place ?qAny ?xAny ?yAny)))
        (<= (next (cellHolds ?q ?x2 ?y2 ?state)) (role ?player) (does ?player (rotate ?q ?dir)) (true (cellHolds ?q ?x1 ?y1 ?state)) (rotation ?dir ?x1 ?y1 ?x2 ?y2))
        (<= (next (cellHolds ?q1 ?x ?y ?state)) (role ?player) (does ?player (rotate ?q2 ?dirAny)) (true (cellHolds ?q1 ?x ?y ?state)) (distinct ?q1 ?q2))
        (<= (next (rotateControl red)) (true (placeControl red)))
        (<= (next (placeControl red)) (true (rotateControl black)))
        (<= (next (rotateControl black)) (true (placeControl black)))
        (<= (next (placeControl black)) (true (rotateControl red)))
        (<= terminal (line red))
        (<= terminal (line black))
        (<= terminal (not boardOpen))
        (<= (goal red 100) (line red) (not (line black)))
        (<= (goal red 50) (not (line red)) (not (line black)) (not boardOpen))
        (<= (goal red 50) (line red) (line black))
        (<= (goal red 0) (line black) (not (line red)))
        (<= (goal red 0) (not (line red)) (not (line black)) boardOpen)
        (<= (goal black 100) (line black) (not (line red)))
        (<= (goal black 50) (not (line red)) (not (line black)) (not boardOpen))
        (<= (goal black 50) (line red) (line black))
        (<= (goal black 0) (line red) (not (line black)))
        (<= (goal black 0) (not (line red)) (not (line black)) boardOpen)
        (<= (line ?player) (row ?player))
        (<= (line ?player) (col ?player))
        (<= (line ?player) (diag ?player))
        (<= (row ?player)
            (role ?player)
            (true (cellHolds ?q1 ?x1 ?y1 ?player)) (globalIndex ?q1 ?x1 ?y1 ?x1G ?yG) (++ ?x1G ?x2G)
            (true (cellHolds ?q2 ?x2 ?y2 ?player)) (globalIndex ?q2 ?x2 ?y2 ?x2G ?yG) (++ ?x2G ?x3G)
            (true (cellHolds ?q3 ?x3 ?y3 ?player)) (globalIndex ?q3 ?x3 ?y3 ?x3G ?yG) (++ ?x3G ?x4G)
            (true (cellHolds ?q4 ?x4 ?y4 ?player)) (globalIndex ?q4 ?x4 ?y4 ?x4G ?yG) (++ ?x4G ?x5G)
            (true (cellHolds ?q5 ?x5 ?y5 ?player)) (globalIndex ?q5 ?x5 ?y5 ?x5G ?yG))
        (<= (col ?player)
            (role ?player)
            (true (cellHolds ?q1 ?x1 ?y1 ?player)) (globalIndex ?q1 ?x1 ?y1 ?xG ?y1G) (++ ?y1G ?y2G)
            (true (cellHolds ?q2 ?x2 ?y2 ?player)) (globalIndex ?q2 ?x2 ?y2 ?xG ?y2G) (++ ?y2G ?y3G)
            (true (cellHolds ?q3 ?x3 ?y3 ?player)) (globalIndex ?q3 ?x3 ?y3 ?xG ?y3G) (++ ?y3G ?y4G)
            (true (cellHolds ?q4 ?x4 ?y4 ?player)) (globalIndex ?q4 ?x4 ?y4 ?xG ?y4G) (++ ?y4G ?y5G)
            (true (cellHolds ?q5 ?x5 ?y5 ?player)) (globalIndex ?q5 ?x5 ?y5 ?xG ?y5G))
        (<= (diag ?player)
            (role ?player)
            (true (cellHolds ?q1 ?x1 ?y1 ?player)) (globalIndex ?q1 ?x1 ?y1 ?x1G ?y1G) (++ ?x1G ?x2G) (++ ?y1G ?y2G)
            (true (cellHolds ?q2 ?x2 ?y2 ?player)) (globalIndex ?q2 ?x2 ?y2 ?x2G ?y2G) (++ ?x2G ?x3G) (++ ?y2G ?y3G)
            (true (cellHolds ?q3 ?x3 ?y3 ?player)) (globalIndex ?q3 ?x3 ?y3 ?x3G ?y3G) (++ ?x3G ?x4G) (++ ?y3G ?y4G)
            (true (cellHolds ?q4 ?x4 ?y4 ?player)) (globalIndex ?q4 ?x4 ?y4 ?x4G ?y4G) (++ ?x4G ?x5G) (++ ?y4G ?y5G)
            (true (cellHolds ?q5 ?x5 ?y5 ?player)) (globalIndex ?q5 ?x5 ?y5 ?x5G ?y5G))
        (<= (diag ?player)
            (role ?player)
            (true (cellHolds ?q1 ?x1 ?y1 ?player)) (globalIndex ?q1 ?x1 ?y1 ?x1G ?y5G) (++ ?x1G ?x2G) (++ ?y4G ?y5G)
            (true (cellHolds ?q2 ?x2 ?y2 ?player)) (globalIndex ?q2 ?x2 ?y2 ?x2G ?y4G) (++ ?x2G ?x3G) (++ ?y3G ?y4G)
            (true (cellHolds ?q3 ?x3 ?y3 ?player)) (globalIndex ?q3 ?x3 ?y3 ?x3G ?y3G) (++ ?x3G ?x4G) (++ ?y2G ?y3G)
            (true (cellHolds ?q4 ?x4 ?y4 ?player)) (globalIndex ?q4 ?x4 ?y4 ?x4G ?y2G) (++ ?x4G ?x5G) (++ ?y1G ?y2G)
            (true (cellHolds ?q5 ?x5 ?y5 ?player)) (globalIndex ?q5 ?x5 ?y5 ?x5G ?y1G))
        (<= (globalIndex 1 ?x ?y ?xG ?yG) (+ 3 ?x ?xG) (+ 3 ?y ?yG))
        (<= (globalIndex 2 ?x ?y ?x ?yG) (index ?x) (+ 3 ?y ?yG))
        (<= (globalIndex 3 ?x ?y ?x ?y) (index ?x) (index ?y))
        (<= (globalIndex 4 ?x ?y ?xG ?y) (+ 3 ?x ?xG) (index ?y))
        (<= (rotation clockwise ?x1 ?y1 ?x2 ?y2) (verticalFlip ?y1 ?x1 ?x2 ?y2))
        (<= (rotation counterclockwise ?x1 ?y1 ?x2 ?y2) (horizontalFlip ?y1 ?x1 ?x2 ?y2))
        (<= (horizontalFlip 1 ?y 3 ?y) (index ?y))
        (<= (horizontalFlip 2 ?y 2 ?y) (index ?y))
        (<= (horizontalFlip 3 ?y 1 ?y) (index ?y))
        (<= (verticalFlip ?x 1 ?x 3) (index ?x))
        (<= (verticalFlip ?x 2 ?x 2) (index ?x))
        (<= (verticalFlip ?x 3 ?x 1) (index ?x))
        (<= (cell ?q ?x ?y) (quadrant ?q) (index ?x) (index ?y))
        (<= (cellEmpty ?q ?x ?y) (cell ?q ?x ?y) (not (true (cellHolds ?q ?x ?y red))) (not (true (cellHolds ?q ?x ?y black))))
        (<= boardOpen (cellEmpty ?q ?x ?y))
        (index 1) (index 2) (index 3)
        (quadrant 1) (quadrant 2) (quadrant 3) (quadrant 4)
        (direction clockwise) (direction counterclockwise)
        (++ 1 2) (++ 2 3) (++ 3 4) (++ 4 5) (++ 5 6)
        (+ 3 1 4) (+ 3 2 5) (+ 3 3 6)
        """;

    @Test
    void joinOptimizerDoesNotCauseCartesianBlowupOnCrowdedPentagoAndCheckers() throws Exception {
        Game pentagoGame = Game.createEphemeralGame(Game.preprocessRulesheet(CROWDED_PENTAGO_RULES));
        ProverStateMachine rawSm = new ProverStateMachine();
        rawSm.initialize(pentagoGame.getRules());
        ProteusGameProfile profile = ProteusGameProfile.build(pentagoGame.getRules(), 512);
        StateMachine optSm = profile.stateMachine();

        // 24 pieces (12 red, 12 black) with no 5-in-a-row line — old optimizer exploded N^5 here.
        MachineState crowded = makeState(
            "(placeControl red)",
            "(cellHolds 2 1 3 red)", "(cellHolds 2 2 3 red)", "(cellHolds 2 3 2 red)", "(cellHolds 2 2 1 red)",
            "(cellHolds 1 1 2 red)", "(cellHolds 1 3 1 red)",
            "(cellHolds 3 1 3 red)", "(cellHolds 3 3 3 red)", "(cellHolds 3 2 2 red)", "(cellHolds 3 3 1 red)",
            "(cellHolds 4 1 2 red)", "(cellHolds 4 3 2 red)",
            "(cellHolds 2 3 3 black)", "(cellHolds 2 1 2 black)", "(cellHolds 2 2 2 black)", "(cellHolds 2 3 1 black)",
            "(cellHolds 1 3 3 black)", "(cellHolds 1 2 2 black)", "(cellHolds 1 1 1 black)",
            "(cellHolds 3 1 2 black)", "(cellHolds 3 1 1 black)", "(cellHolds 3 2 1 black)",
            "(cellHolds 4 1 3 black)", "(cellHolds 4 3 3 black)"
        );
        assertFalse(rawSm.isTerminal(crowded), "Fixture state should be non-terminal");

        List<Role> roles = rawSm.getRoles();
        long t0 = System.nanoTime();
        boolean optTerminal = optSm.isTerminal(crowded);
        Set<Move> rawRed = new HashSet<>(rawSm.getLegalMoves(crowded, roles.get(0)));
        Set<Move> optRed = new HashSet<>(optSm.getLegalMoves(crowded, roles.get(0)));
        Set<Move> rawBlack = new HashSet<>(rawSm.getLegalMoves(crowded, roles.get(1)));
        Set<Move> optBlack = new HashSet<>(optSm.getLegalMoves(crowded, roles.get(1)));
        List<Move> sampleJoint = List.of(rawSm.getLegalMoves(crowded, roles.get(0)).get(0), rawSm.getLegalMoves(crowded, roles.get(1)).get(0));
        MachineState rawNext = rawSm.getNextState(crowded, sampleJoint);
        MachineState optNext = optSm.getNextState(crowded, sampleJoint);
        long evalMs = (System.nanoTime() - t0) / 1_000_000L;

        assertFalse(optTerminal);
        assertEquals(rawRed, optRed);
        assertEquals(rawBlack, optBlack);
        assertEquals(rawNext, optNext);
        assertTrue(evalMs < 500L, "Expected crowded Pentago evaluation < 500ms, took " + evalMs + "ms");

        // Also run ProteusGamer move selection from the crowded state and verify latency stays bounded.
        Match match = new Match("pentago-crowded", -1, 5, 5, pentagoGame, null);
        match.appendState(crowded.getContents());
        ProteusGameProfile.Cache cache = new ProteusGameProfile.Cache(2, 512);
        ProteusGamer gamer = new ProteusGamer(400L, cache, new ProteusMatchMemory());
        gamer.setMatch(match);
        gamer.setRoleName(GdlPool.getConstant("red"));
        gamer.resetStateFromMatch();
        long selectStart = System.nanoTime();
        Move chosen = gamer.stateMachineSelectMove(System.currentTimeMillis() + 1500L);
        long selectMs = (System.nanoTime() - selectStart) / 1_000_000L;
        assertTrue(rawRed.contains(chosen), "Chosen move must be legal: " + chosen);
        assertTrue(selectMs < 1500L, "Expected ProteusGamer crowded Pentago move < 1500ms, took " + selectMs + "ms");

        // Checkers-style rule: multi-arg (true (cell ?x ?y b)) must never be hoisted before (pawnmove ...).
        String checkersRules = """
            (role red)
            (role black)
            (<= (legal ?player (move ?piece ?u ?v ?x ?y))
                (true (control ?player))
                (true (cell ?u ?v ?piece))
                (piece_owner_type ?piece ?player pawn)
                (pawnmove ?player ?u ?v ?x ?y)
                (true (cell ?x ?y b)))
            """;
        Game checkers = Game.createEphemeralGame(Game.preprocessRulesheet(checkersRules));
        List<org.ggp.base.util.gdl.grammar.Gdl> optRules = ProteusGameProfile.GdlJoinOptimizer.optimizeRules(checkers.getRules());
        if (optRules != null) {
            for (var gdl : optRules) {
                if (gdl instanceof org.ggp.base.util.gdl.grammar.GdlRule r
                    && r.getHead().getName().equals(GdlPool.LEGAL)) {
                    int pawnMoveIdx = -1;
                    int emptyCellIdx = -1;
                    for (int i = 0; i < r.arity(); i++) {
                        String lit = r.getBody().get(i).toString();
                        if (lit.contains("pawnmove")) {
                            pawnMoveIdx = i;
                        }
                        if (lit.contains("( cell ?x ?y b )") || lit.contains("(cell ?x ?y b)")) {
                            emptyCellIdx = i;
                        }
                    }
                    assertTrue(pawnMoveIdx >= 0 && emptyCellIdx > pawnMoveIdx,
                        "Expected (true (cell ?x ?y b)) to stay after (pawnmove ...), got: " + r);
                }
            }
        }
    }

    private static void verifyJoinOptimizationEquivalence(String rulesheet, int plies) throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(rulesheet));
        ProverStateMachine rawSm = new ProverStateMachine();
        rawSm.initialize(game.getRules());

        ProteusGameProfile profile = ProteusGameProfile.build(game.getRules(), 512);
        StateMachine optSm = profile.stateMachine();

        assertEquals(rawSm.getRoles(), optSm.getRoles());
        assertEquals(rawSm.getInitialState(), optSm.getInitialState());

        MachineState state = rawSm.getInitialState();
        List<Role> roles = rawSm.getRoles();
        for (int p = 0; p < plies && !rawSm.isTerminal(state); p++) {
            assertEquals(rawSm.isTerminal(state), optSm.isTerminal(state));
            List<Move> chosenJoint = new java.util.ArrayList<>();
            for (Role role : roles) {
                Set<Move> rawLegals = new HashSet<>(rawSm.getLegalMoves(state, role));
                Set<Move> optLegals = new HashSet<>(optSm.getLegalMoves(state, role));
                assertEquals(rawLegals, optLegals, "Legal moves mismatch at ply " + p + " for " + role);
                chosenJoint.add(rawSm.getLegalMoves(state, role).get(p % rawLegals.size()));
            }
            MachineState rawNext = rawSm.getNextState(state, chosenJoint);
            MachineState optNext = optSm.getNextState(state, chosenJoint);
            assertEquals(rawNext, optNext, "Next state mismatch at ply " + p);
            state = rawNext;
        }
    }

    @Test
    void iteratedWidthAndGoalXRaySolveDeepCombinatorialPuzzle() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(DEEP_COMBINATORIAL_PUZZLE));
        ProteusGameProfile.Cache profileCache = new ProteusGameProfile.Cache(2, 512);
        ProteusMatchMemory memory = new ProteusMatchMemory();

        Match match = new Match("iw-puzzle", -1, 5, 5, game, null);
        ProteusGamer gamer = new ProteusGamer(1000L, profileCache, memory);
        gamer.setMatch(match);
        gamer.setRoleName(GdlPool.getConstant("hero"));
        gamer.metaGame(System.currentTimeMillis() + 5000);

        StateMachine refSm = new ProverStateMachine();
        refSm.initialize(game.getRules());
        MachineState state = refSm.getInitialState();
        Role hero = refSm.getRoles().get(0);

        long t0 = System.currentTimeMillis();
        int steps = 0;
        while (!refSm.isTerminal(state) && steps < 10) {
            GdlTerm term = gamer.selectMove(System.currentTimeMillis() + 5000);
            match.appendMoves(List.of(term));
            state = refSm.getNextState(state, List.of(refSm.getMoveFromTerm(term)));
            steps++;
        }
        long elapsed = System.currentTimeMillis() - t0;

        assertTrue(refSm.isTerminal(state));
        assertEquals(100, refSm.getGoal(state, hero));
        assertEquals(7, steps);
        assertTrue(elapsed < 2500L, "Expected IW(1)/IW(2) to solve 7-step puzzle quickly, took " + elapsed + "ms");
    }

    @Test
    void symbolicLearnerLearnsMaterialAndSuppressesConstantZeroIntermediateGoals() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(MINI_BREAKTHROUGH));
        ProverStateMachine sm = new ProverStateMachine();
        sm.initialize(game.getRules());
        List<Role> roles = sm.getRoles();
        Role white = roles.get(0);

        ProteusMatchMemory memory = new ProteusMatchMemory();
        MachineState state = sm.getInitialState();

        // Probe 5 distinct non-terminal states — all return constant 0 in Mini-Breakthrough.
        for (int i = 0; i < 5; i++) {
            double probed = memory.probeIntermediateGoal(sm, state, white, 0);
            if (i < 4) {
                assertEquals(0.0, probed, 1e-6);
                assertFalse(memory.isIntermediateGoalSuppressed(0));
            } else {
                assertEquals(-1.0, probed, 1e-6);
                assertTrue(memory.isIntermediateGoalSuppressed(0), "Expected constant-0 goal to be suppressed after 5 states");
            }
            List<Move> joint = sm.getLegalMoves(state, roles.get(0)).size() > 1
                ? Arrays.asList(sm.getLegalMoves(state, roles.get(0)).get(i % 5), sm.getLegalMoves(state, roles.get(1)).get(0))
                : Arrays.asList(sm.getLegalMoves(state, roles.get(0)).get(0), sm.getLegalMoves(state, roles.get(1)).get(i % 5));
            state = sm.getNextState(state, joint);
        }

        // Train OnlineSymbolicValueLearner on synthetic winning (more white pieces advanced) vs losing states.
        OnlineSymbolicValueLearner learner = memory.getOrInitLearner(2);
        MachineState winState = makeState("(cell 3 5 white)", "(cell 2 4 white)", "(cell 4 4 white)", "(cell 1 5 black)");
        MachineState loseState = makeState("(cell 3 1 black)", "(cell 2 2 black)", "(cell 4 2 black)", "(cell 5 1 white)");
        for (int i = 0; i < 12; i++) {
            learner.observeTerminal(winState, null, new double[] { 1.0, 0.0 });
            learner.observeTerminal(loseState, null, new double[] { 0.0, 1.0 });
        }

        MachineState whiteAhead = makeState("(cell 3 4 white)", "(cell 2 3 white)", "(cell 4 3 white)", "(cell 1 5 black)");
        MachineState blackAhead = makeState("(cell 3 2 black)", "(cell 2 3 black)", "(cell 4 3 black)", "(cell 5 1 white)");
        double whitePred = learner.predict(whiteAhead, 0);
        double blackPred = learner.predict(blackAhead, 0);
        assertTrue(whitePred > blackPred + 0.15,
            "Expected learner to rate white-ahead (" + whitePred + ") well above black-ahead (" + blackPred + ")");
    }

    private static MachineState makeState(String... innerTerms) throws Exception {
        Set<org.ggp.base.util.gdl.grammar.GdlSentence> contents = new HashSet<>();
        for (String inner : innerTerms) {
            contents.add((org.ggp.base.util.gdl.grammar.GdlSentence) org.ggp.base.util.gdl.factory.GdlFactory.create("(true " + inner + ")"));
        }
        return new MachineState(contents);
    }

    @Test
    void simultaneousRegretMatchingExploitsBiasedOpponent() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(REPEATED_RPS));
        ProteusGameProfile.Cache profileCache = new ProteusGameProfile.Cache(2, 512);
        ProteusGamer gamer = new ProteusGamer(450L, profileCache, new ProteusMatchMemory());

        Match match = new Match("rps-1", -1, 5, 5, game, null);
        // Simulate 4 prior rounds where p2 exclusively played 'rock'.
        GdlTerm paperTerm = GdlPool.getConstant("paper");
        GdlTerm rockTerm = GdlPool.getConstant("rock");
        for (int i = 0; i < 4; i++) {
            match.appendMoves(Arrays.asList(paperTerm, rockTerm));
        }
        gamer.setMatch(match);
        gamer.setRoleName(GdlPool.getConstant("p1"));
        gamer.resetStateFromMatch();
        // Fast-forward match state to round 4 using stateMachine
        StateMachine sm = gamer.getStateMachine();
        MachineState s = sm.getInitialState();
        List<Move> pr = Arrays.asList(sm.getMoveFromTerm(paperTerm), sm.getMoveFromTerm(rockTerm));
        for (int i = 0; i < 4; i++) {
            s = sm.getNextState(s, pr);
        }
        match.appendState(s.getContents());
        gamer.resetStateFromMatch();

        GdlTerm chosen = gamer.stateMachineSelectMove(System.currentTimeMillis() + 5000).getContents();
        assertEquals("paper", chosen.toString(), "Expected RM+ with opponent history modeling to counter rock with paper");
    }

    @Test
    @org.junit.jupiter.api.Tag("slow")
    void outperformsBaselineAndMatchesOrBeatsPhase1OnMiniBreakthroughHeadToHead() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(MINI_BREAKTHROUGH));
        ProteusGameProfile.Cache proteusCache = new ProteusGameProfile.Cache(2, 1024);
        BoundedCachedStateMachine.Cache hybridCache = new BoundedCachedStateMachine.Cache(2, 1024);
        // Pre-warm caches so first-turn GDL parsing/JIT under parallel tests does not skew Game 1.
        proteusCache.getOrCreate(game.getRules());
        hybridCache.getOrCreate(game.getRules());

        // 4 symmetric games vs SampleSearchLightGamer (2 white, 2 black).
        int proteusVsLight = 0;
        int lightScore = 0;
        for (int i = 0; i < 4; i++) {
            boolean proteusFirst = (i % 2 == 0);
            StateMachineGamer p0 = proteusFirst
                ? new ProteusGamer(500L, proteusCache, new ProteusMatchMemory())
                : new SampleSearchLightGamer();
            StateMachineGamer p1 = proteusFirst
                ? new SampleSearchLightGamer()
                : new ProteusGamer(500L, proteusCache, new ProteusMatchMemory());
            int[] scores = playMatch(game, p0, p1);
            proteusVsLight += proteusFirst ? scores[0] : scores[1];
            lightScore += proteusFirst ? scores[1] : scores[0];
        }
        assertTrue(
            proteusVsLight > lightScore,
            "Expected Proteus (" + proteusVsLight + ") > SampleSearchLight (" + lightScore + ") on Mini-Breakthrough"
        );

        // 4 symmetric games vs AdaptiveHybridGamer (2 white, 2 black).
        int proteusVsHybrid = 0;
        int hybridScore = 0;
        for (int i = 0; i < 4; i++) {
            boolean proteusFirst = (i % 2 == 0);
            StateMachineGamer p0 = proteusFirst
                ? new ProteusGamer(500L, proteusCache, new ProteusMatchMemory())
                : new AdaptiveHybridGamer(500L, hybridCache, new MatchSearchMemory());
            StateMachineGamer p1 = proteusFirst
                ? new AdaptiveHybridGamer(500L, hybridCache, new MatchSearchMemory())
                : new ProteusGamer(500L, proteusCache, new ProteusMatchMemory());
            int[] scores = playMatch(game, p0, p1);
            proteusVsHybrid += proteusFirst ? scores[0] : scores[1];
            hybridScore += proteusFirst ? scores[1] : scores[0];
        }
        assertTrue(
            proteusVsHybrid >= hybridScore,
            "Expected Proteus (" + proteusVsHybrid + ") >= AdaptiveHybrid (" + hybridScore + ") on Mini-Breakthrough"
        );
    }

    private static int[] playMatch(Game game, StateMachineGamer p0, StateMachineGamer p1) throws Exception {
        StateMachine refSm = new ProverStateMachine();
        refSm.initialize(game.getRules());
        List<Role> roles = refSm.getRoles();
        Match m0 = new Match("bt-0", -1, 5, 5, game, null);
        Match m1 = new Match("bt-1", -1, 5, 5, game, null);
        p0.setMatch(m0);
        p0.setRoleName(roles.get(0).getName());
        p1.setMatch(m1);
        p1.setRoleName(roles.get(1).getName());
        long now = System.currentTimeMillis();
        p0.metaGame(now + 5000);
        p1.metaGame(now + 5000);

        MachineState state = refSm.getInitialState();
        int plies = 0;
        while (!refSm.isTerminal(state) && plies < 120) {
            GdlTerm t0 = p0.selectMove(System.currentTimeMillis() + 1500);
            GdlTerm t1 = p1.selectMove(System.currentTimeMillis() + 1500);
            List<GdlTerm> jointTerms = Arrays.asList(t0, t1);
            m0.appendMoves(jointTerms);
            m1.appendMoves(jointTerms);
            state = refSm.getNextState(state, Arrays.asList(refSm.getMoveFromTerm(t0), refSm.getMoveFromTerm(t1)));
            plies++;
        }
        if (!refSm.isTerminal(state)) {
            return new int[] { 50, 50 };
        }
        return new int[] {
            refSm.getGoal(state, roles.get(0)),
            refSm.getGoal(state, roles.get(1))
        };
    }
}
