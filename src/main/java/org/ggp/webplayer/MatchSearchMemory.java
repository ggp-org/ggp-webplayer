package org.ggp.webplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;

/**
 * Best-effort, bounded in-memory search memory carried across consecutive turns of a match
 * on the same warm App Engine instance. Datastore remains the source of truth; a cache miss
 * (cold start or instance switch) simply starts a fresh search with zero correctness impact.
 */
final class MatchSearchMemory {
    static final int MAX_MAST_ENTRIES_PER_ROLE = 512;

    /**
     * Exponentially-decayed MAST (Move-Average Sampling Technique) statistics for one role.
     */
    static final class MastStats {
        double visits;
        double totalReward; // sum of normalized [0, 1] rewards

        double mean() {
            return visits > 0.0 ? (totalReward / visits) : 0.5;
        }
    }

    /**
     * Decoupled UCT / MCTS-Solver tree node.
     * Supports single-player, 2-player alternating, simultaneous, and N-player games uniformly.
     */
    static final class MctsNode {
        final MachineState state;
        final boolean terminal;
        final double[] terminalGoals; // normalized [0, 1], null if non-terminal
        final List<List<Move>> roleMoves; // legal moves per role index, null if terminal
        final double[][] moveVisits;
        final double[][] moveRewardSums;
        final double[][] moveRewardSqSums; // for single-player variance term
        final Map<List<Move>, MctsNode> children;

        int visits;
        double[] rewardSums; // normalized [0, 1] per role
        boolean solved;
        double[] solvedValues; // exact normalized [0, 1] values when solved

        MctsNode(MachineState state, boolean terminal, double[] terminalGoals, List<List<Move>> roleMoves, int numRoles) {
            this.state = state;
            this.terminal = terminal;
            this.terminalGoals = terminalGoals;
            this.roleMoves = roleMoves;
            this.rewardSums = new double[numRoles];
            if (terminal) {
                this.moveVisits = null;
                this.moveRewardSums = null;
                this.moveRewardSqSums = null;
                this.children = null;
                this.solved = true;
                this.solvedValues = terminalGoals;
            } else {
                this.moveVisits = new double[numRoles][];
                this.moveRewardSums = new double[numRoles][];
                this.moveRewardSqSums = new double[numRoles][];
                for (int r = 0; r < numRoles; r++) {
                    int m = roleMoves.get(r).size();
                    this.moveVisits[r] = new double[m];
                    this.moveRewardSums[r] = new double[m];
                    this.moveRewardSqSums[r] = new double[m];
                }
                this.children = new HashMap<>();
                this.solved = false;
                this.solvedValues = null;
            }
        }
    }

    /**
     * Best known action sequence for single-player puzzles starting from {@code startState}.
     */
    static final class PlannedPath {
        final MachineState startState;
        final List<Move> moves;
        final int terminalGoal;

        PlannedPath(MachineState startState, List<Move> moves, int terminalGoal) {
            this.startState = startState;
            this.moves = List.copyOf(moves);
            this.terminalGoal = terminalGoal;
        }
    }

    private MctsNode cachedRoot;
    private List<Map<Move, MastStats>> mastByRole;
    private PlannedPath plannedPath;
    private boolean intermediateGoalsChecked;
    private boolean intermediateGoalsSupported = true;

    synchronized MctsNode promoteOrResetRoot(MachineState currentState) {
        if (cachedRoot == null) {
            return null;
        }
        // Check depth 0 (same state), depth 1 (after 1 turn), depth 2 (after our move + opponent move).
        if (cachedRoot.state.equals(currentState)) {
            return cachedRoot;
        }
        if (cachedRoot.children != null) {
            for (MctsNode child : cachedRoot.children.values()) {
                if (child.state.equals(currentState)) {
                    cachedRoot = child;
                    return child;
                }
                if (child.children != null) {
                    for (MctsNode grandChild : child.children.values()) {
                        if (grandChild.state.equals(currentState)) {
                            cachedRoot = grandChild;
                            return grandChild;
                        }
                    }
                }
            }
        }
        cachedRoot = null;
        return null;
    }

    synchronized void saveRoot(MctsNode root) {
        this.cachedRoot = root;
    }

    synchronized List<Map<Move, MastStats>> getOrInitDecayedMast(int numRoles) {
        if (mastByRole == null || mastByRole.size() != numRoles) {
            mastByRole = new ArrayList<>(numRoles);
            for (int r = 0; r < numRoles; r++) {
                mastByRole.add(new HashMap<>());
            }
            return mastByRole;
        }
        // Decay prior-turn MAST weights so fresh rollouts adapt quickly while keeping signal.
        for (Map<Move, MastStats> table : mastByRole) {
            table.values().removeIf(stats -> {
                stats.visits *= 0.5;
                stats.totalReward *= 0.5;
                return stats.visits < 0.25;
            });
        }
        return mastByRole;
    }

    synchronized PlannedPath getPlannedPath() {
        return plannedPath;
    }

    synchronized void setPlannedPath(PlannedPath plannedPath) {
        this.plannedPath = plannedPath;
    }

    synchronized boolean isIntermediateGoalsSupported() {
        return !intermediateGoalsChecked || intermediateGoalsSupported;
    }

    synchronized void recordIntermediateGoalSupport(boolean supported) {
        this.intermediateGoalsChecked = true;
        this.intermediateGoalsSupported = supported;
    }

    /**
     * Bounded LRU cache of per-match search memory keyed by {@code host::matchId}.
     */
    static final class Cache {
        private final int maxMatches;
        private final Map<String, MatchSearchMemory> lru;

        Cache(int maxMatches) {
            this.maxMatches = maxMatches;
            this.lru = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, MatchSearchMemory> eldest) {
                    return size() > Cache.this.maxMatches;
                }
            });
        }

        MatchSearchMemory getOrCreate(String storeKey) {
            if (storeKey == null || storeKey.isBlank()) {
                return new MatchSearchMemory();
            }
            synchronized (lru) {
                return lru.computeIfAbsent(storeKey, k -> new MatchSearchMemory());
            }
        }

        void remove(String storeKey) {
            if (storeKey != null && !storeKey.isBlank()) {
                lru.remove(storeKey);
            }
        }

        void clear() {
            synchronized (lru) {
                lru.clear();
            }
        }

        int size() {
            return lru.size();
        }
    }
}
