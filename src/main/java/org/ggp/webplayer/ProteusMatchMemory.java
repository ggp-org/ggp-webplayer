package org.ggp.webplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.ggp.base.util.gdl.grammar.GdlConstant;
import org.ggp.base.util.gdl.grammar.GdlFunction;
import org.ggp.base.util.gdl.grammar.GdlSentence;
import org.ggp.base.util.gdl.grammar.GdlTerm;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.StateMachine;
import org.ggp.base.util.statemachine.exceptions.GoalDefinitionException;

/**
 * Isolated, bounded per-match search memory for {@link ProteusGamer}.
 * <p>
 * Holds warm MCTS/GRAVE subtrees, exponentially decayed PPA/MAST weights, LGRF reply tables,
 * an {@link OnlineSymbolicValueLearner}, a constant-0 intermediate-goal suppressor, and
 * single-player planned trajectories. Datastore remains canonical on cold starts.
 */
final class ProteusMatchMemory {
    static final int GRAVE_REF = 15;
    static final int MAX_PPA_ENTRIES_PER_ROLE = 256;
    static final int MAX_LGRF_ENTRIES_PER_ROLE = 256;
    static final int MAX_GROUND_FEATURES = 512;
    static final int MAX_QUANT_FEATURES = 192;

    // =========================================================================
    // PPA / MAST & LGRF Playout Policy Stats
    // =========================================================================

    static final class PpaStats {
        double visits;
        double totalReward;
        double weight; // softmax log-weight adapted by PPA

        double mean() {
            return visits > 0.0 ? (totalReward / visits) : 0.5;
        }

        double smoothedMean() {
            return (totalReward + 1.0) / (visits + 2.0);
        }
    }

    // =========================================================================
    // Tree Node (Memory-Bounded GRAVE + Implicit Minimax + Solver + RM+)
    // =========================================================================

    static final class ProteusNode {
        final MachineState state;
        final boolean terminal;
        final double[] terminalGoals; // normalized [0, 1]
        final List<List<Move>> roleMoves;
        final double[][] moveVisits;
        final double[][] moveRewardSums;
        final double[][] moveRewardSqSums;
        final Map<List<Move>, ProteusNode> children;

        int visits;
        double[] rewardSums;
        final double[] priorHeuristic;
        double[] minimaxValues; // per-role implicit minimax heuristic backup in [0, 1]
        boolean solved;
        double[] solvedValues;

        // Lazy GRAVE AMAF tables: allocated only on root or once visits >= GRAVE_REF.
        Map<Move, double[]>[] amafByRole;
        // Simultaneous-node Regret-Matching+ tables: allocated only when >= 2 roles have > 1 move.
        double[][] posRegrets;
        double[][] strategySums;

        @SuppressWarnings("unchecked")
        ProteusNode(
            MachineState state,
            boolean terminal,
            double[] terminalGoals,
            List<List<Move>> roleMoves,
            int numRoles,
            boolean allocateAmafNow
        ) {
            this.state = state;
            this.terminal = terminal;
            this.terminalGoals = terminalGoals;
            this.roleMoves = roleMoves;
            this.rewardSums = new double[numRoles];
            this.priorHeuristic = new double[numRoles];
            this.minimaxValues = new double[numRoles];
            if (terminal) {
                this.moveVisits = null;
                this.moveRewardSums = null;
                this.moveRewardSqSums = null;
                this.children = null;
                this.solved = true;
                this.solvedValues = terminalGoals;
                System.arraycopy(terminalGoals, 0, this.priorHeuristic, 0, numRoles);
                System.arraycopy(terminalGoals, 0, this.minimaxValues, 0, numRoles);
            } else {
                this.moveVisits = new double[numRoles][];
                this.moveRewardSums = new double[numRoles][];
                this.moveRewardSqSums = new double[numRoles][];
                int activeRoles = 0;
                for (int r = 0; r < numRoles; r++) {
                    int m = roleMoves.get(r).size();
                    this.moveVisits[r] = new double[m];
                    this.moveRewardSums[r] = new double[m];
                    this.moveRewardSqSums[r] = new double[m];
                    this.priorHeuristic[r] = 0.5;
                    this.minimaxValues[r] = 0.5;
                    if (m > 1) {
                        activeRoles++;
                    }
                }
                this.children = new HashMap<>();
                if (allocateAmafNow) {
                    this.amafByRole = createAmafTables(numRoles);
                }
                if (activeRoles >= 2) {
                    this.posRegrets = new double[numRoles][];
                    this.strategySums = new double[numRoles][];
                    for (int r = 0; r < numRoles; r++) {
                        int m = roleMoves.get(r).size();
                        this.posRegrets[r] = new double[m];
                        this.strategySums[r] = new double[m];
                    }
                }
            }
        }

        void setInitialHeuristic(double[] h) {
            System.arraycopy(h, 0, this.priorHeuristic, 0, h.length);
            System.arraycopy(h, 0, this.minimaxValues, 0, h.length);
        }

        boolean isSimultaneous() {
            return posRegrets != null;
        }

        void ensureAmafAllocated(int numRoles) {
            if (amafByRole == null && !terminal) {
                amafByRole = createAmafTables(numRoles);
            }
        }

        void recordAmaf(int roleIdx, Move move, double reward) {
            if (amafByRole == null) {
                return;
            }
            Map<Move, double[]> table = amafByRole[roleIdx];
            double[] stats = table.get(move);
            if (stats == null) {
                if (table.size() >= MAX_PPA_ENTRIES_PER_ROLE) {
                    return;
                }
                stats = new double[2]; // [visits, rewardSum]
                table.put(move, stats);
            }
            stats[0] += 1.0;
            stats[1] += reward;
        }

        @SuppressWarnings("unchecked")
        private static Map<Move, double[]>[] createAmafTables(int numRoles) {
            Map<Move, double[]>[] tables = new Map[numRoles];
            for (int r = 0; r < numRoles; r++) {
                tables[r] = new HashMap<>();
            }
            return tables;
        }
    }

    // =========================================================================
    // Single-Player Planned Path
    // =========================================================================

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

    // =========================================================================
    // Dead / Constant-0 Intermediate Goal Suppressor
    // =========================================================================

    private static final class GoalProbeState {
        private static final int MAX_PROBE_STATES = 5;
        int status; // 0 = probing, 1 = informative, -1 = uninformative
        Integer firstValue;
        final Set<MachineState> probedStates = new HashSet<>();
    }

    // =========================================================================
    // Self-Supervised Online Symbolic Value Thermometer
    // =========================================================================

    static final class OnlineSymbolicValueLearner {
        private static final double BETA_PRIOR_STRENGTH = 4.0;
        private static final double EMA_ALPHA = 0.15;
        private static final int MAX_COUNT_FEATURES = 256;
        private static final int MAX_NUMERIC_FEATURES = 128;

        private static final class GroundStat {
            double count;
            double[] rewardSums;

            GroundStat(int numRoles) {
                this.rewardSums = new double[numRoles];
            }
        }

        private static final class WelfordCorr {
            double n;
            double meanX;
            double m2X;
            double[] meanY;
            double[] m2Y;
            double[] covXY;

            WelfordCorr(int numRoles) {
                this.meanY = new double[numRoles];
                this.m2Y = new double[numRoles];
                this.covXY = new double[numRoles];
            }

            void update(double x, double[] y, double weight) {
                double oldN = n;
                n += weight;
                double dx = x - meanX;
                double r = weight / n;
                meanX += dx * r;
                m2X += oldN * dx * dx * r;

                for (int i = 0; i < y.length; i++) {
                    double dy = y[i] - meanY[i];
                    meanY[i] += dy * r;
                    m2Y[i] += oldN * dy * dy * r;
                    covXY[i] += oldN * dx * dy * r;
                }
            }

            double correlation(int roleIdx) {
                if (n < 6.0 || m2X < 1e-6 || m2Y[roleIdx] < 1e-6) {
                    return 0.0;
                }
                return covXY[roleIdx] / Math.sqrt(m2X * m2Y[roleIdx]);
            }

            double predict(double x, int roleIdx) {
                double pred = meanY[roleIdx] + (covXY[roleIdx] / m2X) * (x - meanX);
                return Math.max(0.0, Math.min(1.0, pred));
            }
        }

        private record ExtractedFeatures(
            Set<GdlSentence> groundFluents,
            Map<String, Double> countAndCoordFeatures,
            Map<String, Double> numericFeatures
        ) {}

        private final int numRoles;
        private final Set<String> roleNames;
        private int samples;
        private int nonTerminalCalibSamples;
        private final double[] rewardMean;
        private final double[] rewardM2;
        private final double[] nonTermRewardMean;
        private final double[] nonTermRewardM2;
        private final double[] emaMse;
        private final boolean[] mseInitialized;
        private final Map<GdlSentence, GroundStat> groundStats = new HashMap<>();
        private final Map<String, WelfordCorr> countCoordStats = new HashMap<>();
        private final Map<String, WelfordCorr> numericStats = new HashMap<>();

        OnlineSymbolicValueLearner(int numRoles) {
            this(numRoles, Set.of());
        }

        OnlineSymbolicValueLearner(int numRoles, Set<String> roleNames) {
            this.numRoles = numRoles;
            this.roleNames = roleNames == null ? Set.of() : Set.copyOf(roleNames);
            this.rewardMean = new double[numRoles];
            this.rewardM2 = new double[numRoles];
            this.nonTermRewardMean = new double[numRoles];
            this.nonTermRewardM2 = new double[numRoles];
            this.emaMse = new double[numRoles];
            this.mseInitialized = new boolean[numRoles];
        }

        int getNumRoles() {
            return numRoles;
        }

        int getSamples() {
            return samples;
        }

        double getRewardVariance(int roleIdx) {
            return samples > 1 ? rewardM2[roleIdx] / (samples - 1) : 0.0;
        }

        double getNonTerminalRewardVariance(int roleIdx) {
            return nonTerminalCalibSamples > 1 ? nonTermRewardM2[roleIdx] / (nonTerminalCalibSamples - 1) : 0.0;
        }

        double getRSquared(int roleIdx) {
            double var = getNonTerminalRewardVariance(roleIdx);
            if (!mseInitialized[roleIdx] || var <= 0.02) {
                return 0.0;
            }
            return 1.0 - (emaMse[roleIdx] / var);
        }

        boolean isConfident(int roleIdx) {
            if (roleIdx < 0 || roleIdx >= numRoles || nonTerminalCalibSamples < 24) {
                return false;
            }
            double var = getNonTerminalRewardVariance(roleIdx);
            return var > 0.02 && mseInitialized[roleIdx] && (1.0 - emaMse[roleIdx] / var) >= 0.30;
        }

        boolean isAnyConfident() {
            for (int r = 0; r < numRoles; r++) {
                if (isConfident(r)) {
                    return true;
                }
            }
            return false;
        }

        double predict(MachineState state, int roleIdx) {
            if (samples < 6 || roleIdx < 0 || roleIdx >= numRoles) {
                return -1.0;
            }
            ExtractedFeatures ef = extractFeatures(state.getContents(), roleNames);
            return predictFromExtracted(ef, roleIdx);
        }

        private double predictFromExtracted(ExtractedFeatures ef, int roleIdx) {
            double baseMean = rewardMean[roleIdx];
            double weightedSum = 0.0;
            double totalWeight = 0.0;

            // Family 1: Empirical-Bayes shrunk ground fluents.
            for (GdlSentence s : ef.groundFluents()) {
                GroundStat gs = groundStats.get(s);
                if (gs == null || gs.count < 2.0) {
                    continue;
                }
                double shrunk = (gs.rewardSums[roleIdx] + BETA_PRIOR_STRENGTH * baseMean)
                    / (gs.count + BETA_PRIOR_STRENGTH);
                double dev = Math.abs(shrunk - baseMean);
                if (dev >= 0.04) {
                    double w = dev * Math.min(1.0, gs.count / 8.0);
                    weightedSum += w * shrunk;
                    totalWeight += w;
                }
            }

            // Family 2: Auto-discovered relational piece counts & spatial coordinate averages.
            for (Map.Entry<String, Double> e : ef.countAndCoordFeatures().entrySet()) {
                WelfordCorr wc = countCoordStats.get(e.getKey());
                if (wc == null) {
                    continue;
                }
                double corr = wc.correlation(roleIdx);
                if (Math.abs(corr) >= 0.15) {
                    double w = 2.5 * corr * corr;
                    weightedSum += w * wc.predict(e.getValue(), roleIdx);
                    totalWeight += w;
                }
            }

            // Family 3: Direct numeric score / resource fluents.
            for (Map.Entry<String, Double> e : ef.numericFeatures().entrySet()) {
                WelfordCorr wc = numericStats.get(e.getKey());
                if (wc == null) {
                    continue;
                }
                double corr = wc.correlation(roleIdx);
                if (Math.abs(corr) >= 0.15) {
                    double w = 3.0 * corr * corr;
                    weightedSum += w * wc.predict(e.getValue(), roleIdx);
                    totalWeight += w;
                }
            }

            if (totalWeight <= 1e-6) {
                return -1.0;
            }
            double raw = (weightedSum + 0.25 * baseMean) / (totalWeight + 0.25);
            return Math.max(0.05, Math.min(0.95, raw));
        }

        void observeTerminal(MachineState terminalState, MachineState rolloutStartState, double[] normalizedGoals) {
            if (normalizedGoals == null || normalizedGoals.length != numRoles) {
                return;
            }
            ExtractedFeatures termFeatures = extractFeatures(terminalState.getContents(), roleNames);
            boolean hasNonTerminalStart = rolloutStartState != null && !rolloutStartState.equals(terminalState);
            ExtractedFeatures startFeatures = hasNonTerminalStart
                ? extractFeatures(rolloutStartState.getContents(), roleNames)
                : null;

            // Calibrate out-of-sample MSE strictly on non-terminal rolloutStartStates so terminal
            // turn-parity artifacts cannot falsely unlock Early Playout Termination.
            if (hasNonTerminalStart && samples >= 8) {
                nonTerminalCalibSamples++;
                for (int r = 0; r < numRoles; r++) {
                    double pred = predictFromExtracted(startFeatures, r);
                    double effectivePred = pred >= 0.0 ? pred : rewardMean[r];
                    double err = effectivePred - normalizedGoals[r];
                    double sqErr = err * err;
                    if (!mseInitialized[r]) {
                        emaMse[r] = sqErr;
                        mseInitialized[r] = true;
                    } else {
                        emaMse[r] = (1.0 - EMA_ALPHA) * emaMse[r] + EMA_ALPHA * sqErr;
                    }
                    double ntDelta = normalizedGoals[r] - nonTermRewardMean[r];
                    nonTermRewardMean[r] += ntDelta / nonTerminalCalibSamples;
                    double ntDelta2 = normalizedGoals[r] - nonTermRewardMean[r];
                    nonTermRewardM2[r] += ntDelta * ntDelta2;
                }
            }

            // Update global Welford payoff distribution.
            samples++;
            for (int r = 0; r < numRoles; r++) {
                double delta = normalizedGoals[r] - rewardMean[r];
                rewardMean[r] += delta / samples;
                double delta2 = normalizedGoals[r] - rewardMean[r];
                rewardM2[r] += delta * delta2;
            }

            updateFromExtracted(termFeatures, normalizedGoals, 1.0);
            if (startFeatures != null) {
                updateFromExtracted(startFeatures, normalizedGoals, 0.35);
            }
        }

        private void updateFromExtracted(ExtractedFeatures ef, double[] goals, double weight) {
            for (GdlSentence s : ef.groundFluents()) {
                GroundStat gs = groundStats.get(s);
                if (gs == null) {
                    if (groundStats.size() >= MAX_GROUND_FEATURES) {
                        continue;
                    }
                    gs = new GroundStat(numRoles);
                    groundStats.put(s, gs);
                }
                gs.count += weight;
                for (int r = 0; r < numRoles; r++) {
                    gs.rewardSums[r] += goals[r] * weight;
                }
            }

            for (Map.Entry<String, Double> e : ef.countAndCoordFeatures().entrySet()) {
                WelfordCorr wc = countCoordStats.get(e.getKey());
                if (wc == null) {
                    if (countCoordStats.size() >= MAX_COUNT_FEATURES) {
                        continue;
                    }
                    wc = new WelfordCorr(numRoles);
                    countCoordStats.put(e.getKey(), wc);
                }
                wc.update(e.getValue(), goals, weight);
            }

            for (Map.Entry<String, Double> e : ef.numericFeatures().entrySet()) {
                WelfordCorr wc = numericStats.get(e.getKey());
                if (wc == null) {
                    if (numericStats.size() >= MAX_NUMERIC_FEATURES) {
                        continue;
                    }
                    wc = new WelfordCorr(numRoles);
                    numericStats.put(e.getKey(), wc);
                }
                wc.update(e.getValue(), goals, weight);
            }
        }

        private static ExtractedFeatures extractFeatures(Set<GdlSentence> contents, Set<String> roleNames) {
            Set<GdlSentence> filteredGround = new HashSet<>(contents.size());
            Map<String, Double> countCoords = new HashMap<>();
            Map<String, Double> coordCounts = new HashMap<>();
            Map<String, Double> numerics = new HashMap<>();

            for (GdlSentence sentence : contents) {
                if (sentence.arity() != 1) {
                    filteredGround.add(sentence);
                    continue;
                }
                GdlTerm inner = sentence.get(0);
                if (!(inner instanceof GdlFunction fn) || fn.arity() == 0) {
                    filteredGround.add(sentence);
                    continue;
                }
                String relName = fn.getName().getValue();
                int arity = fn.arity();
                GdlTerm lastTerm = fn.get(arity - 1);

                // Exclude 1-arg turn-control fluents (e.g. (true (control white))) to prevent parity leakage.
                if (arity == 1 && lastTerm instanceof GdlConstant ctrlConst
                    && (roleNames.contains(ctrlConst.getValue()) || "control".equalsIgnoreCase(relName))) {
                    continue;
                }

                filteredGround.add(sentence);
                if (!(lastTerm instanceof GdlConstant lastConst)) {
                    continue;
                }

                Integer lastInt = tryParseSmallInt(lastConst);
                if (lastInt != null) {
                    // Numeric score/resource fluent: 1- or 2-arg ending in small integer.
                    if (arity == 1) {
                        numerics.put(relName + "$", (double) lastInt);
                    } else if (arity == 2 && fn.get(0) instanceof GdlConstant prefix) {
                        numerics.put(relName + "$" + prefix.getValue(), (double) lastInt);
                    }
                    continue;
                }

                // Non-numeric last arg (often piece color / owner / state marker).
                String lastSym = lastConst.getValue();
                String countKey = relName + "#" + (arity - 1) + "=" + lastSym;
                countCoords.merge(countKey, 1.0, Double::sum);

                // Track average spatial coordinate for every earlier small integer argument.
                for (int i = 0; i < arity - 1; i++) {
                    if (fn.get(i) instanceof GdlConstant argConst) {
                        Integer coord = tryParseSmallInt(argConst);
                        if (coord != null) {
                            String coordKey = relName + "@coord" + i + ":" + lastSym;
                            countCoords.merge(coordKey, (double) coord, Double::sum);
                            coordCounts.merge(coordKey, 1.0, Double::sum);
                        }
                    }
                }
            }

            // Convert coordinate sums to averages in place.
            for (Map.Entry<String, Double> ce : coordCounts.entrySet()) {
                double cnt = ce.getValue();
                if (cnt > 0.0) {
                    countCoords.put(ce.getKey(), countCoords.get(ce.getKey()) / cnt);
                }
            }

            return new ExtractedFeatures(filteredGround, countCoords, numerics);
        }

        static Integer tryParseSmallInt(GdlConstant c) {
            String s = c.getValue();
            if (s == null || s.isEmpty() || s.length() > 4) {
                return null;
            }
            int i = 0;
            boolean neg = false;
            if (s.charAt(0) == '-') {
                if (s.length() == 1) {
                    return null;
                }
                neg = true;
                i = 1;
            }
            int val = 0;
            for (; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch < '0' || ch > '9') {
                    return null;
                }
                val = val * 10 + (ch - '0');
            }
            int result = neg ? -val : val;
            return (result >= -100 && result <= 100) ? result : null;
        }
    }

    // =========================================================================
    // Match Memory Fields & Synchronized Accessors
    // =========================================================================

    private ProteusNode cachedRoot;
    private List<Map<Move, PpaStats>> ppaByRole;
    private List<Map<Move, Move>> lgrfByRole;
    private OnlineSymbolicValueLearner learner;
    private GoalProbeState[] goalProbes;
    private PlannedPath plannedPath;

    synchronized ProteusNode promoteOrResetRoot(MachineState currentState) {
        if (cachedRoot == null) {
            return null;
        }
        if (cachedRoot.state.equals(currentState)) {
            return cachedRoot;
        }
        if (cachedRoot.children != null) {
            for (ProteusNode child : cachedRoot.children.values()) {
                if (child.state.equals(currentState)) {
                    cachedRoot = child;
                    return child;
                }
                if (child.children != null) {
                    for (ProteusNode grandChild : child.children.values()) {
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

    synchronized void saveRoot(ProteusNode root) {
        this.cachedRoot = root;
    }

    synchronized List<Map<Move, PpaStats>> getOrInitDecayedPpa(int numRoles) {
        if (ppaByRole == null || ppaByRole.size() != numRoles) {
            ppaByRole = new ArrayList<>(numRoles);
            for (int r = 0; r < numRoles; r++) {
                ppaByRole.add(new HashMap<>());
            }
            return ppaByRole;
        }
        for (Map<Move, PpaStats> table : ppaByRole) {
            table.values().removeIf(stats -> {
                stats.visits *= 0.6;
                stats.totalReward *= 0.6;
                stats.weight *= 0.6;
                return stats.visits < 0.2 && Math.abs(stats.weight) < 0.05;
            });
        }
        return ppaByRole;
    }

    synchronized List<Map<Move, Move>> getOrInitLgrf(int numRoles) {
        if (lgrfByRole == null || lgrfByRole.size() != numRoles) {
            lgrfByRole = new ArrayList<>(numRoles);
            for (int r = 0; r < numRoles; r++) {
                lgrfByRole.add(new HashMap<>());
            }
        }
        return lgrfByRole;
    }

    synchronized OnlineSymbolicValueLearner getOrInitLearner(int numRoles) {
        if (learner == null || learner.getNumRoles() != numRoles) {
            learner = new OnlineSymbolicValueLearner(numRoles, Set.of());
        }
        return learner;
    }

    synchronized OnlineSymbolicValueLearner getOrInitLearner(List<Role> roles) {
        int numRoles = roles.size();
        if (learner == null || learner.getNumRoles() != numRoles) {
            Set<String> names = new HashSet<>(numRoles * 2);
            for (Role role : roles) {
                names.add(role.getName().getValue());
            }
            learner = new OnlineSymbolicValueLearner(numRoles, names);
        }
        return learner;
    }

    synchronized PlannedPath getPlannedPath() {
        return plannedPath;
    }

    synchronized void setPlannedPath(PlannedPath plannedPath) {
        this.plannedPath = plannedPath;
    }

    /**
     * Queries non-terminal {@code getGoal} while automatically suppressing it if the game
     * throws {@link GoalDefinitionException} OR returns a constant value (such as {@code 0})
     * across 5 distinct non-terminal states.
     */
    synchronized double probeIntermediateGoal(StateMachine sm, MachineState nonTerminalState, Role role, int roleIdx) {
        int numRoles = sm.getRoles().size();
        if (goalProbes == null || goalProbes.length != numRoles) {
            goalProbes = new GoalProbeState[numRoles];
            for (int r = 0; r < numRoles; r++) {
                goalProbes[r] = new GoalProbeState();
            }
        }
        GoalProbeState probe = goalProbes[roleIdx];
        if (probe.status < 0) {
            return -1.0;
        }
        try {
            int g = sm.getGoal(nonTerminalState, role);
            if (probe.status == 0) {
                probe.probedStates.add(nonTerminalState);
                if (probe.firstValue == null) {
                    probe.firstValue = g;
                } else if (probe.firstValue != g) {
                    probe.status = 1;
                    probe.probedStates.clear();
                } else if (probe.probedStates.size() >= GoalProbeState.MAX_PROBE_STATES) {
                    probe.status = -1;
                    probe.probedStates.clear();
                    return -1.0;
                }
            }
            return g / 100.0;
        } catch (GoalDefinitionException e) {
            probe.status = -1;
            probe.probedStates.clear();
            return -1.0;
        }
    }

    synchronized boolean isIntermediateGoalSuppressed(int roleIdx) {
        return goalProbes != null && roleIdx >= 0 && roleIdx < goalProbes.length && goalProbes[roleIdx].status < 0;
    }

    // =========================================================================
    // Bounded LRU Match Cache
    // =========================================================================

    static final class Cache {
        private final int maxMatches;
        private final Map<String, ProteusMatchMemory> lru;

        Cache(int maxMatches) {
            this.maxMatches = maxMatches;
            this.lru = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ProteusMatchMemory> eldest) {
                    return size() > Cache.this.maxMatches;
                }
            });
        }

        ProteusMatchMemory getOrCreate(String storeKey) {
            if (storeKey == null || storeKey.isBlank()) {
                return new ProteusMatchMemory();
            }
            synchronized (lru) {
                return lru.computeIfAbsent(storeKey, k -> new ProteusMatchMemory());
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
    }
}
