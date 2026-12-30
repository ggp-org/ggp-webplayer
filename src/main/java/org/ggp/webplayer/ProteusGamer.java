package org.ggp.webplayer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.ggp.base.apps.player.detail.DetailPanel;
import org.ggp.base.apps.player.detail.SimpleDetailPanel;
import org.ggp.base.player.gamer.event.GamerSelectedMoveEvent;
import org.ggp.base.player.gamer.exception.GamePreviewException;
import org.ggp.base.player.gamer.statemachine.StateMachineGamer;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.gdl.grammar.GdlSentence;
import org.ggp.base.util.gdl.grammar.GdlTerm;
import org.ggp.base.util.match.Match;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.StateMachine;
import org.ggp.base.util.statemachine.exceptions.GoalDefinitionException;
import org.ggp.base.util.statemachine.exceptions.MoveDefinitionException;
import org.ggp.base.util.statemachine.exceptions.TransitionDefinitionException;
import org.ggp.webplayer.ProteusMatchMemory.OnlineSymbolicValueLearner;
import org.ggp.webplayer.ProteusMatchMemory.PlannedPath;
import org.ggp.webplayer.ProteusMatchMemory.PpaStats;
import org.ggp.webplayer.ProteusMatchMemory.ProteusNode;

/**
 * PropNet-free creative GGP agent deployed experimentally on Webplayer3 ({@code 3.player.ggp.org}).
 * <p>
 * Combines six low-cost, literature-backed techniques within App Engine F1 limits:
 * <ol>
 *   <li>Verified non-PropNet GDL join-order optimization ({@link ProteusGameProfile}).</li>
 *   <li>Static GDL goal-clause X-Ray partial completion evaluator ({@link ProteusGameProfile}).</li>
 *   <li>Self-supervised online symbolic value learner + constant-0 intermediate-goal suppressor.</li>
 *   <li>Iterated Width {@code IW(1)} + Goal-Guided Best-First {@code IW(2)} for puzzles.</li>
 *   <li>Sequential Halving (SHOT/Gumbel-SH) root + memory-bounded GRAVE + Implicit Minimax +
 *       MCTS-Solver + LGRF/Softmax-PPA playouts + self-calibrated Dynamic Early Playout Termination,
 *       with Killer/History Alpha-Beta fallback on slow provers.</li>
 *   <li>Simultaneous & multi-player Regret-Matching+ ({@code RM+}) with empirical opponent modeling.</li>
 * </ol>
 */
public final class ProteusGamer extends StateMachineGamer {
    public static final String GAMER_NAME = "Proteus";

    private static final int MAX_MCTS_NODES = 1200;
    private static final int MAX_CHILDREN_PER_NODE = 128;
    private static final int MAX_ROLLOUT_DEPTH = 100;
    private static final int MAX_IW2_STATES = 600;
    private static final int MAX_ALPHA_BETA_TT = 2048;
    private static final int MAX_KILLER_DEPTH = 16;
    private static final int MAX_ROOT_HALVING_CANDIDATES = 24;

    private static final double UCB_C = 0.50;
    private static final double GRAVE_BIAS = 0.12;
    private static final double SP_VARIANCE_D = 0.05;
    private static final double GUMBEL_JITTER_SCALE = 0.015;
    private static final double LGRF_PROB = 0.45;
    private static final double PPA_ALPHA = 0.35;
    private static final double PPA_TEMP = 1.0;
    private static final double PPA_WEIGHT_CLAMP = 4.0;
    private static final int EPT_FIXED_DEPTH = 32;

    private static final long PROBE_WINDOW_MS = 450L;
    private static final int MIN_ROLLOUTS_FOR_MCTS = 8;
    private static final long MAX_SIEVE_MS = 1500L;

    private final long maxThinkTimeMs;
    private final ProteusGameProfile.Cache profileCache;
    private ProteusMatchMemory memory;

    public ProteusGamer(
        long maxThinkTimeMs,
        ProteusGameProfile.Cache profileCache,
        ProteusMatchMemory memory
    ) {
        this.maxThinkTimeMs = maxThinkTimeMs;
        this.profileCache = profileCache;
        this.memory = memory != null ? memory : new ProteusMatchMemory();
    }

    void attachMemory(ProteusMatchMemory memory) {
        if (memory != null) {
            this.memory = memory;
        }
    }

    @Override
    public StateMachine getInitialStateMachine() {
        return new ProteusGameProfile.ProteusStateMachineProxy(profileCache);
    }

    @Override
    public void stateMachineMetaGame(long timeout)
        throws TransitionDefinitionException, MoveDefinitionException, GoalDefinitionException {
        // Keep START fast; ProteusGameProfile initialization already ran inside initialize().
    }

    @Override
    public Move stateMachineSelectMove(long timeout)
        throws TransitionDefinitionException, MoveDefinitionException, GoalDefinitionException {
        StateMachine sm = getStateMachine();
        ProteusGameProfile profile = resolveProfile(sm);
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
            selection = selectSinglePlayerMove(sm, profile, rootState, myRole, myMoves, startMs, deadlineMs);
        } else if (roles.size() == 2 && sm.getLegalMoves(rootState, roles.get(1 - myRoleIdx)).size() == 1) {
            selection = selectTwoPlayerAlternatingMove(sm, profile, rootState, roles, myRoleIdx, myMoves, startMs, deadlineMs);
        } else {
            selection = selectSimultaneousOrMultiPlayerMove(sm, profile, rootState, roles, myRoleIdx, myMoves, startMs, deadlineMs);
        }

        notifyObservers(new GamerSelectedMoveEvent(myMoves, selection, System.currentTimeMillis() - startMs));
        return selection;
    }

    private ProteusGameProfile resolveProfile(StateMachine sm) {
        if (sm instanceof ProteusGameProfile.ProteusStateMachineProxy proxy) {
            return proxy.profile();
        }
        return null;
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
    // Mode 1: Single-Player Puzzles (IW(1) -> Goal-Guided IW(2) -> SP-MCTS)
    // =========================================================================

    private Move selectSinglePlayerMove(
        StateMachine sm,
        ProteusGameProfile profile,
        MachineState rootState,
        Role myRole,
        List<Move> myMoves,
        long startMs,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        Move fallback = myMoves.get(ThreadLocalRandom.current().nextInt(myMoves.size()));
        int bestGoal = -1;
        List<Move> bestPath = null;

        // 1. Follow cached winning/best trajectory immediately.
        PlannedPath cached = memory.getPlannedPath();
        if (cached != null && cached.startState.equals(rootState) && !cached.moves.isEmpty()) {
            Move nextPlanned = cached.moves.get(0);
            if (myMoves.contains(nextPlanned)) {
                if (cached.terminalGoal >= 100) {
                    cacheAndAdvancePath(sm, rootState, cached.moves, cached.terminalGoal);
                    return nextPlanned;
                }
                bestGoal = cached.terminalGoal;
                bestPath = cached.moves;
                fallback = nextPlanned;
            }
        }

        long remaining = Math.max(100L, deadlineMs - System.currentTimeMillis());

        // 2. Iterated Width IW(1): extremely fast deep planning via ground-atom novelty pruning.
        long iw1Deadline = Math.min(deadlineMs, System.currentTimeMillis() + Math.min(350L, remaining / 4L));
        SearchResult iw1 = runIteratedWidthOne(sm, rootState, myRole, iw1Deadline);
        if (iw1.bestPath != null && iw1.bestGoal > bestGoal) {
            bestGoal = iw1.bestGoal;
            bestPath = iw1.bestPath;
            fallback = bestPath.get(0);
        }
        if (bestPath != null && bestGoal >= 100) {
            cacheAndAdvancePath(sm, rootState, bestPath, bestGoal);
            return bestPath.get(0);
        }

        // 3. Goal-Guided Best-First IW(2) with fixed 2 KB (16,384-bit) pair-novelty bitset.
        long now = System.currentTimeMillis();
        long iw2Deadline = Math.min(deadlineMs, now + Math.min(700L, (long) (Math.max(0L, deadlineMs - now) * 0.40)));
        if (now < iw2Deadline) {
            SearchResult iw2 = runBestFirstIw2(sm, profile, rootState, myRole, iw2Deadline);
            if (iw2.bestPath != null && iw2.bestGoal > bestGoal) {
                bestGoal = iw2.bestGoal;
                bestPath = iw2.bestPath;
                fallback = bestPath.get(0);
            }
            if (bestPath != null && bestGoal >= 100) {
                cacheAndAdvancePath(sm, rootState, bestPath, bestGoal);
                return bestPath.get(0);
            }
        }

        // 4. Novelty- & GRAVE-enhanced SP-MCTS with LGRF/PPA and trajectory tracking.
        if (System.currentTimeMillis() >= deadlineMs) {
            if (bestPath != null && bestGoal > 0) {
                cacheAndAdvancePath(sm, rootState, bestPath, bestGoal);
                return bestPath.get(0);
            }
            return fallback;
        }

        List<Role> roles = sm.getRoles();
        List<Map<Move, PpaStats>> ppa = memory.getOrInitDecayedPpa(1);
        List<Map<Move, Move>> lgrf = memory.getOrInitLgrf(1);
        OnlineSymbolicValueLearner learner = memory.getOrInitLearner(roles);
        ProteusNode root = promoteOrCreateRoot(sm, rootState, 1);
        int nodeCount = countNodes(root);
        Set<GdlSentence> rolloutNovelty = new HashSet<>();

        while (System.currentTimeMillis() < deadlineMs) {
            List<ProteusNode> nodePath = new ArrayList<>();
            List<Integer> moveIdxPath = new ArrayList<>();
            List<Move> actionSeq = new ArrayList<>();

            ProteusNode curr = root;
            ProteusNode refNode = root;
            nodePath.add(curr);
            MachineState rolloutStart = null;

            while (!curr.terminal) {
                if (curr.visits >= ProteusMatchMemory.GRAVE_REF && curr.amafByRole != null) {
                    refNode = curr;
                }
                List<Move> moves = curr.roleMoves.get(0);
                int chosenIdx = selectSinglePlayerGraveUcb(curr, refNode, ppa.get(0), moves);
                Move chosenMove = moves.get(chosenIdx);
                moveIdxPath.add(chosenIdx);
                actionSeq.add(chosenMove);

                List<Move> joint = Collections.singletonList(chosenMove);
                ProteusNode child = curr.children.get(joint);
                if (child == null) {
                    MachineState nextState = sm.getNextState(curr.state, joint);
                    if (nodeCount < MAX_MCTS_NODES && curr.children.size() < MAX_CHILDREN_PER_NODE) {
                        child = createNode(sm, nextState, 1, false);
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
            double reward;
            boolean reachedTerminal;
            int terminalGoal = -1;

            if (rolloutStart == null && curr.terminal) {
                reward = curr.terminalGoals[0];
                reachedTerminal = true;
                terminalGoal = (int) Math.round(reward * 100.0);
            } else {
                SpRolloutResult rr = runSinglePlayerPlayout(
                    sm, profile, simState, prevState, roles, myRole, ppa.get(0), learner, rolloutNovelty, deadlineMs, rolloutMoves
                );
                reward = rr.reward;
                reachedTerminal = rr.reachedTerminal;
                terminalGoal = rr.terminalGoal;
                if (reachedTerminal) {
                    learner.observeTerminal(rr.finalState, simState, new double[] { reward });
                }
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

            // Backpropagate values, variance, lazy GRAVE AMAF, and PPA stats.
            for (int i = 0; i < nodePath.size(); i++) {
                ProteusNode n = nodePath.get(i);
                n.visits++;
                n.rewardSums[0] += reward;
                if (n.visits >= ProteusMatchMemory.GRAVE_REF) {
                    n.ensureAmafAllocated(1);
                }
                if (i < moveIdxPath.size()) {
                    int mIdx = moveIdxPath.get(i);
                    n.moveVisits[0][mIdx] += 1.0;
                    n.moveRewardSums[0][mIdx] += reward;
                    n.moveRewardSqSums[0][mIdx] += reward * reward;
                }
                if (n.amafByRole != null) {
                    for (int j = i; j < actionSeq.size(); j++) {
                        n.recordAmaf(0, actionSeq.get(j), reward);
                    }
                    for (Move m : rolloutMoves) {
                        n.recordAmaf(0, m, reward);
                    }
                }
            }
            updatePpaMean(ppa.get(0), actionSeq, reward);
            updatePpaMean(ppa.get(0), rolloutMoves, reward);
            // Keep LGRF reference warm even if unused in 1P.
            if (lgrf.get(0).size() > ProteusMatchMemory.MAX_LGRF_ENTRIES_PER_ROLE) {
                lgrf.get(0).clear();
            }
        }

        memory.saveRoot(root);
        if (bestPath != null && bestGoal > 0) {
            cacheAndAdvancePath(sm, rootState, bestPath, bestGoal);
            return bestPath.get(0);
        }
        int bestIdx = pickBestRootMoveIndex(root, 0, null);
        return bestIdx >= 0 ? root.roleMoves.get(0).get(bestIdx) : fallback;
    }

    private record SearchResult(List<Move> bestPath, int bestGoal) {}

    private static final class PlanNode {
        final MachineState state;
        final PlanNode parent;
        final Move move;
        final int depth;
        final double priority;

        PlanNode(MachineState state, PlanNode parent, Move move, int depth, double priority) {
            this.state = state;
            this.parent = parent;
            this.move = move;
            this.depth = depth;
            this.priority = priority;
        }

        List<Move> reconstructPath() {
            List<Move> path = new ArrayList<>(depth);
            PlanNode curr = this;
            while (curr.parent != null) {
                path.add(curr.move);
                curr = curr.parent;
            }
            Collections.reverse(path);
            return path;
        }
    }

    private SearchResult runIteratedWidthOne(
        StateMachine sm,
        MachineState rootState,
        Role myRole,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        Set<GdlSentence> seenAtoms = new HashSet<>(rootState.getContents());
        Set<MachineState> visited = new HashSet<>();
        visited.add(rootState);

        Queue<PlanNode> queue = new ArrayDeque<>();
        queue.add(new PlanNode(rootState, null, null, 0, 0.0));

        int bestGoal = -1;
        List<Move> bestPath = null;
        int expanded = 0;

        while (!queue.isEmpty() && expanded < 800 && System.currentTimeMillis() < deadlineMs) {
            PlanNode curr = queue.poll();
            expanded++;
            List<Move> legals = sm.getLegalMoves(curr.state, myRole);
            for (Move move : legals) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    return new SearchResult(bestPath, bestGoal);
                }
                MachineState next = sm.getNextState(curr.state, Collections.singletonList(move));
                if (!visited.add(next)) {
                    continue;
                }
                PlanNode nextNode = new PlanNode(next, curr, move, curr.depth + 1, 0.0);
                if (sm.isTerminal(next)) {
                    int goal = sm.getGoal(next, myRole);
                    if (goal > bestGoal) {
                        bestGoal = goal;
                        bestPath = nextNode.reconstructPath();
                        if (bestGoal >= 100) {
                            return new SearchResult(bestPath, bestGoal);
                        }
                    }
                    continue;
                }
                // IW(1) novelty test: keep state only if it introduces at least one new ground atom.
                boolean isNovel = false;
                for (GdlSentence atom : next.getContents()) {
                    if (seenAtoms.add(atom)) {
                        isNovel = true;
                    }
                }
                if (isNovel) {
                    queue.add(nextNode);
                }
            }
        }
        return new SearchResult(bestPath, bestGoal);
    }

    private SearchResult runBestFirstIw2(
        StateMachine sm,
        ProteusGameProfile profile,
        MachineState rootState,
        Role myRole,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        // Fixed 2 KB (16,384-bit) fluent-pair novelty bitset.
        long[] pairBitset = new long[256];
        Map<GdlSentence, Integer> atomIds = new HashMap<>();
        markPairsNovel(rootState.getContents(), atomIds, pairBitset);

        Set<MachineState> visited = new HashSet<>();
        visited.add(rootState);

        PriorityQueue<PlanNode> open = new PriorityQueue<>(
            Comparator.comparingDouble((PlanNode n) -> n.priority).reversed()
        );
        open.add(new PlanNode(rootState, null, null, 0, scoreIw2Node(profile, rootState, 0)));

        int bestGoal = -1;
        List<Move> bestPath = null;
        int expanded = 0;

        while (!open.isEmpty() && expanded < MAX_IW2_STATES && System.currentTimeMillis() < deadlineMs) {
            PlanNode curr = open.poll();
            expanded++;
            List<Move> legals = sm.getLegalMoves(curr.state, myRole);
            for (Move move : legals) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    return new SearchResult(bestPath, bestGoal);
                }
                MachineState next = sm.getNextState(curr.state, Collections.singletonList(move));
                if (!visited.add(next)) {
                    continue;
                }
                PlanNode nextNode = new PlanNode(next, curr, move, curr.depth + 1, 0.0);
                if (sm.isTerminal(next)) {
                    int goal = sm.getGoal(next, myRole);
                    if (goal > bestGoal) {
                        bestGoal = goal;
                        bestPath = nextNode.reconstructPath();
                        if (bestGoal >= 100) {
                            return new SearchResult(bestPath, bestGoal);
                        }
                    }
                    continue;
                }
                if (markPairsNovel(next.getContents(), atomIds, pairBitset)) {
                    double prio = scoreIw2Node(profile, next, curr.depth + 1);
                    open.add(new PlanNode(next, curr, move, curr.depth + 1, prio));
                }
            }
        }
        return new SearchResult(bestPath, bestGoal);
    }

    private double scoreIw2Node(ProteusGameProfile profile, MachineState state, int depth) {
        double goalComp = profile != null ? profile.evaluateGoalCompletion(state, 0) : -1.0;
        double base = goalComp >= 0.0 ? goalComp : 0.5;
        return base - 0.01 * depth;
    }

    private static boolean markPairsNovel(
        Set<GdlSentence> contents,
        Map<GdlSentence, Integer> atomIds,
        long[] bitset
    ) {
        int size = contents.size();
        int[] ids = new int[Math.min(size, 48)];
        int count = 0;
        boolean novel = false;
        for (GdlSentence s : contents) {
            Integer id = atomIds.get(s);
            if (id == null) {
                id = atomIds.size() + 1;
                if (atomIds.size() < 4096) {
                    atomIds.put(s, id);
                }
                novel = true;
            }
            if (count < ids.length) {
                ids[count++] = id;
            }
        }
        for (int i = 0; i < count; i++) {
            int a = ids[i];
            for (int j = i + 1; j < count; j++) {
                int b = ids[j];
                int lo = Math.min(a, b);
                int hi = Math.max(a, b);
                int hash = ((lo * 73856093) ^ (hi * 19349663)) & 16383;
                int word = hash >>> 6;
                long mask = 1L << (hash & 63);
                if ((bitset[word] & mask) == 0L) {
                    bitset[word] |= mask;
                    novel = true;
                }
            }
        }
        return novel;
    }

    private int selectSinglePlayerGraveUcb(
        ProteusNode node,
        ProteusNode refNode,
        Map<Move, PpaStats> ppa,
        List<Move> moves
    ) {
        int m = moves.size();
        double logParent = Math.log(Math.max(1, node.visits));
        int offset = ThreadLocalRandom.current().nextInt(m);
        int bestIdx = offset;
        double bestScore = Double.NEGATIVE_INFINITY;

        for (int k = 0; k < m; k++) {
            int i = (k + offset) % m;
            Move move = moves.get(i);
            double n = node.moveVisits[0][i];
            double[] amaf = lookupAmaf(refNode, 0, move);
            if (n == 0.0) {
                double fpu = 1.0 + 0.2 * (amaf != null ? (amaf[1] / amaf[0]) : ppaMean(ppa, move));
                if (fpu > bestScore) {
                    bestScore = fpu;
                    bestIdx = i;
                }
                continue;
            }
            double q = node.moveRewardSums[0][i] / n;
            double est = blendGrave(q, n, amaf);
            double variance = Math.max(0.0, (node.moveRewardSqSums[0][i] - n * q * q) / n);
            double score = est + UCB_C * Math.sqrt(logParent / n) + Math.sqrt((variance + SP_VARIANCE_D) / n);
            if (score > bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private record SpRolloutResult(double reward, boolean reachedTerminal, int terminalGoal, MachineState finalState) {}

    private SpRolloutResult runSinglePlayerPlayout(
        StateMachine sm,
        ProteusGameProfile profile,
        MachineState startState,
        MachineState prevState,
        List<Role> roles,
        Role myRole,
        Map<Move, PpaStats> ppa,
        OnlineSymbolicValueLearner learner,
        Set<GdlSentence> rolloutNovelty,
        long deadlineMs,
        List<Move> playedMoves
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        MachineState curr = startState;
        MachineState prev = prevState;
        int depth = 0;
        double noveltyBonus = 0.0;

        while (!sm.isTerminal(curr) && depth < MAX_ROLLOUT_DEPTH) {
            if (System.currentTimeMillis() >= deadlineMs) {
                break;
            }
            if (depth >= EPT_FIXED_DEPTH && learner.isConfident(0)) {
                break;
            }
            List<Move> legals;
            try {
                legals = sm.getLegalMoves(curr, myRole);
            } catch (MoveDefinitionException e) {
                break;
            }
            if (legals.isEmpty()) {
                break;
            }
            Move chosen = pickPpaSoftmaxMove(legals, ppa);
            MachineState next = sm.getNextState(curr, Collections.singletonList(chosen));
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
            if (rolloutNovelty.size() < 2048) {
                for (GdlSentence atom : curr.getContents()) {
                    if (rolloutNovelty.add(atom)) {
                        noveltyBonus = 0.02;
                    }
                }
            }
        }
        if (sm.isTerminal(curr)) {
            int g = sm.getGoal(curr, myRole);
            return new SpRolloutResult(g / 100.0, true, g, curr);
        }
        double[] eval = evaluateComposite(sm, profile, curr, roles, learner, true);
        return new SpRolloutResult(Math.min(0.95, eval[0] + noveltyBonus), false, -1, curr);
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

    // =========================================================================
    // Mode 2: Two-Player Alternating Games
    // (Budgeted Sieve + Sequential Halving + GRAVE + Implicit Minimax + LGRF/PPA + EPT)
    // =========================================================================

    private Move selectTwoPlayerAlternatingMove(
        StateMachine sm,
        ProteusGameProfile profile,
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
        OnlineSymbolicValueLearner learner = memory.getOrInitLearner(roles);

        // Step 1: Two-pass time-budgeted Tactical Root Sieve (<= 65% of budget, max 1500ms).
        // Pass 1a: Inspect all 1-ply successors first so an immediate win is never missed.
        long sieveDeadline = Math.min(
            deadlineMs,
            startMs + Math.min(MAX_SIEVE_MS, Math.max(200L, (long) ((deadlineMs - startMs) * 0.65)))
        );
        List<Move> shuffled = new ArrayList<>(myMoves);
        Collections.shuffle(shuffled);

        List<Move> safeMoves = new ArrayList<>();
        List<Move> nonTerminalCandidates = new ArrayList<>();
        Map<Move, MachineState> onePlyStates = new HashMap<>();
        Map<Move, Double> movePriors = new HashMap<>();
        Map<Move, Integer> exactTerminalScores = new HashMap<>();
        Move bestLosingMove = shuffled.get(0);
        int bestLosingScore = -1;
        Move bestTerminalMove = null;
        int bestTerminalScore = -1;

        for (Move myMove : shuffled) {
            if (System.currentTimeMillis() >= deadlineMs) {
                if (!nonTerminalCandidates.isEmpty()) {
                    safeMoves.addAll(nonTerminalCandidates);
                }
                break;
            }
            List<Move> joint = makeTwoPlayerJoint(myRoleIdx, myMove, oppNoop);
            MachineState s1 = sm.getNextState(rootState, joint);
            onePlyStates.put(myMove, s1);

            if (sm.isTerminal(s1)) {
                int myGoal = sm.getGoal(s1, myRole);
                int oppGoal = sm.getGoal(s1, oppRole);
                learner.observeTerminal(s1, rootState, twoPlayerVec(myRoleIdx, myGoal / 100.0, oppGoal / 100.0));
                if (myGoal >= 100) {
                    return myMove;
                }
                exactTerminalScores.put(myMove, myGoal);
                movePriors.put(myMove, myGoal / 100.0);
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
            } else {
                nonTerminalCandidates.add(myMove);
            }
        }

        // Pass 1b: Check 2-ply forced wins and opponent forced-loss refutations within sieve budget.
        List<Map<Move, Move>> lgrf = memory.getOrInitLgrf(2);
        Move killerReply1 = null;
        Move killerReply2 = null;
        for (int candIdx = 0; candIdx < nonTerminalCandidates.size(); candIdx++) {
            Move myMove = nonTerminalCandidates.get(candIdx);
            if (System.currentTimeMillis() >= deadlineMs) {
                for (int j = candIdx; j < nonTerminalCandidates.size(); j++) {
                    safeMoves.add(nonTerminalCandidates.get(j));
                }
                break;
            }
            MachineState s1 = onePlyStates.get(myMove);
            if (System.currentTimeMillis() >= sieveDeadline && !safeMoves.isEmpty()) {
                safeMoves.add(myMove);
                double[] eval = evaluateComposite(sm, profile, s1, roles, learner, false);
                movePriors.put(myMove, eval[myRoleIdx]);
                continue;
            }

            List<Move> myReplies = sm.getLegalMoves(s1, myRole);
            List<Move> oppReplies = sm.getLegalMoves(s1, oppRole);
            if (myReplies.size() != 1) {
                safeMoves.add(myMove);
                double[] eval = evaluateComposite(sm, profile, s1, roles, learner, false);
                movePriors.put(myMove, eval[myRoleIdx]);
                continue;
            }

            List<Move> orderedOppReplies = oppReplies;
            boolean hasK1 = killerReply1 != null && oppReplies.contains(killerReply1);
            boolean hasK2 = killerReply2 != null && !killerReply2.equals(killerReply1) && oppReplies.contains(killerReply2);
            if (hasK1 || hasK2) {
                orderedOppReplies = new ArrayList<>(oppReplies.size());
                if (hasK1) {
                    orderedOppReplies.add(killerReply1);
                }
                if (hasK2) {
                    orderedOppReplies.add(killerReply2);
                }
                for (Move r : oppReplies) {
                    if ((hasK1 && r.equals(killerReply1)) || (hasK2 && r.equals(killerReply2))) {
                        continue;
                    }
                    orderedOppReplies.add(r);
                }
            }

            Move myReplyNoop = myReplies.get(0);
            boolean allTerminal = true;
            int minMyGoal = 100;
            boolean oppCanForceLoss = false;
            int worstForcedGoal = 100;

            for (Move oppReply : orderedOppReplies) {
                long innerNow = System.currentTimeMillis();
                if (innerNow >= deadlineMs || (innerNow >= sieveDeadline && !safeMoves.isEmpty())) {
                    allTerminal = false;
                    break;
                }
                MachineState s2 = sm.getNextState(s1, makeTwoPlayerJoint(myRoleIdx, myReplyNoop, oppReply));
                if (sm.isTerminal(s2)) {
                    int gMy = sm.getGoal(s2, myRole);
                    int gOpp = sm.getGoal(s2, oppRole);
                    learner.observeTerminal(s2, s1, twoPlayerVec(myRoleIdx, gMy / 100.0, gOpp / 100.0));
                    minMyGoal = Math.min(minMyGoal, gMy);
                    if (gMy == 0 || (gOpp > gMy && gMy < 50)) {
                        oppCanForceLoss = true;
                        worstForcedGoal = Math.min(worstForcedGoal, gMy);
                        allTerminal = false;
                        if (!oppReply.equals(killerReply1)) {
                            killerReply2 = killerReply1;
                            killerReply1 = oppReply;
                        }
                        lgrf.get(oppRoleIdx).put(myMove, oppReply);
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
                return myMove;
            }

            if (oppCanForceLoss) {
                if (worstForcedGoal > bestLosingScore) {
                    bestLosingScore = worstForcedGoal;
                    bestLosingMove = myMove;
                }
            } else {
                safeMoves.add(myMove);
                double[] eval = evaluateComposite(sm, profile, s1, roles, learner, false);
                movePriors.put(myMove, eval[myRoleIdx]);
            }
        }

        if (safeMoves.isEmpty()) {
            return bestTerminalMove != null && bestTerminalScore >= bestLosingScore ? bestTerminalMove : bestLosingMove;
        }
        if (safeMoves.size() == 1) {
            return safeMoves.get(0);
        }
        if (System.currentTimeMillis() >= deadlineMs) {
            return bestTerminalMove != null ? bestTerminalMove : safeMoves.get(0);
        }

        // Step 2: Sequential Halving Root Scheduler (SHOT/Gumbel-SH) + GRAVE + Implicit Minimax + LGRF/PPA + EPT.
        List<Map<Move, PpaStats>> ppa = memory.getOrInitDecayedPpa(2);
        ProteusNode root = promoteOrCreateRoot(sm, rootState, 2);
        root.ensureAmafAllocated(2);
        int nodeCount = countNodes(root);

        List<Move> rootMoves = root.roleMoves.get(myRoleIdx);
        Map<Move, Integer> moveToRootIdx = new HashMap<>(rootMoves.size() * 2);
        for (int i = 0; i < rootMoves.size(); i++) {
            moveToRootIdx.put(rootMoves.get(i), i);
        }

        // Seed active halving pool ranked by prior + small Gumbel noise (cap width at 24).
        List<Move> rankedSafe = new ArrayList<>(safeMoves);
        Map<Move, Double> gumbelScores = new HashMap<>();
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        for (Move m : rankedSafe) {
            double u = Math.max(1e-9, Math.min(1.0 - 1e-9, rng.nextDouble()));
            double gumbel = -Math.log(-Math.log(u));
            double prior = movePriors.getOrDefault(m, 0.5);
            gumbelScores.put(m, prior + GUMBEL_JITTER_SCALE * gumbel);
        }
        rankedSafe.sort((a, b) -> Double.compare(gumbelScores.get(b), gumbelScores.get(a)));
        List<Move> activeMoves = new ArrayList<>(
            rankedSafe.subList(0, Math.min(MAX_ROOT_HALVING_CANDIDATES, rankedSafe.size()))
        );

        long searchStartMs = System.currentTimeMillis();
        long probeDeadline = Math.min(deadlineMs, searchStartMs + PROBE_WINDOW_MS);
        int totalRounds = Math.max(1, (int) Math.ceil(Math.log(Math.max(2, activeMoves.size())) / Math.log(2.0)));
        long roundSliceMs = Math.max(120L, (deadlineMs - searchStartMs) / totalRounds);
        long nextHalveAt = searchStartMs + roundSliceMs;
        int simsInRound = 0;
        int rolloutsCompleted = 0;
        boolean switchedToAlphaBeta = false;
        Set<Move> provenLosses = new HashSet<>();

        while (System.currentTimeMillis() < deadlineMs) {
            if (!switchedToAlphaBeta && rolloutsCompleted < MIN_ROLLOUTS_FOR_MCTS
                && System.currentTimeMillis() >= probeDeadline) {
                switchedToAlphaBeta = true;
                break;
            }

            // Confidence-gated Sequential Halving: halve only after >= 6 sims per surviving candidate.
            long now = System.currentTimeMillis();
            if (activeMoves.size() > 4 && now >= nextHalveAt && simsInRound >= 6 * activeMoves.size()) {
                int keep = Math.max(4, (activeMoves.size() + 1) / 2);
                activeMoves.sort((a, b) -> Double.compare(
                    scoreRootCandidate(root, moveToRootIdx.get(b), myRoleIdx, oppNoop, rootMoves, movePriors),
                    scoreRootCandidate(root, moveToRootIdx.get(a), myRoleIdx, oppNoop, rootMoves, movePriors)
                ));
                activeMoves = new ArrayList<>(activeMoves.subList(0, keep));
                simsInRound = 0;
                long rem = Math.max(100L, deadlineMs - now);
                int remRounds = Math.max(1, (int) Math.ceil(Math.log(Math.max(2, activeMoves.size())) / Math.log(2.0)));
                nextHalveAt = now + Math.max(100L, rem / remRounds);
            }

            Move chosenRootMove = selectRootGraveUcbMove(
                root, activeMoves, moveToRootIdx, myRoleIdx, oppNoop, movePriors, ppa.get(myRoleIdx), rng
            );
            simsInRound++;
            int rootMoveIdx = moveToRootIdx.getOrDefault(chosenRootMove, 0);

            List<ProteusNode> nodePath = new ArrayList<>();
            List<int[]> moveIdxPath = new ArrayList<>();
            List<List<Move>> actionPath = new ArrayList<>();

            nodePath.add(root);
            ProteusNode refNode = root;
            int[] rootJointIdx = new int[2];
            rootJointIdx[myRoleIdx] = rootMoveIdx;
            rootJointIdx[oppRoleIdx] = 0;
            List<Move> rootJoint = makeTwoPlayerJoint(myRoleIdx, chosenRootMove, oppNoop);
            moveIdxPath.add(rootJointIdx);
            actionPath.add(rootJoint);

            ProteusNode curr;
            MachineState rolloutStart = null;
            ProteusNode child = root.children.get(rootJoint);
            if (child == null) {
                MachineState nextState = onePlyStates.get(chosenRootMove);
                if (nextState == null) {
                    nextState = sm.getNextState(rootState, rootJoint);
                    onePlyStates.put(chosenRootMove, nextState);
                }
                if (nodeCount < MAX_MCTS_NODES && root.children.size() < MAX_CHILDREN_PER_NODE) {
                    child = createNode(sm, nextState, 2, false);
                    root.children.put(rootJoint, child);
                    nodeCount++;
                    if (!child.terminal) {
                        double[] h = evaluateComposite(sm, profile, nextState, roles, learner, false);
                        child.setInitialHeuristic(h);
                    }
                    nodePath.add(child);
                    curr = child;
                } else {
                    curr = root;
                    rolloutStart = nextState;
                }
            } else {
                nodePath.add(child);
                curr = child;

                // Descend further in tree using GRAVE + Implicit Minimax + Solver pruning.
                while (!curr.terminal && !curr.solved) {
                    if (System.currentTimeMillis() >= deadlineMs) {
                        break;
                    }
                    if (curr.visits >= ProteusMatchMemory.GRAVE_REF && curr.amafByRole != null) {
                        refNode = curr;
                    }
                    int[] chosenIndices = selectGraveMinimaxMoveIndices(curr, refNode, ppa);
                    List<Move> joint = buildJointMove(curr.roleMoves, chosenIndices);
                    moveIdxPath.add(chosenIndices);
                    actionPath.add(joint);

                    ProteusNode nextChild = curr.children.get(joint);
                    if (nextChild == null) {
                        MachineState nextState = sm.getNextState(curr.state, joint);
                        if (nodeCount < MAX_MCTS_NODES && curr.children.size() < MAX_CHILDREN_PER_NODE) {
                            nextChild = createNode(sm, nextState, 2, false);
                            curr.children.put(joint, nextChild);
                            nodeCount++;
                            if (!nextChild.terminal) {
                                double[] h = evaluateComposite(sm, profile, nextState, roles, learner, false);
                                nextChild.setInitialHeuristic(h);
                            }
                            nodePath.add(nextChild);
                            curr = nextChild;
                            break;
                        } else {
                            rolloutStart = nextState;
                            break;
                        }
                    }
                    nodePath.add(nextChild);
                    curr = nextChild;
                }
            }

            double[] rewards;
            List<List<Move>> rolloutActions = new ArrayList<>();
            boolean isRealTerminal;
            if (rolloutStart == null && curr.solved && curr.solvedValues != null) {
                rewards = curr.solvedValues;
                isRealTerminal = curr.terminal;
            } else {
                MachineState simStart = rolloutStart != null ? rolloutStart : curr.state;
                Move lastNonNoop = findLastNonNoop(actionPath, oppRoleIdx);
                boolean allowEpt = learner.isAnyConfident() && ((rolloutsCompleted & 1) == 1);
                MultiRolloutResult rr = runTwoPlayerLgrfPpaPlayout(
                    sm, profile, simStart, roles, myRoleIdx, ppa, lgrf, learner, lastNonNoop, allowEpt, deadlineMs, rolloutActions
                );
                rewards = rr.rewards;
                isRealTerminal = rr.reachedTerminal;
                if (isRealTerminal) {
                    learner.observeTerminal(rr.finalState, simStart, rewards);
                    updateLgrfFromPlayout(lgrf, actionPath, rolloutActions, rewards);
                }
            }
            rolloutsCompleted++;

            backpropagateProteus(nodePath, moveIdxPath, actionPath, rolloutActions, rewards, 2);
            updateMultiRolePpa(ppa, actionPath, rolloutActions, rewards);

            // Check for proven wins / prune proven losses among active root candidates.
            ProteusNode evalChild = root.children.get(rootJoint);
            if (evalChild != null && evalChild.solved && evalChild.solvedValues != null) {
                if (evalChild.solvedValues[myRoleIdx] >= 1.0) {
                    memory.saveRoot(root);
                    return chosenRootMove;
                }
                if (evalChild.solvedValues[myRoleIdx] <= 0.0 && activeMoves.size() > 1) {
                    provenLosses.add(chosenRootMove);
                    activeMoves.remove(chosenRootMove);
                    if (activeMoves.size() == 1) {
                        memory.saveRoot(root);
                        return activeMoves.get(0);
                    }
                }
            }
        }

        memory.saveRoot(root);

        if (switchedToAlphaBeta && System.currentTimeMillis() < deadlineMs) {
            Move abMove = runCompositeAlphaBeta(
                sm, profile, rootState, roles, myRoleIdx, activeMoves, learner, deadlineMs
            );
            if (abMove != null) {
                return abMove;
            }
        }

        Move bestMove = activeMoves.get(0);
        double bestScore = Double.NEGATIVE_INFINITY;
        int bestIdx = -1;
        for (Move m : activeMoves) {
            if (provenLosses.contains(m)) {
                continue;
            }
            int idx = moveToRootIdx.getOrDefault(m, -1);
            if (idx < 0) {
                continue;
            }
            double sc = scoreRootCandidateFinal(root, idx, myRoleIdx, oppNoop, rootMoves, movePriors);
            if (sc > bestScore) {
                bestScore = sc;
                bestMove = m;
                bestIdx = idx;
            }
        }

        if (bestTerminalMove != null && bestIdx >= 0 && root.moveVisits[myRoleIdx][bestIdx] > 0) {
            double estScore = (root.moveRewardSums[myRoleIdx][bestIdx] / root.moveVisits[myRoleIdx][bestIdx]) * 100.0;
            if (bestTerminalScore > estScore + 2.0 && !exactTerminalScores.containsKey(bestMove)) {
                return bestTerminalMove;
            }
        }
        return bestMove;
    }

    private static Move selectRootGraveUcbMove(
        ProteusNode root,
        List<Move> activeMoves,
        Map<Move, Integer> moveToRootIdx,
        int myRoleIdx,
        Move oppNoop,
        Map<Move, Double> movePriors,
        Map<Move, PpaStats> myPpa,
        ThreadLocalRandom rng
    ) {
        double logParent = Math.log(Math.max(1, root.visits));
        Move bestMove = activeMoves.get(0);
        double bestScore = Double.NEGATIVE_INFINITY;
        Move fallbackMove = activeMoves.get(0);

        for (Move m : activeMoves) {
            Integer idxObj = moveToRootIdx.get(m);
            if (idxObj == null) {
                continue;
            }
            int idx = idxObj;
            fallbackMove = m;

            ProteusNode child = root.children.get(makeTwoPlayerJoint(myRoleIdx, m, oppNoop));
            if (child != null && child.solved && child.solvedValues != null && child.solvedValues[myRoleIdx] <= 0.0) {
                continue;
            }

            double n = root.moveVisits[myRoleIdx][idx];
            double[] amaf = lookupAmaf(root, myRoleIdx, m);
            double prior = movePriors.getOrDefault(m, 0.5);
            double score;
            if (n == 0.0) {
                double amafOrPpa = amaf != null ? (amaf[1] / amaf[0]) : ppaMean(myPpa, m);
                score = 1.0 + 0.20 * prior + 0.15 * amafOrPpa + 1e-3 * rng.nextDouble();
            } else {
                double qBar = root.moveRewardSums[myRoleIdx][idx] / n;
                double graveEst = blendGrave(qBar, n, amaf);
                double mm = child != null ? child.minimaxValues[myRoleIdx] : prior;
                double alphaMm = 2.0 / (4.0 + n);
                score = (1.0 - alphaMm) * graveEst + alphaMm * mm + UCB_C * Math.sqrt(logParent / n);
            }
            if (score > bestScore) {
                bestScore = score;
                bestMove = m;
            }
        }
        return bestScore == Double.NEGATIVE_INFINITY ? fallbackMove : bestMove;
    }

    private double scoreRootCandidate(
        ProteusNode root,
        int moveIdx,
        int myRoleIdx,
        Move oppNoop,
        List<Move> rootMoves,
        Map<Move, Double> movePriors
    ) {
        double n = root.moveVisits[myRoleIdx][moveIdx];
        Move m = rootMoves.get(moveIdx);
        ProteusNode child = root.children.get(makeTwoPlayerJoint(myRoleIdx, m, oppNoop));
        if (child != null && child.solved && child.solvedValues != null) {
            if (child.solvedValues[myRoleIdx] >= 1.0) {
                return 2.0;
            }
            if (child.solvedValues[myRoleIdx] <= 0.0) {
                return -1.0;
            }
            return child.solvedValues[myRoleIdx];
        }
        double prior = movePriors.getOrDefault(m, 0.5);
        if (n <= 0.0) {
            return 0.5 * prior + 0.25;
        }
        double qBar = root.moveRewardSums[myRoleIdx][moveIdx] / n;
        double graveQ = blendGraveForFinal(qBar, n, lookupAmaf(root, myRoleIdx, m));
        double mm = child != null ? child.minimaxValues[myRoleIdx] : prior;
        double alpha = 0.75 / (4.0 + n);
        return (1.0 - alpha) * graveQ + alpha * mm + 0.05 * (2.0 / (2.0 + n)) * prior + 1e-4 * Math.min(1000.0, n);
    }

    private double scoreRootCandidateFinal(
        ProteusNode root,
        int moveIdx,
        int myRoleIdx,
        Move oppNoop,
        List<Move> rootMoves,
        Map<Move, Double> movePriors
    ) {
        double n = root.moveVisits[myRoleIdx][moveIdx];
        Move m = rootMoves.get(moveIdx);
        ProteusNode child = root.children.get(makeTwoPlayerJoint(myRoleIdx, m, oppNoop));
        if (child != null && child.solved && child.solvedValues != null) {
            if (child.solvedValues[myRoleIdx] >= 1.0) {
                return 2.0;
            }
            if (child.solvedValues[myRoleIdx] <= 0.0) {
                return -1.0;
            }
            return child.solvedValues[myRoleIdx];
        }
        if (n <= 0.0) {
            return -0.5;
        }
        double prior = movePriors.getOrDefault(m, 0.5);
        double qBar = root.moveRewardSums[myRoleIdx][moveIdx] / n;
        double graveQ = blendGraveForFinal(qBar, n, lookupAmaf(root, myRoleIdx, m));
        double mm = child != null ? child.minimaxValues[myRoleIdx] : prior;
        double alpha = 0.75 / (4.0 + n);
        return (1.0 - alpha) * graveQ + alpha * mm + 0.05 * (2.0 / (2.0 + n)) * prior + 1e-4 * Math.min(1000.0, n);
    }

    private static double blendGraveForFinal(double q, double n, double[] amaf) {
        if (amaf == null || amaf[0] <= 0.0) {
            return q;
        }
        double nAmaf = amaf[0];
        double qAmaf = amaf[1] / nAmaf;
        double betaFinal = nAmaf / (n + nAmaf + 0.40 * n * nAmaf);
        return (1.0 - betaFinal) * q + betaFinal * qAmaf;
    }

    // =========================================================================
    // Mode 3: Simultaneous & Multi-Player (Regret-Matching+ + Opponent Modeling)
    // =========================================================================

    private Move selectSimultaneousOrMultiPlayerMove(
        StateMachine sm,
        ProteusGameProfile profile,
        MachineState rootState,
        List<Role> roles,
        int myRoleIdx,
        List<Move> myMoves,
        long startMs,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        int numRoles = roles.size();
        Role myRole = roles.get(myRoleIdx);
        OnlineSymbolicValueLearner learner = memory.getOrInitLearner(roles);

        // 1. Small joint-space 1-ply guaranteed win dominance check.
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

        // 2. Build empirical opponent move distribution from match history.
        List<Map<Move, Double>> oppHistory = buildOpponentHistory(sm, numRoles, myRoleIdx);
        List<Map<Move, PpaStats>> ppa = memory.getOrInitDecayedPpa(numRoles);
        List<Map<Move, Move>> lgrf = memory.getOrInitLgrf(numRoles);
        ProteusNode root = promoteOrCreateRoot(sm, rootState, numRoles);
        root.ensureAmafAllocated(numRoles);
        int nodeCount = countNodes(root);

        long searchStartMs = System.currentTimeMillis();
        long probeDeadline = Math.min(deadlineMs, searchStartMs + PROBE_WINDOW_MS);
        int rolloutsCompleted = 0;
        boolean slowProver = false;

        while (System.currentTimeMillis() < deadlineMs) {
            if (!slowProver && rolloutsCompleted < MIN_ROLLOUTS_FOR_MCTS
                && System.currentTimeMillis() >= probeDeadline) {
                slowProver = true;
                break;
            }

            List<ProteusNode> nodePath = new ArrayList<>();
            List<int[]> moveIdxPath = new ArrayList<>();
            List<List<Move>> actionPath = new ArrayList<>();

            ProteusNode curr = root;
            ProteusNode refNode = root;
            nodePath.add(curr);
            MachineState rolloutStart = null;

            while (!curr.terminal) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    break;
                }
                if (curr.visits >= ProteusMatchMemory.GRAVE_REF && curr.amafByRole != null) {
                    refNode = curr;
                }
                int[] chosenIndices = curr.isSimultaneous()
                    ? selectRegretMatchingIndices(curr, myRoleIdx, oppHistory)
                    : selectGraveMinimaxMoveIndices(curr, refNode, ppa);
                List<Move> joint = buildJointMove(curr.roleMoves, chosenIndices);
                moveIdxPath.add(chosenIndices);
                actionPath.add(joint);

                ProteusNode child = curr.children.get(joint);
                if (child == null) {
                    MachineState nextState = sm.getNextState(curr.state, joint);
                    if (nodeCount < MAX_MCTS_NODES && curr.children.size() < MAX_CHILDREN_PER_NODE) {
                        child = createNode(sm, nextState, numRoles, false);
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
                boolean allowEpt = learner.isAnyConfident() && ((rolloutsCompleted & 1) == 1);
                MultiRolloutResult rr = runMultiPlayerLgrfPpaPlayout(
                    sm, profile, simStart, roles, ppa, lgrf, learner, allowEpt, deadlineMs, rolloutActions
                );
                rewards = rr.rewards;
                if (rr.reachedTerminal) {
                    learner.observeTerminal(rr.finalState, simStart, rewards);
                    updateLgrfFromPlayout(lgrf, actionPath, rolloutActions, rewards);
                }
            }
            rolloutsCompleted++;

            backpropagateProteus(nodePath, moveIdxPath, actionPath, rolloutActions, rewards, numRoles);
            updateMultiRolePpa(ppa, actionPath, rolloutActions, rewards);
        }

        memory.saveRoot(root);

        if (slowProver && System.currentTimeMillis() < deadlineMs) {
            Move sampled = runOnePlyCompositeFallback(sm, profile, rootState, roles, myRoleIdx, myMoves, learner, deadlineMs);
            if (sampled != null) {
                return sampled;
            }
        }

        // At simultaneous root, choose best expected value combining empirical Q and RM+ strategy mass.
        if (root.isSimultaneous()) {
            List<Move> rootMoves = root.roleMoves.get(myRoleIdx);
            int bestIdx = 0;
            double bestScore = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < rootMoves.size(); i++) {
                double n = root.moveVisits[myRoleIdx][i];
                if (n <= 0.0) {
                    continue;
                }
                double q = root.moveRewardSums[myRoleIdx][i] / n;
                double stratSum = root.strategySums[myRoleIdx][i];
                double totalStrat = sumArray(root.strategySums[myRoleIdx]);
                double stratProb = totalStrat > 0.0 ? stratSum / totalStrat : (1.0 / rootMoves.size());
                double combined = 0.35 * q + 0.65 * stratProb;
                if (combined > bestScore) {
                    bestScore = combined;
                    bestIdx = i;
                }
            }
            return rootMoves.get(bestIdx);
        }

        int bestIdx = pickBestRootMoveIndex(root, myRoleIdx, null);
        return bestIdx >= 0
            ? root.roleMoves.get(myRoleIdx).get(bestIdx)
            : myMoves.get(ThreadLocalRandom.current().nextInt(myMoves.size()));
    }

    private List<Map<Move, Double>> buildOpponentHistory(StateMachine sm, int numRoles, int myRoleIdx) {
        List<Map<Move, Double>> history = new ArrayList<>(numRoles);
        for (int r = 0; r < numRoles; r++) {
            history.add(new HashMap<>());
        }
        Match match = getMatch();
        if (match == null) {
            return history;
        }
        List<List<GdlTerm>> moveHistory = match.getMoveHistory();
        if (moveHistory == null || moveHistory.isEmpty()) {
            return history;
        }
        for (List<GdlTerm> jointTerms : moveHistory) {
            if (jointTerms.size() != numRoles) {
                continue;
            }
            for (int r = 0; r < numRoles; r++) {
                if (r == myRoleIdx) {
                    continue;
                }
                Move move = sm.getMoveFromTerm(jointTerms.get(r));
                history.get(r).merge(move, 1.0, Double::sum);
            }
        }
        return history;
    }

    private int[] selectRegretMatchingIndices(
        ProteusNode node,
        int myRoleIdx,
        List<Map<Move, Double>> oppHistory
    ) {
        int numRoles = node.roleMoves.size();
        int[] chosen = new int[numRoles];
        ThreadLocalRandom rng = ThreadLocalRandom.current();

        for (int r = 0; r < numRoles; r++) {
            List<Move> moves = node.roleMoves.get(r);
            int m = moves.size();
            if (m == 1) {
                chosen[r] = 0;
                continue;
            }
            double[] sigma = computeRmPlusStrategy(node.posRegrets[r], m);
            Map<Move, Double> empHist = (r != myRoleIdx && r < oppHistory.size()) ? oppHistory.get(r) : null;
            if (empHist != null && !empHist.isEmpty()) {
                double histTotal = 0.0;
                double[] histProb = new double[m];
                for (int i = 0; i < m; i++) {
                    double cnt = empHist.getOrDefault(moves.get(i), 0.0);
                    histProb[i] = cnt;
                    histTotal += cnt;
                }
                if (histTotal > 0.0) {
                    double sumSq = 0.0;
                    for (int i = 0; i < m; i++) {
                        histProb[i] /= histTotal;
                        sumSq += histProb[i] * histProb[i];
                    }
                    double conc = m > 1 ? Math.max(0.0, (sumSq - (1.0 / m)) / (1.0 - (1.0 / m))) : 0.0;
                    double histWeight = (histTotal / (histTotal + 1.5)) * (0.20 + 0.75 * conc);
                    for (int i = 0; i < m; i++) {
                        sigma[i] = (1.0 - histWeight) * sigma[i] + histWeight * histProb[i];
                    }
                }
            }
            // Small uniform exploration floor so every action remains reachable.
            double explore = 0.04;
            for (int i = 0; i < m; i++) {
                sigma[i] = (1.0 - explore) * sigma[i] + explore / m;
                node.strategySums[r][i] += sigma[i];
            }
            chosen[r] = sampleDiscrete(sigma, rng);
        }
        return chosen;
    }

    private static double[] computeRmPlusStrategy(double[] posRegrets, int m) {
        double sum = sumArray(posRegrets);
        double[] sigma = new double[m];
        if (sum <= 1e-9) {
            double u = 1.0 / m;
            Arrays.fill(sigma, u);
        } else {
            for (int i = 0; i < m; i++) {
                sigma[i] = posRegrets[i] / sum;
            }
        }
        return sigma;
    }

    // =========================================================================
    // Slow-Prover Composite Alpha-Beta (Killer Moves + History Heuristic + TT)
    // =========================================================================

    private record TranspositionEntry(int depth, double value, int flag, Move bestMove) {}

    private Move runCompositeAlphaBeta(
        StateMachine sm,
        ProteusGameProfile profile,
        MachineState rootState,
        List<Role> roles,
        int myRoleIdx,
        List<Move> candidateMoves,
        OnlineSymbolicValueLearner learner,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        Map<MachineState, TranspositionEntry> tt = new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<MachineState, TranspositionEntry> eldest) {
                return size() > MAX_ALPHA_BETA_TT;
            }
        };
        Move[][] killers = new Move[MAX_KILLER_DEPTH][2];
        Map<Move, Double> historyHeuristic = new HashMap<>();

        List<Move> orderedMoves = new ArrayList<>(candidateMoves);
        Move bestMove = orderedMoves.get(0);
        int oppRoleIdx = 1 - myRoleIdx;
        Move oppNoop = sm.getLegalMoves(rootState, roles.get(oppRoleIdx)).get(0);

        for (int maxDepth = 2; maxDepth <= 10 && System.currentTimeMillis() < deadlineMs; maxDepth++) {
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
                double val = alphaBeta(
                    sm, profile, next, roles, myRoleIdx, maxDepth - 1, 1, alpha, beta,
                    tt, killers, historyHeuristic, learner, deadlineMs
                );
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
                    return iterBestMove;
                }
            }

            if (completed && iterBestMove != null) {
                bestMove = iterBestMove;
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
        ProteusGameProfile profile,
        MachineState state,
        List<Role> roles,
        int myRoleIdx,
        int depth,
        int ply,
        double alpha,
        double beta,
        Map<MachineState, TranspositionEntry> tt,
        Move[][] killers,
        Map<Move, Double> history,
        OnlineSymbolicValueLearner learner,
        long deadlineMs
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        if (System.currentTimeMillis() >= deadlineMs) {
            return Double.NaN;
        }
        Role myRole = roles.get(myRoleIdx);
        Role oppRole = roles.get(1 - myRoleIdx);

        if (sm.isTerminal(state)) {
            int gMy = sm.getGoal(state, myRole);
            int gOpp = sm.getGoal(state, oppRole);
            learner.observeTerminal(state, null, twoPlayerVec(myRoleIdx, gMy / 100.0, gOpp / 100.0));
            return gMy;
        }
        if (depth <= 0) {
            return evaluateComposite(sm, profile, state, roles, learner, true)[myRoleIdx] * 100.0;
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
        if (myMoves.size() > 1 && oppMoves.size() > 1) {
            return evaluateComposite(sm, profile, state, roles, learner, true)[myRoleIdx] * 100.0;
        }

        boolean maximizing = oppMoves.size() == 1;
        List<Move> activeMoves = maximizing ? new ArrayList<>(myMoves) : new ArrayList<>(oppMoves);
        Move passiveMove = maximizing ? oppMoves.get(0) : myMoves.get(0);

        Move ttMove = cached != null ? cached.bestMove : null;
        Move k0 = ply < MAX_KILLER_DEPTH ? killers[ply][0] : null;
        Move k1 = ply < MAX_KILLER_DEPTH ? killers[ply][1] : null;
        activeMoves.sort((a, b) -> Double.compare(
            orderScore(b, ttMove, k0, k1, history),
            orderScore(a, ttMove, k0, k1, history)
        ));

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
            double childVal = alphaBeta(
                sm, profile, next, roles, myRoleIdx, depth - 1, ply + 1, alpha, beta,
                tt, killers, history, learner, deadlineMs
            );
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
                if (ply < MAX_KILLER_DEPTH && !m.equals(killers[ply][0])) {
                    killers[ply][1] = killers[ply][0];
                    killers[ply][0] = m;
                }
                history.merge(m, (double) (depth * depth), Double::sum);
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

    private static double orderScore(Move m, Move ttMove, Move k0, Move k1, Map<Move, Double> history) {
        if (m.equals(ttMove)) {
            return 1e9;
        }
        if (m.equals(k0)) {
            return 1e7;
        }
        if (m.equals(k1)) {
            return 5e6;
        }
        return history.getOrDefault(m, 0.0);
    }

    private Move runOnePlyCompositeFallback(
        StateMachine sm,
        ProteusGameProfile profile,
        MachineState rootState,
        List<Role> roles,
        int myRoleIdx,
        List<Move> myMoves,
        OnlineSymbolicValueLearner learner,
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
                score = sm.getGoal(next, myRole) / 100.0;
            } else {
                score = evaluateComposite(sm, profile, next, roles, learner, true)[myRoleIdx];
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
    // Composite Leaf Evaluator
    // =========================================================================

    private double[] evaluateComposite(
        StateMachine sm,
        ProteusGameProfile profile,
        MachineState state,
        List<Role> roles,
        OnlineSymbolicValueLearner learner,
        boolean computeMobility
    ) {
        int numRoles = roles.size();
        double[] scores = new double[numRoles];

        int[] mobilities = null;
        int totalMob = 0;
        if (computeMobility) {
            mobilities = new int[numRoles];
            for (int r = 0; r < numRoles; r++) {
                try {
                    mobilities[r] = sm.getLegalMoves(state, roles.get(r)).size();
                } catch (MoveDefinitionException e) {
                    mobilities[r] = 1;
                }
                totalMob += mobilities[r];
            }
        }

        for (int r = 0; r < numRoles; r++) {
            double weightedSum = 0.0;
            double totalWeight = 0.0;

            double interGoal = memory.probeIntermediateGoal(sm, state, roles.get(r), r);
            if (interGoal >= 0.0) {
                weightedSum += 0.40 * interGoal;
                totalWeight += 0.40;
            }

            if (profile != null) {
                double staticGoal = profile.evaluateGoalCompletion(state, r);
                if (staticGoal >= 0.0) {
                    weightedSum += 0.35 * staticGoal;
                    totalWeight += 0.35;
                }
            }

            double learned = learner.predict(state, r);
            if (learned >= 0.0) {
                double r2 = Math.max(0.0, learner.getRSquared(r));
                double w = 0.15 + 0.35 * r2;
                weightedSum += w * learned;
                totalWeight += w;
            }

            if (mobilities != null && totalMob > 0) {
                double mobScore;
                if (numRoles == 2) {
                    mobScore = mobilities[r] / (double) totalMob;
                } else {
                    mobScore = Math.min(0.95, 0.20 + 0.75 * (mobilities[r] / (mobilities[r] + 5.0)));
                }
                weightedSum += 0.15 * mobScore;
                totalWeight += 0.15;
            }

            scores[r] = totalWeight > 0.0 ? Math.max(0.02, Math.min(0.98, weightedSum / totalWeight)) : 0.5;
        }
        return scores;
    }

    // =========================================================================
    // GRAVE + Implicit Minimax + Solver + LGRF + PPA Helpers
    // =========================================================================

    private ProteusNode promoteOrCreateRoot(StateMachine sm, MachineState rootState, int numRoles)
        throws MoveDefinitionException, GoalDefinitionException {
        ProteusNode promoted = memory.promoteOrResetRoot(rootState);
        if (promoted != null && !promoted.terminal) {
            return promoted;
        }
        return createNode(sm, rootState, numRoles, true);
    }

    private ProteusNode createNode(
        StateMachine sm,
        MachineState state,
        int numRoles,
        boolean allocateAmafNow
    ) throws MoveDefinitionException, GoalDefinitionException {
        List<Role> roles = sm.getRoles();
        if (sm.isTerminal(state)) {
            double[] goals = new double[numRoles];
            for (int r = 0; r < numRoles; r++) {
                goals[r] = sm.getGoal(state, roles.get(r)) / 100.0;
            }
            return new ProteusNode(state, true, goals, null, numRoles, false);
        }
        List<List<Move>> roleMoves = new ArrayList<>(numRoles);
        for (int r = 0; r < numRoles; r++) {
            roleMoves.add(sm.getLegalMoves(state, roles.get(r)));
        }
        return new ProteusNode(state, false, null, roleMoves, numRoles, allocateAmafNow);
    }

    private int[] selectGraveMinimaxMoveIndices(
        ProteusNode node,
        ProteusNode refNode,
        List<Map<Move, PpaStats>> ppa
    ) {
        int numRoles = node.roleMoves.size();
        int[] chosen = new int[numRoles];
        double logParent = Math.log(Math.max(1, node.visits));
        int activeRole = soleActiveRole(node);

        for (int r = 0; r < numRoles; r++) {
            List<Move> moves = node.roleMoves.get(r);
            int m = moves.size();
            if (m == 1) {
                chosen[r] = 0;
                continue;
            }
            int offset = ThreadLocalRandom.current().nextInt(m);
            int bestIdx = -1;
            double bestScore = Double.NEGATIVE_INFINITY;
            int fallbackIdx = offset;

            for (int k = 0; k < m; k++) {
                int i = (k + offset) % m;
                Move move = moves.get(i);

                ProteusNode child = null;
                if (activeRole == r && numRoles == 2) {
                    child = node.children.get(buildAlternatingJoint(node.roleMoves, r, i));
                    if (child != null && child.solved && child.solvedValues != null && child.solvedValues[r] <= 0.0) {
                        continue;
                    }
                }

                double n = node.moveVisits[r][i];
                double[] amaf = lookupAmaf(refNode, r, move);
                if (n == 0.0) {
                    double prior = amaf != null ? (amaf[1] / amaf[0]) : ppaMean(ppa.get(r), move);
                    double fpu = 1.0 + 0.25 * prior;
                    if (fpu > bestScore) {
                        bestScore = fpu;
                        bestIdx = i;
                    }
                    continue;
                }
                double q = node.moveRewardSums[r][i] / n;
                double est = blendGrave(q, n, amaf);
                if (child != null) {
                    double alphaMm = 1.5 / (4.0 + n);
                    est = (1.0 - alphaMm) * est + alphaMm * child.minimaxValues[r];
                }
                double score = est + UCB_C * Math.sqrt(logParent / n);
                if (score > bestScore) {
                    bestScore = score;
                    bestIdx = i;
                }
            }
            chosen[r] = bestIdx >= 0 ? bestIdx : fallbackIdx;
        }
        return chosen;
    }

    private void backpropagateProteus(
        List<ProteusNode> nodePath,
        List<int[]> moveIdxPath,
        List<List<Move>> actionPath,
        List<List<Move>> rolloutActions,
        double[] rewards,
        int numRoles
    ) {
        for (int i = nodePath.size() - 1; i >= 0; i--) {
            ProteusNode n = nodePath.get(i);
            n.visits++;
            for (int r = 0; r < numRoles; r++) {
                n.rewardSums[r] += rewards[r];
            }
            if (n.visits >= ProteusMatchMemory.GRAVE_REF) {
                n.ensureAmafAllocated(numRoles);
            }
            if (i < moveIdxPath.size()) {
                int[] chosen = moveIdxPath.get(i);
                for (int r = 0; r < numRoles; r++) {
                    int mIdx = chosen[r];
                    n.moveVisits[r][mIdx] += 1.0;
                    n.moveRewardSums[r][mIdx] += rewards[r];
                }
            }

            // Update lazy GRAVE AMAF tables with suffix of tree + playout moves.
            if (n.amafByRole != null) {
                for (int j = i; j < actionPath.size(); j++) {
                    List<Move> jm = actionPath.get(j);
                    for (int r = 0; r < numRoles; r++) {
                        n.recordAmaf(r, jm.get(r), rewards[r]);
                    }
                }
                for (List<Move> jm : rolloutActions) {
                    for (int r = 0; r < numRoles; r++) {
                        n.recordAmaf(r, jm.get(r), rewards[r]);
                    }
                }
            }

            // Simultaneous node Regret-Matching+ update from empirical arm Q values.
            if (n.isSimultaneous()) {
                for (int r = 0; r < numRoles; r++) {
                    int m = n.roleMoves.get(r).size();
                    if (m <= 1) {
                        continue;
                    }
                    double[] sigma = computeRmPlusStrategy(n.posRegrets[r], m);
                    double expectedQ = 0.0;
                    for (int a = 0; a < m; a++) {
                        double va = n.moveVisits[r][a];
                        double qa = va > 0.0 ? (n.moveRewardSums[r][a] / va) : 0.5;
                        expectedQ += sigma[a] * qa;
                    }
                    for (int a = 0; a < m; a++) {
                        double va = n.moveVisits[r][a];
                        double qa = va > 0.0 ? (n.moveRewardSums[r][a] / va) : 0.5;
                        n.posRegrets[r][a] = Math.max(0.0, n.posRegrets[r][a] + (qa - expectedQ));
                    }
                }
            }

            // Implicit Minimax & Exact MCTS-Solver propagation for strictly alternating 2-player nodes.
            if (numRoles == 2 && !n.terminal && n.children != null && !n.children.isEmpty()) {
                int activeRole = soleActiveRole(n);
                if (activeRole >= 0) {
                    int passiveRole = 1 - activeRole;
                    double bestActiveMm = Double.NEGATIVE_INFINITY;
                    double bestPassiveMm = 0.5;

                    int totalMoves = n.roleMoves.get(activeRole).size();
                    boolean allSolved = (n.children.size() == totalMoves);
                    double bestSolvedVal = -1.0;
                    double[] bestSolvedVec = null;

                    for (ProteusNode child : n.children.values()) {
                        if (child.minimaxValues[activeRole] > bestActiveMm) {
                            bestActiveMm = child.minimaxValues[activeRole];
                            bestPassiveMm = child.minimaxValues[passiveRole];
                        }
                        if (!n.solved) {
                            if (!child.solved || child.solvedValues == null) {
                                allSolved = false;
                                continue;
                            }
                            double v = child.solvedValues[activeRole];
                            if (v >= 1.0) {
                                n.solved = true;
                                n.solvedValues = child.solvedValues;
                            } else if (v > bestSolvedVal) {
                                bestSolvedVal = v;
                                bestSolvedVec = child.solvedValues;
                            }
                        }
                    }

                    if (bestActiveMm > Double.NEGATIVE_INFINITY) {
                        if (n.children.size() >= totalMoves) {
                            n.minimaxValues[activeRole] = bestActiveMm;
                            n.minimaxValues[passiveRole] = bestPassiveMm;
                        } else {
                            double expandedFrac = n.children.size() / (double) Math.max(1, totalMoves);
                            double effActive = expandedFrac * Math.max(bestActiveMm, n.priorHeuristic[activeRole])
                                + (1.0 - expandedFrac) * n.priorHeuristic[activeRole];
                            double effPassive = expandedFrac * Math.min(bestPassiveMm, n.priorHeuristic[passiveRole])
                                + (1.0 - expandedFrac) * n.priorHeuristic[passiveRole];
                            n.minimaxValues[activeRole] = effActive;
                            n.minimaxValues[passiveRole] = effPassive;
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

    private record MultiRolloutResult(double[] rewards, boolean reachedTerminal, MachineState finalState) {}

    private MultiRolloutResult runTwoPlayerLgrfPpaPlayout(
        StateMachine sm,
        ProteusGameProfile profile,
        MachineState startState,
        List<Role> roles,
        int myRoleIdx,
        List<Map<Move, PpaStats>> ppa,
        List<Map<Move, Move>> lgrf,
        OnlineSymbolicValueLearner learner,
        Move initialPrevOppMove,
        boolean allowEpt,
        long deadlineMs,
        List<List<Move>> playedJointMoves
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        int numRoles = roles.size();
        MachineState curr = startState;
        int depth = 0;
        Move lastNonNoop = initialPrevOppMove;

        while (!sm.isTerminal(curr) && depth < MAX_ROLLOUT_DEPTH) {
            if (System.currentTimeMillis() >= deadlineMs) {
                break;
            }
            if (allowEpt && depth >= EPT_FIXED_DEPTH) {
                double[] ept = evaluateComposite(sm, profile, curr, roles, learner, false);
                return new MultiRolloutResult(ept, false, curr);
            }
            List<Move> joint = new ArrayList<>(numRoles);
            Move nextLastNonNoop = lastNonNoop;
            boolean deadEnd = false;
            for (int r = 0; r < numRoles; r++) {
                List<Move> legals;
                try {
                    legals = sm.getLegalMoves(curr, roles.get(r));
                } catch (MoveDefinitionException e) {
                    deadEnd = true;
                    break;
                }
                if (legals.isEmpty()) {
                    deadEnd = true;
                    break;
                }
                Move chosen;
                if (legals.size() == 1) {
                    chosen = legals.get(0);
                } else {
                    chosen = pickLgrfOrPpaMove(legals, lastNonNoop, lgrf.get(r), ppa.get(r));
                    nextLastNonNoop = chosen;
                }
                joint.add(chosen);
            }
            if (deadEnd) {
                break;
            }
            playedJointMoves.add(joint);
            curr = sm.getNextState(curr, joint);
            lastNonNoop = nextLastNonNoop;
            depth++;
        }

        if (sm.isTerminal(curr)) {
            double[] rewards = new double[numRoles];
            for (int r = 0; r < numRoles; r++) {
                rewards[r] = sm.getGoal(curr, roles.get(r)) / 100.0;
            }
            return new MultiRolloutResult(rewards, true, curr);
        }
        return new MultiRolloutResult(evaluateComposite(sm, profile, curr, roles, learner, false), false, curr);
    }

    private MultiRolloutResult runMultiPlayerLgrfPpaPlayout(
        StateMachine sm,
        ProteusGameProfile profile,
        MachineState startState,
        List<Role> roles,
        List<Map<Move, PpaStats>> ppa,
        List<Map<Move, Move>> lgrf,
        OnlineSymbolicValueLearner learner,
        boolean allowEpt,
        long deadlineMs,
        List<List<Move>> playedJointMoves
    ) throws MoveDefinitionException, TransitionDefinitionException, GoalDefinitionException {
        int numRoles = roles.size();
        MachineState curr = startState;
        int depth = 0;
        Move lastMove = null;

        while (!sm.isTerminal(curr) && depth < MAX_ROLLOUT_DEPTH) {
            if (System.currentTimeMillis() >= deadlineMs) {
                break;
            }
            if (allowEpt && depth >= EPT_FIXED_DEPTH) {
                return new MultiRolloutResult(evaluateComposite(sm, profile, curr, roles, learner, false), false, curr);
            }
            List<Move> joint = new ArrayList<>(numRoles);
            boolean deadEnd = false;
            for (int r = 0; r < numRoles; r++) {
                List<Move> legals;
                try {
                    legals = sm.getLegalMoves(curr, roles.get(r));
                } catch (MoveDefinitionException e) {
                    deadEnd = true;
                    break;
                }
                if (legals.isEmpty()) {
                    deadEnd = true;
                    break;
                }
                Move chosen = legals.size() == 1
                    ? legals.get(0)
                    : pickLgrfOrPpaMove(legals, lastMove, lgrf.get(r), ppa.get(r));
                joint.add(chosen);
                if (legals.size() > 1) {
                    lastMove = chosen;
                }
            }
            if (deadEnd) {
                break;
            }
            playedJointMoves.add(joint);
            curr = sm.getNextState(curr, joint);
            depth++;
        }

        if (sm.isTerminal(curr)) {
            double[] rewards = new double[numRoles];
            for (int r = 0; r < numRoles; r++) {
                rewards[r] = sm.getGoal(curr, roles.get(r)) / 100.0;
            }
            return new MultiRolloutResult(rewards, true, curr);
        }
        return new MultiRolloutResult(evaluateComposite(sm, profile, curr, roles, learner, false), false, curr);
    }

    private static Move pickLgrfOrPpaMove(
        List<Move> legals,
        Move prevOppMove,
        Map<Move, Move> lgrf,
        Map<Move, PpaStats> ppa
    ) {
        if (prevOppMove != null && ThreadLocalRandom.current().nextDouble() < LGRF_PROB) {
            Move reply = lgrf.get(prevOppMove);
            if (reply != null && legals.contains(reply)) {
                PpaStats rs = ppa.get(reply);
                if (rs == null || rs.smoothedMean() >= 0.50) {
                    return reply;
                }
            }
        }
        return pickPpaSoftmaxMove(legals, ppa);
    }

    private static Move pickPpaSoftmaxMove(List<Move> legals, Map<Move, PpaStats> ppa) {
        int size = legals.size();
        if (size == 1) {
            return legals.get(0);
        }
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        if (ppa.isEmpty()) {
            return legals.get(rng.nextInt(size));
        }
        // 75% greedy empirical-Bayes smoothedMean over full legal set (with random tie-break offset).
        if (rng.nextDouble() < 0.75) {
            int offset = rng.nextInt(size);
            Move best = legals.get(offset);
            double bestMean = Double.NEGATIVE_INFINITY;
            for (int k = 0; k < size; k++) {
                Move m = legals.get((k + offset) % size);
                PpaStats s = ppa.get(m);
                double mean = s != null ? s.smoothedMean() : 0.5;
                if (mean > bestMean) {
                    bestMean = mean;
                    best = m;
                }
            }
            return best;
        }
        // 25% sharp Boltzmann exploration over up to 12 legal moves.
        int sampleCount = Math.min(12, size);
        Move[] cands = new Move[sampleCount];
        double[] exps = new double[sampleCount];
        double maxLog = Double.NEGATIVE_INFINITY;
        int offset = rng.nextInt(size);
        int stride = Math.max(1, size / sampleCount);
        for (int i = 0; i < sampleCount; i++) {
            Move m = sampleCount == size ? legals.get(i) : legals.get((offset + i * stride) % size);
            cands[i] = m;
            PpaStats s = ppa.get(m);
            double w = s != null ? 6.0 * (s.smoothedMean() - 0.5) : 0.0;
            exps[i] = w;
            if (w > maxLog) {
                maxLog = w;
            }
        }
        double sum = 0.0;
        for (int i = 0; i < sampleCount; i++) {
            exps[i] = Math.exp(exps[i] - maxLog);
            sum += exps[i];
        }
        double pick = rng.nextDouble() * sum;
        double acc = 0.0;
        for (int i = 0; i < sampleCount; i++) {
            acc += exps[i];
            if (pick <= acc) {
                return cands[i];
            }
        }
        return cands[sampleCount - 1];
    }

    private static void updateLgrfFromPlayout(
        List<Map<Move, Move>> lgrf,
        List<List<Move>> treeActions,
        List<List<Move>> rolloutActions,
        double[] rewards
    ) {
        int numRoles = lgrf.size();
        if (numRoles < 2) {
            return;
        }
        Move prevMove = null;
        int prevRole = -1;
        for (List<Move> jm : treeActions) {
            prevMove = updateLgrfStep(lgrf, jm, rewards, prevMove, prevRole);
            prevRole = lastActiveRoleInJoint(jm);
        }
        for (List<Move> jm : rolloutActions) {
            prevMove = updateLgrfStep(lgrf, jm, rewards, prevMove, prevRole);
            prevRole = lastActiveRoleInJoint(jm);
        }
    }

    private static Move updateLgrfStep(
        List<Map<Move, Move>> lgrf,
        List<Move> joint,
        double[] rewards,
        Move prevMove,
        int prevRole
    ) {
        int active = lastActiveRoleInJoint(joint);
        if (active < 0) {
            return prevMove;
        }
        Move move = joint.get(active);
        if (prevMove != null && prevRole >= 0 && prevRole != active) {
            Map<Move, Move> table = lgrf.get(active);
            double r = rewards[active];
            if (r > 0.55) {
                if (table.size() < ProteusMatchMemory.MAX_LGRF_ENTRIES_PER_ROLE || table.containsKey(prevMove)) {
                    table.put(prevMove, move);
                }
            } else if (r < 0.45 && move.equals(table.get(prevMove))) {
                table.remove(prevMove);
            }
        }
        return move;
    }

    private static int lastActiveRoleInJoint(List<Move> joint) {
        int found = -1;
        for (int r = 0; r < joint.size(); r++) {
            String s = joint.get(r).toString();
            if (!"noop".equalsIgnoreCase(s)) {
                found = r;
            }
        }
        return found;
    }

    private static Move findLastNonNoop(List<List<Move>> actionPath, int oppRoleIdx) {
        for (int i = actionPath.size() - 1; i >= 0; i--) {
            Move m = actionPath.get(i).get(oppRoleIdx);
            if (!"noop".equalsIgnoreCase(m.toString())) {
                return m;
            }
        }
        return null;
    }

    private static void updatePpaMean(Map<Move, PpaStats> table, List<Move> moves, double reward) {
        double deltaW = PPA_ALPHA * (reward - 0.5);
        for (Move m : moves) {
            PpaStats stats = getOrCreatePpa(table, m);
            if (stats == null) {
                continue;
            }
            stats.visits += 1.0;
            stats.totalReward += reward;
            stats.weight = Math.max(-PPA_WEIGHT_CLAMP, Math.min(PPA_WEIGHT_CLAMP, stats.weight + deltaW));
        }
    }

    private static void updateMultiRolePpa(
        List<Map<Move, PpaStats>> ppa,
        List<List<Move>> actionPath,
        List<List<Move>> rolloutActions,
        double[] rewards
    ) {
        int numRoles = ppa.size();
        for (List<Move> jm : actionPath) {
            for (int r = 0; r < numRoles; r++) {
                updateSinglePpa(ppa.get(r), jm.get(r), rewards[r]);
            }
        }
        for (List<Move> jm : rolloutActions) {
            for (int r = 0; r < numRoles; r++) {
                updateSinglePpa(ppa.get(r), jm.get(r), rewards[r]);
            }
        }
    }

    private static void updateSinglePpa(Map<Move, PpaStats> table, Move move, double reward) {
        PpaStats stats = getOrCreatePpa(table, move);
        if (stats == null) {
            return;
        }
        stats.visits += 1.0;
        stats.totalReward += reward;
        double deltaW = PPA_ALPHA * (reward - 0.5);
        stats.weight = Math.max(-PPA_WEIGHT_CLAMP, Math.min(PPA_WEIGHT_CLAMP, stats.weight + deltaW));
    }

    private static PpaStats getOrCreatePpa(Map<Move, PpaStats> table, Move move) {
        PpaStats stats = table.get(move);
        if (stats == null) {
            if (table.size() >= ProteusMatchMemory.MAX_PPA_ENTRIES_PER_ROLE) {
                return null;
            }
            stats = new PpaStats();
            table.put(move, stats);
        }
        return stats;
    }

    private static double ppaMean(Map<Move, PpaStats> table, Move move) {
        PpaStats s = table.get(move);
        return s != null ? s.mean() : 0.5;
    }

    private static double[] lookupAmaf(ProteusNode refNode, int roleIdx, Move move) {
        if (refNode == null || refNode.amafByRole == null) {
            return null;
        }
        double[] stats = refNode.amafByRole[roleIdx].get(move);
        return (stats != null && stats[0] > 0.0) ? stats : null;
    }

    private static double blendGrave(double q, double n, double[] amaf) {
        if (amaf == null || amaf[0] <= 0.0) {
            return q;
        }
        double nAmaf = amaf[0];
        double qAmaf = amaf[1] / nAmaf;
        double beta = nAmaf / (n + nAmaf + GRAVE_BIAS * n * nAmaf);
        return (1.0 - beta) * q + beta * qAmaf;
    }

    private int pickBestRootMoveIndex(ProteusNode root, int myRoleIdx, boolean[] allowedMask) {
        if (root.roleMoves == null) {
            return -1;
        }
        List<Move> moves = root.roleMoves.get(myRoleIdx);
        int bestIdx = -1;
        double bestValue = Double.NEGATIVE_INFINITY;
        double bestVisits = -1.0;

        for (int i = 0; i < moves.size(); i++) {
            if (allowedMask != null && !allowedMask[i]) {
                continue;
            }
            double visits = root.moveVisits[myRoleIdx][i];
            if (visits <= 0.0) {
                continue;
            }
            double v = root.moveRewardSums[myRoleIdx][i] / visits;
            if (v > bestValue || (Math.abs(v - bestValue) < 1e-6 && visits > bestVisits)) {
                bestValue = v;
                bestVisits = visits;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    // =========================================================================
    // Generic Helpers
    // =========================================================================

    private static int soleActiveRole(ProteusNode node) {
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

    private static double[] twoPlayerVec(int myRoleIdx, double myVal, double oppVal) {
        return myRoleIdx == 0 ? new double[] { myVal, oppVal } : new double[] { oppVal, myVal };
    }

    private static double sumArray(double[] arr) {
        double sum = 0.0;
        for (double v : arr) {
            sum += v;
        }
        return sum;
    }

    private static int sampleDiscrete(double[] probs, ThreadLocalRandom rng) {
        double sum = sumArray(probs);
        double pick = rng.nextDouble() * sum;
        double acc = 0.0;
        for (int i = 0; i < probs.length; i++) {
            acc += probs[i];
            if (pick <= acc) {
                return i;
            }
        }
        return probs.length - 1;
    }

    private static int countNodes(ProteusNode root) {
        if (root == null) {
            return 0;
        }
        int count = 0;
        Queue<ProteusNode> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty() && count <= MAX_MCTS_NODES) {
            ProteusNode n = q.poll();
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
