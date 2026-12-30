package org.ggp.webplayer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.ggp.base.apps.player.detail.DetailPanel;
import org.ggp.base.apps.player.detail.SimpleDetailPanel;
import org.ggp.base.player.gamer.event.GamerSelectedMoveEvent;
import org.ggp.base.player.gamer.exception.GamePreviewException;
import org.ggp.base.player.gamer.statemachine.StateMachineGamer;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.StateMachine;
import org.ggp.base.util.statemachine.exceptions.GoalDefinitionException;
import org.ggp.base.util.statemachine.exceptions.MoveDefinitionException;
import org.ggp.base.util.statemachine.exceptions.TransitionDefinitionException;
import org.ggp.webplayer.MatchSearchMemory.MastStats;
import org.ggp.webplayer.MatchSearchMemory.MctsNode;
import org.ggp.webplayer.MatchSearchMemory.PlannedPath;

/**
 * Phase 1 cost-conscious Adaptive Hybrid Gamer designed for App Engine Standard F1
 * ({@code -Xmx240m}, ~600 MHz CPU):
 * <ul>
 *   <li>Immediate short-circuit on forced single legal moves (e.g., {@code noop} turns).</li>
 *   <li>Single-player games: bounded BFS solver + SP-MCTS with MAST and best-trajectory caching.</li>
 *   <li>2-player alternating games: depth-2 tactical solver + MCTS-Solver/MAST with automatic
 *       fallback to iterative-deepening Alpha-Beta (Goal Proximity + Mobility) on slow provers.</li>
 *   <li>Simultaneous / N-player games: Decoupled UCT (SUCT) + MAST with 1-ply heuristic fallback.</li>
 *   <li>Hard node, depth, and think-time caps to keep CPU and RAM flat on F1.</li>
 * </ul>
 */
public final class AdaptiveHybridGamer extends StateMachineGamer {
    public static final String GAMER_NAME = "AdaptiveHybrid";

    private static final int MAX_MCTS_NODES = 1200;
    private static final int MAX_CHILDREN_PER_NODE = 128;
    private static final int MAX_ROLLOUT_DEPTH = 120;
    private static final int MAX_BFS_STATES = 600;
    private static final int MAX_ALPHA_BETA_TT = 2048;
    private static final double UCB_C = 0.7;
    private static final double SP_VARIANCE_D = 0.05;
    private static final double MAST_EPSILON = 0.25;
    private static final long PROBE_WINDOW_MS = 450L;
    private static final int MIN_ROLLOUTS_FOR_MCTS = 8;

    private final long maxThinkTimeMs;
    private final BoundedCachedStateMachine.Cache stateMachineCache;
    private MatchSearchMemory memory;

    public AdaptiveHybridGamer(
        long maxThinkTimeMs,
        BoundedCachedStateMachine.Cache stateMachineCache,
        MatchSearchMemory memory
    ) {
        this.maxThinkTimeMs = maxThinkTimeMs;
        this.stateMachineCache = stateMachineCache;
        this.memory = memory != null ? memory : new MatchSearchMemory();
    }

    void attachMemory(MatchSearchMemory memory) {
        if (memory != null) {
            this.memory = memory;
        }
    }

    @Override
    public StateMachine getInitialStateMachine() {
        return new BoundedCachedStateMachine.CacheBackedProxy(stateMachineCache);
    }

    @Override
    public void stateMachineMetaGame(long timeout)
        throws TransitionDefinitionException, MoveDefinitionException, GoalDefinitionException {
        // Keep START fast and avoid burning an unclamped startClock on App Engine.
        // StateMachine initialization has already populated the shared BoundedCachedStateMachine.Cache.
    }

    @Override
    public Move stateMachineSelectMove(long timeout)
        throws TransitionDefinitionException, MoveDefinitionException, GoalDefinitionException {
        StateMachine sm = getStateMachine();
        MachineState rootState = getCurrentState();
        Role myRole = getRole();
        long startMs = System.currentTimeMillis();

        List<Move> myMoves = sm.getLegalMoves(rootState, myRole);
        if (myMoves.size() == 1) {
            Move onlyMove = myMoves.get(0);
            notifyObservers(new GamerSelectedMoveEvent(myMoves, onlyMove, System.currentTimeMillis() - startMs));
            return onlyMove;
        }

        long deadlineMs = computeDeadline(startMs, timeout);
        List<Role> roles = sm.getRoles();
        int myRoleIdx = sm.getRoleIndices().get(myRole);

        Move selection;
        if (roles.size() == 1) {
            selection = selectSinglePlayerMove(sm, rootState, myRole, myMoves, deadlineMs);
        } else if (roles.size() == 2 && sm.getLegalMoves(rootState, roles.get(1 - myRoleIdx)).size() == 1) {
            selection = selectTwoPlayerAlternatingMove(sm, rootState, roles, myRoleIdx, myMoves, startMs, deadlineMs);
        } else {
            selection = selectSimultaneousOrMultiPlayerMove(sm, rootState, roles, myRoleIdx, myMoves, startMs, deadlineMs);
        }

        notifyObservers(new GamerSelectedMoveEvent(myMoves, selection, System.currentTimeMillis() - startMs));
        return selection;
    }

    private long computeDeadline(long startMs, long timeoutMs) {
        long remaining = timeoutMs - startMs;
        if (remaining <= 200L) {
            return startMs;
        }
        long safetyMargin = remaining <= 2400L ? Math.max(200L, remaining / 4L) : 1200L;
        long protocolDeadline = timeoutMs - safetyMargin;
        long budgetDeadline = startMs + maxThinkTimeMs;
        return Math.min(protocolDeadline, budgetDeadline);
    }

    // =========================================================================
    // Mode 1: Single-Player Games (Bounded BFS + SP-MCTS with MAST)
    // =========================================================================

    private Move selectSinglePlayerMove(
        StateMachine sm,
        MachineState rootState,
        Role myRole,
        List<Move> myMoves,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        Move fallback = myMoves.get(ThreadLocalRandom.current().nextInt(myMoves.size()));
        int bestGoal = -1;
        List<Move> bestPath = null;

        // 1. Follow a cached winning/best trajectory if it matches the current state.
        PlannedPath cached = memory.getPlannedPath();
        if (cached != null && cached.startState.equals(rootState) && !cached.moves.isEmpty()) {
            Move nextPlanned = cached.moves.get(0);
            if (myMoves.contains(nextPlanned)) {
                if (cached.terminalGoal >= 100) {
                    advancePlannedPath(sm, rootState, cached);
                    return nextPlanned;
                }
                bestGoal = cached.terminalGoal;
                bestPath = cached.moves;
                fallback = nextPlanned;
            }
        }

        // 2. Bounded BFS to solve small/medium puzzles outright and find short wins.
        long now = System.currentTimeMillis();
        long bfsDeadline = Math.min(deadlineMs, now + Math.min(600L, Math.max(150L, (deadlineMs - now) / 3L)));
        BfsResult bfs = runBoundedBfs(sm, rootState, myRole, bfsDeadline);
        if (bfs.bestPath != null && bfs.bestGoal > bestGoal) {
            bestGoal = bfs.bestGoal;
            bestPath = bfs.bestPath;
            fallback = bestPath.get(0);
        }
        if (bestPath != null && (bestGoal >= 100 || bfs.exhausted)) {
            cacheAndAdvancePath(sm, rootState, bestPath, bestGoal);
            return bestPath.get(0);
        }

        // 3. SP-MCTS + MAST with trajectory tracking for remaining time.
        if (System.currentTimeMillis() >= deadlineMs) {
            if (bestPath != null) {
                cacheAndAdvancePath(sm, rootState, bestPath, bestGoal);
                return bestPath.get(0);
            }
            return fallback;
        }

        List<Map<Move, MastStats>> mast = memory.getOrInitDecayedMast(1);
        MctsNode root = promoteOrCreateRoot(sm, rootState, 1);
        int nodeCount = countNodes(root);

        while (System.currentTimeMillis() < deadlineMs) {
            List<MctsNode> nodePath = new ArrayList<>();
            List<Integer> moveIdxPath = new ArrayList<>();
            List<Move> actionSeq = new ArrayList<>();

            MctsNode curr = root;
            nodePath.add(curr);
            MachineState rolloutStart = null;

            while (!curr.terminal) {
                List<Move> moves = curr.roleMoves.get(0);
                int chosenIdx = selectSinglePlayerUcb(curr, moves.size());
                Move chosenMove = moves.get(chosenIdx);
                moveIdxPath.add(chosenIdx);
                actionSeq.add(chosenMove);

                List<Move> joint = Collections.singletonList(chosenMove);
                MctsNode child = curr.children.get(joint);
                if (child == null) {
                    MachineState nextState = sm.getNextState(curr.state, joint);
                    if (nodeCount < MAX_MCTS_NODES && curr.children.size() < MAX_CHILDREN_PER_NODE) {
                        child = createNode(sm, nextState, 1);
                        curr.children.put(joint, child);
                        nodeCount++;
                        nodePath.add(child);
                        curr = child;
                        break;
                    } else {
                        rolloutStart = nextState;
                        break;
                    }
                }
                nodePath.add(child);
                curr = child;
            }

            MachineState simState = rolloutStart != null ? rolloutStart : curr.state;
            MachineState prevState = nodePath.size() >= 2 ? nodePath.get(nodePath.size() - 2).state : null;
            List<Move> rolloutMoves = new ArrayList<>();
            double[] rewards;
            boolean reachedTerminal;
            int terminalGoal = -1;

            if (rolloutStart == null && curr.terminal) {
                rewards = curr.terminalGoals;
                reachedTerminal = true;
                terminalGoal = (int) Math.round(rewards[0] * 100.0);
            } else {
                SinglePlayerRolloutResult rr = runSinglePlayerMastRollout(
                    sm, simState, prevState, myRole, mast.get(0), deadlineMs, rolloutMoves
                );
                rewards = new double[] { rr.normalizedReward };
                reachedTerminal = rr.reachedTerminal;
                terminalGoal = rr.terminalGoal;
            }

            if (reachedTerminal && terminalGoal > bestGoal) {
                List<Move> fullSeq = new ArrayList<>(actionSeq.size() + rolloutMoves.size());
                fullSeq.addAll(actionSeq);
                fullSeq.addAll(rolloutMoves);
                if (!fullSeq.isEmpty()) {
                    bestGoal = terminalGoal;
                    bestPath = fullSeq;
                    if (bestGoal >= 100) {
                        memory.saveRoot(root);
                        cacheAndAdvancePath(sm, rootState, bestPath, bestGoal);
                        return bestPath.get(0);
                    }
                }
            }

            // Backpropagate up tree and MAST
            double r0 = rewards[0];
            for (int i = 0; i < nodePath.size(); i++) {
                MctsNode n = nodePath.get(i);
                n.visits++;
                n.rewardSums[0] += r0;
                if (i < moveIdxPath.size()) {
                    int mIdx = moveIdxPath.get(i);
                    n.moveVisits[0][mIdx] += 1.0;
                    n.moveRewardSums[0][mIdx] += r0;
                    n.moveRewardSqSums[0][mIdx] += r0 * r0;
                }
            }
            updateMast(mast.get(0), actionSeq, r0);
            updateMast(mast.get(0), rolloutMoves, r0);
        }

        memory.saveRoot(root);
        if (bestPath != null && bestGoal > 0) {
            cacheAndAdvancePath(sm, rootState, bestPath, bestGoal);
            return bestPath.get(0);
        }

        // Fall back to highest average reward move at root.
        int bestIdx = pickBestRootMoveIndex(root, 0, null);
        return bestIdx >= 0 ? root.roleMoves.get(0).get(bestIdx) : fallback;
    }

    private static final class BfsResult {
        final List<Move> bestPath;
        final int bestGoal;
        final boolean exhausted;

        BfsResult(List<Move> bestPath, int bestGoal, boolean exhausted) {
            this.bestPath = bestPath;
            this.bestGoal = bestGoal;
            this.exhausted = exhausted;
        }
    }

    private static final class BfsNode {
        final MachineState state;
        final BfsNode parent;
        final Move move;

        BfsNode(MachineState state, BfsNode parent, Move move) {
            this.state = state;
            this.parent = parent;
            this.move = move;
        }

        List<Move> reconstructPath() {
            List<Move> path = new ArrayList<>();
            BfsNode curr = this;
            while (curr.parent != null) {
                path.add(curr.move);
                curr = curr.parent;
            }
            Collections.reverse(path);
            return path;
        }
    }

    private BfsResult runBoundedBfs(StateMachine sm, MachineState rootState, Role myRole, long bfsDeadline)
        throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        Queue<BfsNode> queue = new ArrayDeque<>();
        Set<MachineState> visited = new HashSet<>();
        queue.add(new BfsNode(rootState, null, null));
        visited.add(rootState);

        int bestGoal = -1;
        List<Move> bestPath = null;

        while (!queue.isEmpty() && visited.size() < MAX_BFS_STATES && System.currentTimeMillis() < bfsDeadline) {
            BfsNode curr = queue.poll();
            List<Move> legals = sm.getLegalMoves(curr.state, myRole);
            for (Move move : legals) {
                if (System.currentTimeMillis() >= bfsDeadline) {
                    return new BfsResult(bestPath, bestGoal, false);
                }
                MachineState next = sm.getNextState(curr.state, Collections.singletonList(move));
                if (!visited.add(next)) {
                    continue;
                }
                BfsNode nextNode = new BfsNode(next, curr, move);
                if (sm.isTerminal(next)) {
                    int goal = sm.getGoal(next, myRole);
                    if (goal > bestGoal) {
                        bestGoal = goal;
                        bestPath = nextNode.reconstructPath();
                        if (bestGoal >= 100) {
                            return new BfsResult(bestPath, bestGoal, false);
                        }
                    }
                } else if (visited.size() < MAX_BFS_STATES) {
                    queue.add(nextNode);
                }
            }
        }
        return new BfsResult(bestPath, bestGoal, queue.isEmpty());
    }

    private int selectSinglePlayerUcb(MctsNode node, int numMoves) {
        double logParent = Math.log(Math.max(1, node.visits));
        int bestIdx = 0;
        double bestScore = Double.NEGATIVE_INFINITY;
        int offset = ThreadLocalRandom.current().nextInt(numMoves);
        for (int k = 0; k < numMoves; k++) {
            int i = (k + offset) % numMoves;
            double n = node.moveVisits[0][i];
            if (n == 0.0) {
                return i;
            }
            double mean = node.moveRewardSums[0][i] / n;
            double variance = Math.max(0.0, (node.moveRewardSqSums[0][i] - n * mean * mean) / n);
            double score = mean + UCB_C * Math.sqrt(logParent / n) + Math.sqrt((variance + SP_VARIANCE_D) / n);
            if (score > bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private static final class SinglePlayerRolloutResult {
        final double normalizedReward;
        final boolean reachedTerminal;
        final int terminalGoal;

        SinglePlayerRolloutResult(double normalizedReward, boolean reachedTerminal, int terminalGoal) {
            this.normalizedReward = normalizedReward;
            this.reachedTerminal = reachedTerminal;
            this.terminalGoal = terminalGoal;
        }
    }

    private SinglePlayerRolloutResult runSinglePlayerMastRollout(
        StateMachine sm,
        MachineState state,
        MachineState prevState,
        Role myRole,
        Map<Move, MastStats> mast,
        long deadlineMs,
        List<Move> playedMoves
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        MachineState curr = state;
        MachineState prev = prevState;
        int depth = 0;
        while (!sm.isTerminal(curr) && depth < MAX_ROLLOUT_DEPTH) {
            if (System.currentTimeMillis() >= deadlineMs) {
                break;
            }
            List<Move> legals = sm.getLegalMoves(curr, myRole);
            Move chosen = pickMastMove(legals, mast);
            MachineState next = sm.getNextState(curr, Collections.singletonList(chosen));
            // Simple 1-step cycle avoidance if another legal move exists.
            if (prev != null && next.equals(prev) && legals.size() > 1) {
                Move alt = legals.get(ThreadLocalRandom.current().nextInt(legals.size()));
                if (!alt.equals(chosen)) {
                    chosen = alt;
                    next = sm.getNextState(curr, Collections.singletonList(chosen));
                }
            }
            playedMoves.add(chosen);
            prev = curr;
            curr = next;
            depth++;
        }
        if (sm.isTerminal(curr)) {
            int g = sm.getGoal(curr, myRole);
            return new SinglePlayerRolloutResult(g / 100.0, true, g);
        }
        double heuristic = evaluateNonTerminalSinglePlayer(sm, curr, myRole);
        return new SinglePlayerRolloutResult(heuristic / 100.0, false, -1);
    }

    private void cacheAndAdvancePath(StateMachine sm, MachineState rootState, List<Move> path, int goal) {
        if (path == null || path.size() <= 1) {
            memory.setPlannedPath(null);
            return;
        }
        try {
            MachineState nextState = sm.getNextState(rootState, Collections.singletonList(path.get(0)));
            memory.setPlannedPath(new PlannedPath(nextState, path.subList(1, path.size()), goal));
        } catch (TransitionDefinitionException e) {
            memory.setPlannedPath(null);
        }
    }

    private void advancePlannedPath(StateMachine sm, MachineState rootState, PlannedPath cached) {
        cacheAndAdvancePath(sm, rootState, cached.moves, cached.terminalGoal);
    }

    // =========================================================================
    // Mode 2: Two-Player Alternating Games
    // (Depth-2 Tactical Solver + MCTS-Solver/MAST + Iterative-Deepening Alpha-Beta Fallback)
    // =========================================================================

    private Move selectTwoPlayerAlternatingMove(
        StateMachine sm,
        MachineState rootState,
        List<Role> roles,
        int myRoleIdx,
        List<Move> myMoves,
        long startMs,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        int oppRoleIdx = 1 - myRoleIdx;
        Role myRole = roles.get(myRoleIdx);
        Role oppRole = roles.get(oppRoleIdx);
        Move oppNoop = sm.getLegalMoves(rootState, oppRole).get(0);

        List<Move> shuffled = new ArrayList<>(myMoves);
        Collections.shuffle(shuffled);

        // Step 1: Fast Depth-2 Tactical Analysis (1-ply wins, 2-ply forced wins, 2-ply forced loss avoidance).
        List<Move> safeMoves = new ArrayList<>();
        Map<Move, Integer> exactTerminalScores = new HashMap<>();
        Move bestLosingMove = shuffled.get(0);
        int bestLosingScore = -1;
        Move bestTerminalMove = null;
        int bestTerminalScore = -1;

        for (Move myMove : shuffled) {
            if (System.currentTimeMillis() >= deadlineMs) {
                break;
            }
            List<Move> joint = makeTwoPlayerJoint(myRoleIdx, myMove, oppNoop);
            MachineState s1 = sm.getNextState(rootState, joint);

            if (sm.isTerminal(s1)) {
                int myGoal = sm.getGoal(s1, myRole);
                if (myGoal >= 100) {
                    return myMove;
                }
                exactTerminalScores.put(myMove, myGoal);
                if (myGoal > bestTerminalScore) {
                    bestTerminalScore = myGoal;
                    bestTerminalMove = myMove;
                }
                if (myGoal > bestLosingScore) {
                    bestLosingScore = myGoal;
                    bestLosingMove = myMove;
                }
                if (myGoal > 0) {
                    safeMoves.add(myMove);
                }
                continue;
            }

            List<Move> myReplies = sm.getLegalMoves(s1, myRole);
            List<Move> oppReplies = sm.getLegalMoves(s1, oppRole);
            if (myReplies.size() != 1) {
                // Next state is simultaneous or our consecutive turn; keep as candidate for search.
                safeMoves.add(myMove);
                continue;
            }

            Move myReplyNoop = myReplies.get(0);
            boolean allTerminal = true;
            int minMyGoal = 100;
            boolean oppCanForceLoss = false;
            int worstForcedGoal = 100;

            for (Move oppReply : oppReplies) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    allTerminal = false;
                    break;
                }
                List<Move> joint2 = makeTwoPlayerJoint(myRoleIdx, myReplyNoop, oppReply);
                MachineState s2 = sm.getNextState(s1, joint2);
                if (sm.isTerminal(s2)) {
                    int gMy = sm.getGoal(s2, myRole);
                    int gOpp = sm.getGoal(s2, oppRole);
                    minMyGoal = Math.min(minMyGoal, gMy);
                    if (gMy == 0 || (gOpp > gMy && gMy < 50)) {
                        oppCanForceLoss = true;
                        worstForcedGoal = Math.min(worstForcedGoal, gMy);
                        // Opponent has a clear winning refutation; stop checking other replies for this move.
                        allTerminal = false;
                        break;
                    }
                    if (gOpp >= gMy) {
                        worstForcedGoal = Math.min(worstForcedGoal, gMy);
                    }
                } else {
                    allTerminal = false;
                }
            }

            if (allTerminal && minMyGoal >= 100) {
                // Forced 2-ply win regardless of opponent's reply.
                return myMove;
            }

            if (oppCanForceLoss) {
                if (worstForcedGoal > bestLosingScore) {
                    bestLosingScore = worstForcedGoal;
                    bestLosingMove = myMove;
                }
            } else {
                safeMoves.add(myMove);
            }
        }

        if (safeMoves.isEmpty()) {
            // Every move leads to a 1- or 2-ply forced loss; maximize guaranteed goal (e.g., draw > loss).
            return bestTerminalMove != null && bestTerminalScore >= bestLosingScore ? bestTerminalMove : bestLosingMove;
        }
        if (safeMoves.size() == 1) {
            // Only one non-losing move (e.g., forced block) — return immediately to save CPU!
            return safeMoves.get(0);
        }
        if (System.currentTimeMillis() >= deadlineMs) {
            return bestTerminalMove != null ? bestTerminalMove : safeMoves.get(0);
        }

        // Step 2: MCTS-Solver + MAST over safeMoves, with automatic fallback to Alpha-Beta if rollouts are too slow.
        Set<Move> allowedSet = new HashSet<>(safeMoves);
        List<Map<Move, MastStats>> mast = memory.getOrInitDecayedMast(2);
        MctsNode root = promoteOrCreateRoot(sm, rootState, 2);
        boolean[] allowedRootMask = buildAllowedMask(root.roleMoves.get(myRoleIdx), allowedSet);
        int nodeCount = countNodes(root);

        long mctsStartMs = System.currentTimeMillis();
        long probeDeadline = Math.min(deadlineMs, mctsStartMs + PROBE_WINDOW_MS);
        int rolloutsCompleted = 0;
        boolean switchedToAlphaBeta = false;

        while (System.currentTimeMillis() < deadlineMs) {
            if (!switchedToAlphaBeta && rolloutsCompleted < MIN_ROLLOUTS_FOR_MCTS
                && System.currentTimeMillis() >= probeDeadline) {
                switchedToAlphaBeta = true;
                break;
            }

            List<MctsNode> nodePath = new ArrayList<>();
            List<int[]> moveIdxPath = new ArrayList<>();
            List<List<Move>> actionPath = new ArrayList<>();

            MctsNode curr = root;
            nodePath.add(curr);
            MachineState rolloutStart = null;
            boolean isRoot = true;

            while (!curr.terminal && !curr.solved) {
                int[] chosenIndices = selectJointMoveIndices(curr, myRoleIdx, isRoot ? allowedRootMask : null);
                isRoot = false;
                List<Move> joint = buildJointMove(curr.roleMoves, chosenIndices);
                moveIdxPath.add(chosenIndices);
                actionPath.add(joint);

                MctsNode child = curr.children.get(joint);
                if (child == null) {
                    MachineState nextState = sm.getNextState(curr.state, joint);
                    if (nodeCount < MAX_MCTS_NODES && curr.children.size() < MAX_CHILDREN_PER_NODE) {
                        child = createNode(sm, nextState, 2);
                        curr.children.put(joint, child);
                        nodeCount++;
                        nodePath.add(child);
                        curr = child;
                        break;
                    } else {
                        rolloutStart = nextState;
                        break;
                    }
                }
                nodePath.add(child);
                curr = child;
            }

            double[] rewards;
            List<List<Move>> rolloutActions = new ArrayList<>();
            if (rolloutStart == null && curr.solved && curr.solvedValues != null) {
                rewards = curr.solvedValues;
            } else {
                MachineState simStart = rolloutStart != null ? rolloutStart : curr.state;
                rewards = runMultiPlayerMastRollout(sm, simStart, roles, mast, deadlineMs, rolloutActions);
            }
            rolloutsCompleted++;

            backpropagateAndSolve(nodePath, moveIdxPath, rewards, 2);
            updateMultiRoleMast(mast, actionPath, rewards);
            updateMultiRoleMast(mast, rolloutActions, rewards);

            // Early exit if root found a proven winning move among allowed moves!
            Move provenWin = findProvenRootWin(root, myRoleIdx, allowedRootMask);
            if (provenWin != null) {
                memory.saveRoot(root);
                return provenWin;
            }
            if (root.solved) {
                break;
            }
        }

        memory.saveRoot(root);

        if (switchedToAlphaBeta && System.currentTimeMillis() < deadlineMs) {
            Move abMove = runIterativeDeepeningAlphaBeta(
                sm, rootState, roles, myRoleIdx, safeMoves, deadlineMs
            );
            if (abMove != null) {
                return abMove;
            }
        }

        int bestIdx = pickBestRootMoveIndex(root, myRoleIdx, allowedRootMask);
        Move mctsChoice = bestIdx >= 0 ? root.roleMoves.get(myRoleIdx).get(bestIdx) : safeMoves.get(0);

        // If a known 1-ply terminal move beats the estimated value of our MCTS choice, take the sure score.
        if (bestTerminalMove != null && bestIdx >= 0 && root.moveVisits[myRoleIdx][bestIdx] > 0) {
            double estScore = (root.moveRewardSums[myRoleIdx][bestIdx] / root.moveVisits[myRoleIdx][bestIdx]) * 100.0;
            if (bestTerminalScore > estScore + 2.0 && !exactTerminalScores.containsKey(mctsChoice)) {
                return bestTerminalMove;
            }
        }
        return mctsChoice;
    }

    // =========================================================================
    // Mode 3: Simultaneous-Move & Multi-Player (N >= 2) Games (Decoupled UCT + MAST)
    // =========================================================================

    private Move selectSimultaneousOrMultiPlayerMove(
        StateMachine sm,
        MachineState rootState,
        List<Role> roles,
        int myRoleIdx,
        List<Move> myMoves,
        long startMs,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        int numRoles = roles.size();
        Role myRole = roles.get(myRoleIdx);

        // Quick 1-ply dominance check when joint branching is small.
        long totalJoint = 1;
        for (Role r : roles) {
            totalJoint *= sm.getLegalMoves(rootState, r).size();
            if (totalJoint > 64) {
                break;
            }
        }
        if (totalJoint <= 64 && System.currentTimeMillis() < deadlineMs) {
            for (Move m : myMoves) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    break;
                }
                List<List<Move>> joints = sm.getLegalJointMoves(rootState, myRole, m);
                boolean allWin = !joints.isEmpty();
                for (List<Move> j : joints) {
                    MachineState next = sm.getNextState(rootState, j);
                    if (!sm.isTerminal(next) || sm.getGoal(next, myRole) < 100) {
                        allWin = false;
                        break;
                    }
                }
                if (allWin) {
                    return m;
                }
            }
        }

        List<Map<Move, MastStats>> mast = memory.getOrInitDecayedMast(numRoles);
        MctsNode root = promoteOrCreateRoot(sm, rootState, numRoles);
        int nodeCount = countNodes(root);

        long mctsStartMs = System.currentTimeMillis();
        long probeDeadline = Math.min(deadlineMs, mctsStartMs + PROBE_WINDOW_MS);
        int rolloutsCompleted = 0;
        boolean slowProver = false;

        while (System.currentTimeMillis() < deadlineMs) {
            if (!slowProver && rolloutsCompleted < MIN_ROLLOUTS_FOR_MCTS
                && System.currentTimeMillis() >= probeDeadline) {
                slowProver = true;
                break;
            }

            List<MctsNode> nodePath = new ArrayList<>();
            List<int[]> moveIdxPath = new ArrayList<>();
            List<List<Move>> actionPath = new ArrayList<>();

            MctsNode curr = root;
            nodePath.add(curr);
            MachineState rolloutStart = null;

            while (!curr.terminal) {
                int[] chosenIndices = selectJointMoveIndices(curr, myRoleIdx, null);
                List<Move> joint = buildJointMove(curr.roleMoves, chosenIndices);
                moveIdxPath.add(chosenIndices);
                actionPath.add(joint);

                MctsNode child = curr.children.get(joint);
                if (child == null) {
                    MachineState nextState = sm.getNextState(curr.state, joint);
                    if (nodeCount < MAX_MCTS_NODES && curr.children.size() < MAX_CHILDREN_PER_NODE) {
                        child = createNode(sm, nextState, numRoles);
                        curr.children.put(joint, child);
                        nodeCount++;
                        nodePath.add(child);
                        curr = child;
                        break;
                    } else {
                        rolloutStart = nextState;
                        break;
                    }
                }
                nodePath.add(child);
                curr = child;
            }

            double[] rewards;
            List<List<Move>> rolloutActions = new ArrayList<>();
            if (rolloutStart == null && curr.terminal) {
                rewards = curr.terminalGoals;
            } else {
                MachineState simStart = rolloutStart != null ? rolloutStart : curr.state;
                rewards = runMultiPlayerMastRollout(sm, simStart, roles, mast, deadlineMs, rolloutActions);
            }
            rolloutsCompleted++;

            backpropagateAndSolve(nodePath, moveIdxPath, rewards, numRoles);
            updateMultiRoleMast(mast, actionPath, rewards);
            updateMultiRoleMast(mast, rolloutActions, rewards);
        }

        memory.saveRoot(root);

        if (slowProver && System.currentTimeMillis() < deadlineMs) {
            Move sampled = runOnePlyHeuristicFallback(sm, rootState, roles, myRoleIdx, myMoves, deadlineMs);
            if (sampled != null) {
                return sampled;
            }
        }

        int bestIdx = pickBestRootMoveIndex(root, myRoleIdx, null);
        return bestIdx >= 0
            ? root.roleMoves.get(myRoleIdx).get(bestIdx)
            : myMoves.get(ThreadLocalRandom.current().nextInt(myMoves.size()));
    }

    // =========================================================================
    // Iterative-Deepening Alpha-Beta Fallback (Slow Prover / Deep Games)
    // =========================================================================

    private static final class TranspositionEntry {
        final int depth;
        final double value;
        final int flag; // 0 = EXACT, -1 = UPPER, +1 = LOWER
        final Move bestMove;

        TranspositionEntry(int depth, double value, int flag, Move bestMove) {
            this.depth = depth;
            this.value = value;
            this.flag = flag;
            this.bestMove = bestMove;
        }
    }

    private Move runIterativeDeepeningAlphaBeta(
        StateMachine sm,
        MachineState rootState,
        List<Role> roles,
        int myRoleIdx,
        List<Move> candidateMoves,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        Map<MachineState, TranspositionEntry> tt = new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<MachineState, TranspositionEntry> eldest) {
                return size() > MAX_ALPHA_BETA_TT;
            }
        };

        List<Move> orderedMoves = new ArrayList<>(candidateMoves);
        Move bestMove = orderedMoves.get(0);
        int oppRoleIdx = 1 - myRoleIdx;
        Move oppNoop = sm.getLegalMoves(rootState, roles.get(oppRoleIdx)).get(0);

        for (int maxDepth = 3; maxDepth <= 10 && System.currentTimeMillis() < deadlineMs; maxDepth++) {
            Move iterBestMove = null;
            double iterBestVal = Double.NEGATIVE_INFINITY;
            double alpha = -1000.0;
            double beta = 1000.0;
            boolean completed = true;

            for (Move move : orderedMoves) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    completed = false;
                    break;
                }
                MachineState next = sm.getNextState(rootState, makeTwoPlayerJoint(myRoleIdx, move, oppNoop));
                double val = alphaBeta(sm, next, roles, myRoleIdx, maxDepth - 1, alpha, beta, tt, deadlineMs);
                if (Double.isNaN(val)) {
                    completed = false;
                    break;
                }
                if (val > iterBestVal) {
                    iterBestVal = val;
                    iterBestMove = move;
                }
                alpha = Math.max(alpha, val);
                if (iterBestVal >= 100.0) {
                    // Proven winning line.
                    return iterBestMove;
                }
            }

            if (completed && iterBestMove != null) {
                bestMove = iterBestMove;
                // Put PV move first for next deeper iteration.
                orderedMoves.remove(bestMove);
                orderedMoves.add(0, bestMove);
            } else {
                break;
            }
        }
        return bestMove;
    }

    private double alphaBeta(
        StateMachine sm,
        MachineState state,
        List<Role> roles,
        int myRoleIdx,
        int depth,
        double alpha,
        double beta,
        Map<MachineState, TranspositionEntry> tt,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        if (System.currentTimeMillis() >= deadlineMs) {
            return Double.NaN;
        }
        Role myRole = roles.get(myRoleIdx);
        Role oppRole = roles.get(1 - myRoleIdx);

        if (sm.isTerminal(state)) {
            return sm.getGoal(state, myRole);
        }
        if (depth <= 0) {
            return evaluateNonTerminalTwoPlayer(sm, state, myRole, oppRole);
        }

        double origAlpha = alpha;
        TranspositionEntry cached = tt.get(state);
        if (cached != null && cached.depth >= depth) {
            if (cached.flag == 0) {
                return cached.value;
            } else if (cached.flag > 0) {
                alpha = Math.max(alpha, cached.value);
            } else {
                beta = Math.min(beta, cached.value);
            }
            if (alpha >= beta) {
                return cached.value;
            }
        }

        List<Move> myMoves = sm.getLegalMoves(state, myRole);
        List<Move> oppMoves = sm.getLegalMoves(state, oppRole);

        // If simultaneous at this node, evaluate conservatively with heuristic.
        if (myMoves.size() > 1 && oppMoves.size() > 1) {
            return evaluateNonTerminalTwoPlayer(sm, state, myRole, oppRole);
        }

        boolean maximizing = oppMoves.size() == 1;
        List<Move> activeMoves = maximizing ? new ArrayList<>(myMoves) : new ArrayList<>(oppMoves);
        Move passiveMove = maximizing ? oppMoves.get(0) : myMoves.get(0);

        if (cached != null && cached.bestMove != null && activeMoves.remove(cached.bestMove)) {
            activeMoves.add(0, cached.bestMove);
        }

        double bestVal = maximizing ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        Move bestMove = activeMoves.get(0);

        for (Move m : activeMoves) {
            if (System.currentTimeMillis() >= deadlineMs) {
                return Double.NaN;
            }
            List<Move> joint = maximizing
                ? makeTwoPlayerJoint(myRoleIdx, m, passiveMove)
                : makeTwoPlayerJoint(myRoleIdx, passiveMove, m);
            MachineState next = sm.getNextState(state, joint);
            double childVal = alphaBeta(sm, next, roles, myRoleIdx, depth - 1, alpha, beta, tt, deadlineMs);
            if (Double.isNaN(childVal)) {
                return Double.NaN;
            }
            if (maximizing) {
                if (childVal > bestVal) {
                    bestVal = childVal;
                    bestMove = m;
                }
                alpha = Math.max(alpha, bestVal);
            } else {
                if (childVal < bestVal) {
                    bestVal = childVal;
                    bestMove = m;
                }
                beta = Math.min(beta, bestVal);
            }
            if (alpha >= beta) {
                break;
            }
        }

        int flag = 0;
        if (bestVal <= origAlpha) {
            flag = -1;
        } else if (bestVal >= beta) {
            flag = 1;
        }
        tt.put(state, new TranspositionEntry(depth, bestVal, flag, bestMove));
        return bestVal;
    }

    private Move runOnePlyHeuristicFallback(
        StateMachine sm,
        MachineState rootState,
        List<Role> roles,
        int myRoleIdx,
        List<Move> myMoves,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        Role myRole = roles.get(myRoleIdx);
        double[] sums = new double[myMoves.size()];
        int[] counts = new int[myMoves.size()];
        int idx = 0;

        while (System.currentTimeMillis() < deadlineMs) {
            Move m = myMoves.get(idx);
            MachineState next = sm.getNextState(rootState, sm.getRandomJointMove(rootState, myRole, m));
            double score;
            if (sm.isTerminal(next)) {
                score = sm.getGoal(next, myRole);
            } else {
                score = evaluateNonTerminalSinglePlayer(sm, next, myRole);
            }
            sums[idx] += score;
            counts[idx]++;
            idx = (idx + 1) % myMoves.size();
        }

        Move best = myMoves.get(0);
        double bestAvg = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < myMoves.size(); i++) {
            if (counts[i] > 0) {
                double avg = sums[i] / counts[i];
                if (avg > bestAvg) {
                    bestAvg = avg;
                    best = myMoves.get(i);
                }
            }
        }
        return best;
    }

    // =========================================================================
    // Shared MCTS / Solver / MAST / Heuristic Helpers
    // =========================================================================

    private MctsNode promoteOrCreateRoot(StateMachine sm, MachineState rootState, int numRoles)
        throws MoveDefinitionException, GoalDefinitionException {
        MctsNode promoted = memory.promoteOrResetRoot(rootState);
        if (promoted != null && !promoted.terminal) {
            return promoted;
        }
        return createNode(sm, rootState, numRoles);
    }

    private MctsNode createNode(StateMachine sm, MachineState state, int numRoles)
        throws MoveDefinitionException, GoalDefinitionException {
        List<Role> roles = sm.getRoles();
        if (sm.isTerminal(state)) {
            double[] goals = new double[numRoles];
            for (int r = 0; r < numRoles; r++) {
                goals[r] = sm.getGoal(state, roles.get(r)) / 100.0;
            }
            return new MctsNode(state, true, goals, null, numRoles);
        }
        List<List<Move>> roleMoves = new ArrayList<>(numRoles);
        for (int r = 0; r < numRoles; r++) {
            roleMoves.add(sm.getLegalMoves(state, roles.get(r)));
        }
        return new MctsNode(state, false, null, roleMoves, numRoles);
    }

    private int[] selectJointMoveIndices(MctsNode node, int myRoleIdx, boolean[] myRoleMask) {
        int numRoles = node.roleMoves.size();
        int[] chosen = new int[numRoles];
        double logParent = Math.log(Math.max(1, node.visits));

        // Identify if this is a strictly alternating node (exactly 1 role has >1 move) for Solver pruning.
        int soleActiveRole = -1;
        for (int r = 0; r < numRoles; r++) {
            if (node.roleMoves.get(r).size() > 1) {
                if (soleActiveRole == -1) {
                    soleActiveRole = r;
                } else {
                    soleActiveRole = -2; // simultaneous
                }
            }
        }

        for (int r = 0; r < numRoles; r++) {
            List<Move> moves = node.roleMoves.get(r);
            int m = moves.size();
            if (m == 1) {
                chosen[r] = 0;
                continue;
            }
            boolean[] mask = (r == myRoleIdx) ? myRoleMask : null;
            int offset = ThreadLocalRandom.current().nextInt(m);
            int bestIdx = -1;
            double bestScore = Double.NEGATIVE_INFINITY;
            int fallbackIdx = -1;

            for (int k = 0; k < m; k++) {
                int i = (k + offset) % m;
                if (mask != null && !mask[i]) {
                    continue;
                }
                if (fallbackIdx == -1) {
                    fallbackIdx = i;
                }

                // In strictly alternating nodes, skip proven-loss children if non-loss moves exist.
                if (soleActiveRole == r && numRoles == 2) {
                    List<Move> probeJoint = buildAlternatingJoint(node.roleMoves, r, i);
                    MctsNode child = node.children.get(probeJoint);
                    if (child != null && child.solved && child.solvedValues != null && child.solvedValues[r] <= 0.0) {
                        continue;
                    }
                }

                double n = node.moveVisits[r][i];
                if (n == 0.0) {
                    bestIdx = i;
                    break;
                }
                double mean = node.moveRewardSums[r][i] / n;
                double score = mean + UCB_C * Math.sqrt(logParent / n);
                if (score > bestScore) {
                    bestScore = score;
                    bestIdx = i;
                }
            }
            chosen[r] = bestIdx >= 0 ? bestIdx : (fallbackIdx >= 0 ? fallbackIdx : 0);
        }
        return chosen;
    }

    private void backpropagateAndSolve(
        List<MctsNode> nodePath,
        List<int[]> moveIdxPath,
        double[] rewards,
        int numRoles
    ) {
        for (int i = nodePath.size() - 1; i >= 0; i--) {
            MctsNode n = nodePath.get(i);
            n.visits++;
            for (int r = 0; r < numRoles; r++) {
                n.rewardSums[r] += rewards[r];
            }
            if (i < moveIdxPath.size()) {
                int[] chosen = moveIdxPath.get(i);
                for (int r = 0; r < numRoles; r++) {
                    int mIdx = chosen[r];
                    n.moveVisits[r][mIdx] += 1.0;
                    n.moveRewardSums[r][mIdx] += rewards[r];
                }
            }

            // MCTS-Solver propagation for strictly alternating 2-player nodes.
            if (numRoles == 2 && !n.terminal && !n.solved && n.children != null) {
                int activeRole = soleActiveRole(n);
                if (activeRole >= 0) {
                    int totalMoves = n.roleMoves.get(activeRole).size();
                    boolean allSolved = (n.children.size() == totalMoves);
                    double bestSolvedVal = -1.0;
                    double[] bestSolvedVec = null;
                    for (MctsNode child : n.children.values()) {
                        if (!child.solved || child.solvedValues == null) {
                            allSolved = false;
                            continue;
                        }
                        double v = child.solvedValues[activeRole];
                        if (v >= 1.0) {
                            n.solved = true;
                            n.solvedValues = child.solvedValues;
                            break;
                        }
                        if (v > bestSolvedVal) {
                            bestSolvedVal = v;
                            bestSolvedVec = child.solvedValues;
                        }
                    }
                    if (!n.solved && allSolved && bestSolvedVec != null) {
                        n.solved = true;
                        n.solvedValues = bestSolvedVec;
                    }
                }
            }
        }
    }

    private Move findProvenRootWin(MctsNode root, int myRoleIdx, boolean[] allowedMask) {
        if (root.roleMoves == null || root.roleMoves.size() != 2 || soleActiveRole(root) != myRoleIdx) {
            return null;
        }
        List<Move> moves = root.roleMoves.get(myRoleIdx);
        for (int i = 0; i < moves.size(); i++) {
            if (allowedMask != null && !allowedMask[i]) {
                continue;
            }
            List<Move> joint = buildAlternatingJoint(root.roleMoves, myRoleIdx, i);
            MctsNode child = root.children.get(joint);
            if (child != null && child.solved && child.solvedValues != null && child.solvedValues[myRoleIdx] >= 1.0) {
                return moves.get(i);
            }
        }
        return null;
    }

    private int pickBestRootMoveIndex(MctsNode root, int myRoleIdx, boolean[] allowedMask) {
        if (root.roleMoves == null) {
            return -1;
        }
        List<Move> moves = root.roleMoves.get(myRoleIdx);
        int numRoles = root.roleMoves.size();
        boolean alt2p = numRoles == 2 && soleActiveRole(root) == myRoleIdx;

        int bestIdx = -1;
        double bestValue = Double.NEGATIVE_INFINITY;
        double bestVisits = -1.0;

        for (int i = 0; i < moves.size(); i++) {
            if (allowedMask != null && !allowedMask[i]) {
                continue;
            }
            double v;
            double visits = root.moveVisits[myRoleIdx][i];
            if (alt2p) {
                MctsNode child = root.children.get(buildAlternatingJoint(root.roleMoves, myRoleIdx, i));
                if (child != null && child.solved && child.solvedValues != null) {
                    v = child.solvedValues[myRoleIdx];
                    // Slight preference for proven non-losses over uncertain moves with identical score.
                    if (v >= 1.0) {
                        return i;
                    }
                    if (v > bestValue || (Math.abs(v - bestValue) < 1e-6 && visits > bestVisits)) {
                        bestValue = v;
                        bestVisits = visits;
                        bestIdx = i;
                    }
                    continue;
                }
            }
            if (visits <= 0.0) {
                continue;
            }
            v = root.moveRewardSums[myRoleIdx][i] / visits;
            if (v > bestValue || (Math.abs(v - bestValue) < 1e-6 && visits > bestVisits)) {
                bestValue = v;
                bestVisits = visits;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private double[] runMultiPlayerMastRollout(
        StateMachine sm,
        MachineState state,
        List<Role> roles,
        List<Map<Move, MastStats>> mast,
        long deadlineMs,
        List<List<Move>> playedJointMoves
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        int numRoles = roles.size();
        MachineState curr = state;
        int depth = 0;

        while (!sm.isTerminal(curr) && depth < MAX_ROLLOUT_DEPTH) {
            if (System.currentTimeMillis() >= deadlineMs) {
                break;
            }
            List<Move> joint = new ArrayList<>(numRoles);
            for (int r = 0; r < numRoles; r++) {
                List<Move> legals = sm.getLegalMoves(curr, roles.get(r));
                Move chosen = legals.size() == 1 ? legals.get(0) : pickMastMove(legals, mast.get(r));
                joint.add(chosen);
            }
            playedJointMoves.add(joint);
            curr = sm.getNextState(curr, joint);
            depth++;
        }

        double[] rewards = new double[numRoles];
        if (sm.isTerminal(curr)) {
            for (int r = 0; r < numRoles; r++) {
                rewards[r] = sm.getGoal(curr, roles.get(r)) / 100.0;
            }
        } else {
            for (int r = 0; r < numRoles; r++) {
                rewards[r] = evaluateNonTerminalSinglePlayer(sm, curr, roles.get(r)) / 100.0;
            }
        }
        return rewards;
    }

    private Move pickMastMove(List<Move> legals, Map<Move, MastStats> mast) {
        if (legals.size() == 1) {
            return legals.get(0);
        }
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        if (mast.isEmpty() || rng.nextDouble() < MAST_EPSILON) {
            return legals.get(rng.nextInt(legals.size()));
        }
        int offset = rng.nextInt(legals.size());
        Move best = legals.get(offset);
        double bestMean = Double.NEGATIVE_INFINITY;
        for (int k = 0; k < legals.size(); k++) {
            Move m = legals.get((k + offset) % legals.size());
            MastStats s = mast.get(m);
            double mean = s != null ? s.mean() : 0.5;
            if (mean > bestMean) {
                bestMean = mean;
                best = m;
            }
        }
        return best;
    }

    private static void updateMast(Map<Move, MastStats> mast, List<Move> moves, double reward) {
        for (Move m : moves) {
            MastStats stats = mast.get(m);
            if (stats == null) {
                if (mast.size() >= MatchSearchMemory.MAX_MAST_ENTRIES_PER_ROLE) {
                    continue;
                }
                stats = new MastStats();
                mast.put(m, stats);
            }
            stats.visits += 1.0;
            stats.totalReward += reward;
        }
    }

    private static void updateMultiRoleMast(
        List<Map<Move, MastStats>> mastByRole,
        List<List<Move>> jointMoves,
        double[] rewards
    ) {
        int numRoles = mastByRole.size();
        for (List<Move> joint : jointMoves) {
            for (int r = 0; r < numRoles; r++) {
                Map<Move, MastStats> table = mastByRole.get(r);
                Move m = joint.get(r);
                MastStats stats = table.get(m);
                if (stats == null) {
                    if (table.size() >= MatchSearchMemory.MAX_MAST_ENTRIES_PER_ROLE) {
                        continue;
                    }
                    stats = new MastStats();
                    table.put(m, stats);
                }
                stats.visits += 1.0;
                stats.totalReward += rewards[r];
            }
        }
    }

    private double evaluateNonTerminalSinglePlayer(StateMachine sm, MachineState state, Role role) {
        double goalScore = tryIntermediateGoal(sm, state, role);
        double mobilityScore = 50.0;
        try {
            int mob = sm.getLegalMoves(state, role).size();
            mobilityScore = Math.min(95.0, 20.0 + 75.0 * (mob / (mob + 5.0)));
        } catch (MoveDefinitionException ignored) {
            // Keep neutral fallback.
        }
        if (goalScore >= 0.0) {
            return 0.7 * goalScore + 0.3 * mobilityScore;
        }
        return mobilityScore;
    }

    private double evaluateNonTerminalTwoPlayer(StateMachine sm, MachineState state, Role myRole, Role oppRole) {
        double myGoal = tryIntermediateGoal(sm, state, myRole);
        double mobScore = 50.0;
        try {
            int myMob = sm.getLegalMoves(state, myRole).size();
            int oppMob = sm.getLegalMoves(state, oppRole).size();
            if (myMob + oppMob > 0) {
                mobScore = 100.0 * myMob / (myMob + oppMob);
            }
        } catch (MoveDefinitionException ignored) {
            // Keep neutral fallback.
        }
        if (myGoal >= 0.0) {
            return 0.65 * myGoal + 0.35 * mobScore;
        }
        return mobScore;
    }

    private double tryIntermediateGoal(StateMachine sm, MachineState state, Role role) {
        if (!memory.isIntermediateGoalsSupported()) {
            return -1.0;
        }
        try {
            int g = sm.getGoal(state, role);
            memory.recordIntermediateGoalSupport(true);
            return g;
        } catch (GoalDefinitionException e) {
            memory.recordIntermediateGoalSupport(false);
            return -1.0;
        }
    }

    private static int soleActiveRole(MctsNode node) {
        if (node.roleMoves == null) {
            return -1;
        }
        int active = -1;
        for (int r = 0; r < node.roleMoves.size(); r++) {
            if (node.roleMoves.get(r).size() > 1) {
                if (active == -1) {
                    active = r;
                } else {
                    return -1;
                }
            }
        }
        return active;
    }

    private static List<Move> buildJointMove(List<List<Move>> roleMoves, int[] chosenIndices) {
        List<Move> joint = new ArrayList<>(roleMoves.size());
        for (int r = 0; r < roleMoves.size(); r++) {
            joint.add(roleMoves.get(r).get(chosenIndices[r]));
        }
        return joint;
    }

    private static List<Move> buildAlternatingJoint(List<List<Move>> roleMoves, int activeRole, int moveIdx) {
        List<Move> joint = new ArrayList<>(roleMoves.size());
        for (int r = 0; r < roleMoves.size(); r++) {
            joint.add(r == activeRole ? roleMoves.get(r).get(moveIdx) : roleMoves.get(r).get(0));
        }
        return joint;
    }

    private static List<Move> makeTwoPlayerJoint(int myRoleIdx, Move myMove, Move oppMove) {
        return myRoleIdx == 0 ? Arrays.asList(myMove, oppMove) : Arrays.asList(oppMove, myMove);
    }

    private static boolean[] buildAllowedMask(List<Move> moves, Set<Move> allowedSet) {
        boolean[] mask = new boolean[moves.size()];
        for (int i = 0; i < moves.size(); i++) {
            mask[i] = allowedSet.contains(moves.get(i));
        }
        return mask;
    }

    private static int countNodes(MctsNode root) {
        if (root == null) {
            return 0;
        }
        int count = 0;
        Queue<MctsNode> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty() && count <= MAX_MCTS_NODES) {
            MctsNode n = q.poll();
            count++;
            if (n.children != null) {
                q.addAll(n.children.values());
            }
        }
        return count;
    }

    @Override
    public String getName() {
        return GAMER_NAME;
    }

    @Override
    public DetailPanel getDetailPanel() {
        return new SimpleDetailPanel();
    }

    @Override
    public void preview(Game g, long timeout) throws GamePreviewException {
        // Do nothing.
    }

    @Override
    public void stateMachineStop() {
        // Match memory cleanup is handled by WebPlayerService on STOP/ABORT.
    }

    @Override
    public void stateMachineAbort() {
        // Match memory cleanup is handled by WebPlayerService on STOP/ABORT.
    }
}
