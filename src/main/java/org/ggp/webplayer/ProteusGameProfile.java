package org.ggp.webplayer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.ggp.base.util.gdl.GdlUtils;
import org.ggp.base.util.gdl.grammar.Gdl;
import org.ggp.base.util.gdl.grammar.GdlConstant;
import org.ggp.base.util.gdl.grammar.GdlDistinct;
import org.ggp.base.util.gdl.grammar.GdlFunction;
import org.ggp.base.util.gdl.grammar.GdlLiteral;
import org.ggp.base.util.gdl.grammar.GdlNot;
import org.ggp.base.util.gdl.grammar.GdlPool;
import org.ggp.base.util.gdl.grammar.GdlRule;
import org.ggp.base.util.gdl.grammar.GdlSentence;
import org.ggp.base.util.gdl.grammar.GdlTerm;
import org.ggp.base.util.gdl.grammar.GdlVariable;
import org.ggp.base.util.gdl.transforms.DeORer;
import org.ggp.base.util.prover.aima.renamer.VariableRenamer;
import org.ggp.base.util.prover.aima.substituter.Substituter;
import org.ggp.base.util.prover.aima.substitution.Substitution;
import org.ggp.base.util.prover.aima.unifier.Unifier;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.StateMachine;
import org.ggp.base.util.statemachine.exceptions.GoalDefinitionException;
import org.ggp.base.util.statemachine.exceptions.MoveDefinitionException;
import org.ggp.base.util.statemachine.exceptions.TransitionDefinitionException;
import org.ggp.base.util.statemachine.implementation.prover.ProverStateMachine;

/**
 * Per-game static analysis and verified non-PropNet optimization profile for {@link ProteusGamer}.
 * <p>
 * Combines two PropNet-free accelerators computed once per ruleset and cached in a bounded LRU:
 * <ol>
 *   <li>{@link GdlJoinOptimizer}: Safe guard-hoisting ({@code does} and ground/role-scoped
 *       singleton {@code true}) plus eager bound filter pushdown ({@code distinct} and
 *       {@code not(true/does)}) that preserves the author's relative order for all other
 *       positive literals and derived negations, verified for semantic equivalence and
 *       non-regression speed on initial and populated rollout states against an unmodified
 *       {@link ProverStateMachine}.</li>
 *   <li>{@link StaticGoalAnalyzer}: Expands non-recursive {@code goal} rules up to 2 hops so
 *       {@link ProteusGamer} can evaluate partial goal completion in microseconds with zero
 *       prover calls.</li>
 * </ol>
 */
final class ProteusGameProfile {
    static final int DEFAULT_MAX_CACHED_GAMES = 2;
    static final int DEFAULT_MAX_CACHED_STATES = 512;

    private static final long VERIFY_BUDGET_MS = 100L;
    private static final Set<GdlConstant> GDL_KEYWORDS = Set.of(
        GdlPool.BASE,
        GdlPool.DOES,
        GdlPool.GOAL,
        GdlPool.INIT,
        GdlPool.INPUT,
        GdlPool.LEGAL,
        GdlPool.NEXT,
        GdlPool.ROLE,
        GdlPool.TERMINAL,
        GdlPool.TRUE
    );

    private final BoundedCachedStateMachine stateMachine;
    private final StaticGoalAnalyzer goalAnalyzer;
    private final boolean joinOptimized;

    private ProteusGameProfile(
        BoundedCachedStateMachine stateMachine,
        StaticGoalAnalyzer goalAnalyzer,
        boolean joinOptimized
    ) {
        this.stateMachine = stateMachine;
        this.goalAnalyzer = goalAnalyzer;
        this.joinOptimized = joinOptimized;
    }

    static ProteusGameProfile build(List<Gdl> rawDescription, int maxCachedStates) {
        OptimizationResult opt = GdlJoinOptimizer.buildVerifiedProver(rawDescription);
        BoundedCachedStateMachine sm = new BoundedCachedStateMachine(opt.prover(), maxCachedStates);
        StaticGoalAnalyzer goalAnalyzer = StaticGoalAnalyzer.build(rawDescription, sm.getRoles());
        return new ProteusGameProfile(sm, goalAnalyzer, opt.optimized());
    }

    BoundedCachedStateMachine stateMachine() {
        return stateMachine;
    }

    boolean isJoinOptimized() {
        return joinOptimized;
    }

    /**
     * Evaluates static fractional goal-clause completion in {@code [0, 1]} with zero prover calls,
     * or returns {@code -1.0} if the role has no analyzable positive {@code true} subgoals.
     */
    double evaluateGoalCompletion(MachineState state, int roleIdx) {
        return goalAnalyzer.evaluateGoalCompletion(state, roleIdx);
    }

    // =========================================================================
    // 1. Verified Non-PropNet GDL Join-Order Optimizer
    // =========================================================================

    private record OptimizationResult(ProverStateMachine prover, boolean optimized) {}

    static final class GdlJoinOptimizer {
        private static final int MAX_VERIFY_STATES = 6;
        private static final long MAX_SAMPLE_MS = 30L;

        private GdlJoinOptimizer() {}

        static OptimizationResult buildVerifiedProver(List<Gdl> rawDescription) {
            ProverStateMachine rawSm = new ProverStateMachine();
            rawSm.initialize(rawDescription);

            List<Gdl> optimized;
            try {
                optimized = optimizeRules(rawDescription);
            } catch (RuntimeException e) {
                return new OptimizationResult(rawSm, false);
            }
            if (optimized == null) {
                return new OptimizationResult(rawSm, false);
            }

            long verifyStart = System.currentTimeMillis();
            try {
                ProverStateMachine optSm = new ProverStateMachine();
                optSm.initialize(optimized);
                if (verifyEquivalenceAndSpeed(rawSm, optSm, verifyStart + VERIFY_BUDGET_MS)) {
                    return new OptimizationResult(optSm, true);
                }
            } catch (Exception ignored) {
                // Fall back to unmodified prover on any verification or slowdown issue.
            }
            return new OptimizationResult(rawSm, false);
        }

        static List<Gdl> optimizeRules(List<Gdl> rawDescription) {
            List<Gdl> deOred = DeORer.run(rawDescription);

            Map<GdlConstant, Set<GdlConstant>> deps = new HashMap<>();
            for (Gdl gdl : deOred) {
                if (gdl instanceof GdlRule rule && rule.arity() > 0) {
                    GdlConstant headName = rule.getHead().getName();
                    Set<GdlConstant> headDeps = deps.computeIfAbsent(headName, k -> new HashSet<>());
                    for (GdlLiteral lit : rule.getBody()) {
                        collectSentenceNames(lit, headDeps);
                    }
                }
            }

            Set<GdlConstant> recursive = findRecursivePredicates(deps);

            boolean changed = false;
            List<Gdl> result = new ArrayList<>(deOred.size());
            for (Gdl gdl : deOred) {
                if (gdl instanceof GdlRule rule && rule.arity() >= 2 && !recursive.contains(rule.getHead().getName())) {
                    GdlRule reordered = reorderRuleBody(rule);
                    if (reordered != rule) {
                        changed = true;
                    }
                    result.add(reordered);
                } else {
                    result.add(gdl);
                }
            }
            return changed ? result : null;
        }

        private static GdlRule reorderRuleBody(GdlRule rule) {
            GdlConstant headName = rule.getHead().getName();
            if (headName.equals(GdlPool.BASE) || headName.equals(GdlPool.INPUT)) {
                return rule;
            }

            List<GdlLiteral> originalBody = rule.getBody();
            List<GdlSentence> positives = new ArrayList<>();
            List<GdlDistinct> pendingDistincts = new ArrayList<>();
            List<GdlNot> pendingCheapNots = new ArrayList<>();
            Set<GdlVariable> roleVars = new HashSet<>();
            if ((headName.equals(GdlPool.LEGAL) || headName.equals(GdlPool.GOAL))
                && rule.getHead().arity() >= 1
                && rule.getHead().get(0) instanceof GdlVariable rv) {
                roleVars.add(rv);
            }

            for (GdlLiteral lit : originalBody) {
                if (lit instanceof GdlSentence s) {
                    positives.add(s);
                    if (s.getName().equals(GdlPool.ROLE)
                        && s.arity() == 1
                        && s.get(0) instanceof GdlVariable rv) {
                        roleVars.add(rv);
                    }
                } else if (lit instanceof GdlDistinct d) {
                    pendingDistincts.add(d);
                } else if (lit instanceof GdlNot n) {
                    if (isCheapNegation(n)) {
                        pendingCheapNots.add(n);
                    }
                } else {
                    // Leave rules containing unexpected literals (e.g., GdlOr) untouched.
                    return rule;
                }
            }

            if (positives.isEmpty()) {
                return rule;
            }

            // Collect all variables bound by positive body literals in this rule.
            // Never reorder if any distinct/not mentions a variable absent from positive body literals
            // (protects existential negation and head-bound helper predicates).
            Set<GdlVariable> allPositiveVars = new HashSet<>();
            for (GdlSentence s : positives) {
                allPositiveVars.addAll(GdlUtils.getVariablesSet(s));
            }
            for (GdlLiteral lit : originalBody) {
                if ((lit instanceof GdlDistinct || lit instanceof GdlNot)
                    && !allPositiveVars.containsAll(GdlUtils.getVariablesSet(lit))) {
                    return rule;
                }
            }

            // Partition literals while strictly preserving relative order within each bucket:
            //   1. does(...) guards
            //   2. ground or role-scoped singleton true(...) guards (never multi-arg board fluents)
            //   3. remaining positive literals AND derived negations in exact author order
            List<GdlSentence> doesLiterals = new ArrayList<>();
            List<GdlSentence> guardTrueLiterals = new ArrayList<>();
            List<GdlLiteral> remainingInOrder = new ArrayList<>();
            for (GdlLiteral lit : originalBody) {
                if (lit instanceof GdlSentence s) {
                    if (s.getName().equals(GdlPool.DOES)) {
                        doesLiterals.add(s);
                    } else if (isSingletonGuardTrue(s, roleVars)) {
                        guardTrueLiterals.add(s);
                    } else {
                        remainingInOrder.add(s);
                    }
                } else if (lit instanceof GdlNot n && !isCheapNegation(n)) {
                    remainingInOrder.add(n);
                }
            }

            List<GdlLiteral> ordered = new ArrayList<>(originalBody.size());
            Set<GdlVariable> boundInBody = new HashSet<>();

            for (GdlSentence s : doesLiterals) {
                ordered.add(s);
                boundInBody.addAll(GdlUtils.getVariablesSet(s));
                flushBoundFilters(pendingDistincts, boundInBody, ordered);
                flushBoundFilters(pendingCheapNots, boundInBody, ordered);
            }
            for (GdlSentence s : guardTrueLiterals) {
                ordered.add(s);
                boundInBody.addAll(GdlUtils.getVariablesSet(s));
                flushBoundFilters(pendingDistincts, boundInBody, ordered);
                flushBoundFilters(pendingCheapNots, boundInBody, ordered);
            }
            for (GdlLiteral lit : remainingInOrder) {
                if (lit instanceof GdlSentence s) {
                    ordered.add(s);
                    boundInBody.addAll(GdlUtils.getVariablesSet(s));
                    flushBoundFilters(pendingDistincts, boundInBody, ordered);
                    flushBoundFilters(pendingCheapNots, boundInBody, ordered);
                } else {
                    if (!boundInBody.containsAll(GdlUtils.getVariablesSet(lit))) {
                        return rule;
                    }
                    ordered.add(lit);
                }
            }

            if (!pendingDistincts.isEmpty() || !pendingCheapNots.isEmpty()) {
                return rule;
            }
            if (ordered.size() != originalBody.size() || ordered.equals(originalBody)) {
                return rule;
            }
            return GdlPool.getRule(rule.getHead(), ordered);
        }

        private static boolean isCheapNegation(GdlNot n) {
            if (n.getBody() instanceof GdlSentence s) {
                return s.getName().equals(GdlPool.TRUE) || s.getName().equals(GdlPool.DOES);
            }
            return false;
        }

        private static boolean isSingletonGuardTrue(GdlSentence s, Set<GdlVariable> roleVars) {
            if (!s.getName().equals(GdlPool.TRUE) || s.arity() != 1) {
                return false;
            }
            GdlTerm inner = s.get(0);
            if (inner instanceof GdlConstant) {
                return true;
            }
            if (inner instanceof GdlFunction fn) {
                if (GdlUtils.getVariablesSet(fn).isEmpty()) {
                    return true;
                }
                return fn.arity() == 1
                    && fn.get(0) instanceof GdlVariable v
                    && roleVars.contains(v);
            }
            return false;
        }

        private static <T extends GdlLiteral> void flushBoundFilters(
            List<T> pending,
            Set<GdlVariable> boundInBody,
            List<GdlLiteral> ordered
        ) {
            for (int i = 0; i < pending.size(); ) {
                T filter = pending.get(i);
                if (boundInBody.containsAll(GdlUtils.getVariablesSet(filter))) {
                    ordered.add(filter);
                    pending.remove(i);
                } else {
                    i++;
                }
            }
        }

        private static void collectSentenceNames(GdlLiteral literal, Set<GdlConstant> out) {
            if (literal instanceof GdlSentence s) {
                out.add(s.getName());
            } else if (literal instanceof GdlNot n) {
                collectSentenceNames(n.getBody(), out);
            }
        }

        private static Set<GdlConstant> findRecursivePredicates(Map<GdlConstant, Set<GdlConstant>> deps) {
            Set<GdlConstant> recursive = new HashSet<>();
            for (GdlConstant start : deps.keySet()) {
                Set<GdlConstant> visited = new HashSet<>();
                Queue<GdlConstant> queue = new ArrayDeque<>();
                Set<GdlConstant> firstHop = deps.get(start);
                if (firstHop == null) {
                    continue;
                }
                for (GdlConstant next : firstHop) {
                    if (next.equals(start)) {
                        recursive.add(start);
                        break;
                    }
                    if (visited.add(next)) {
                        queue.add(next);
                    }
                }
                while (!recursive.contains(start) && !queue.isEmpty()) {
                    GdlConstant curr = queue.poll();
                    Set<GdlConstant> nexts = deps.get(curr);
                    if (nexts == null) {
                        continue;
                    }
                    for (GdlConstant next : nexts) {
                        if (next.equals(start)) {
                            recursive.add(start);
                            break;
                        }
                        if (visited.add(next)) {
                            queue.add(next);
                        }
                    }
                }
            }
            return recursive;
        }

        private static boolean verifyEquivalenceAndSpeed(
            ProverStateMachine rawSm,
            ProverStateMachine optSm,
            long deadlineMs
        ) throws MoveDefinitionException, TransitionDefinitionException {
            if (System.currentTimeMillis() >= deadlineMs) {
                return false;
            }
            List<Role> rawRoles = rawSm.getRoles();
            if (!rawRoles.equals(optSm.getRoles())) {
                return false;
            }
            MachineState rawInit = rawSm.getInitialState();
            MachineState optInit = optSm.getInitialState();
            if (!rawInit.equals(optInit)) {
                return false;
            }

            // Deterministically roll forward up to MAX_VERIFY_STATES populated states.
            long sampleDeadlineMs = Math.min(deadlineMs - 20L, System.currentTimeMillis() + MAX_SAMPLE_MS);
            List<MachineState> states = new ArrayList<>(MAX_VERIFY_STATES);
            List<List<Move>> joints = new ArrayList<>(MAX_VERIFY_STATES);
            MachineState curr = rawInit;
            for (int ply = 0; ply < MAX_VERIFY_STATES; ply++) {
                states.add(curr);
                if (rawSm.isTerminal(curr)) {
                    joints.add(null);
                    break;
                }
                List<Move> sampleJoint = new ArrayList<>(rawRoles.size());
                boolean emptyMoves = false;
                for (int rIdx = 0; rIdx < rawRoles.size(); rIdx++) {
                    List<Move> rawMoves = rawSm.getLegalMoves(curr, rawRoles.get(rIdx));
                    if (rawMoves.isEmpty()) {
                        emptyMoves = true;
                        break;
                    }
                    sampleJoint.add(rawMoves.get((ply * 7 + rIdx) % rawMoves.size()));
                }
                if (emptyMoves) {
                    joints.add(null);
                    break;
                }
                joints.add(sampleJoint);
                if (ply + 1 >= MAX_VERIFY_STATES || System.currentTimeMillis() >= sampleDeadlineMs) {
                    break;
                }
                curr = rawSm.getNextState(curr, sampleJoint);
            }

            // Time raw prover across all sampled states and capture expected results.
            List<Boolean> expectedTerm = new ArrayList<>(states.size());
            List<List<Set<Move>>> expectedLegals = new ArrayList<>(states.size());
            List<MachineState> expectedNext = new ArrayList<>(states.size());
            long rawStartNs = System.nanoTime();
            for (int i = 0; i < states.size(); i++) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    return false;
                }
                MachineState st = states.get(i);
                boolean term = rawSm.isTerminal(st);
                expectedTerm.add(term);
                List<Set<Move>> roleSets = new ArrayList<>(rawRoles.size());
                for (Role role : rawRoles) {
                    roleSets.add(Set.copyOf(rawSm.getLegalMoves(st, role)));
                }
                expectedLegals.add(roleSets);
                List<Move> joint = joints.get(i);
                expectedNext.add((!term && joint != null) ? rawSm.getNextState(st, joint) : null);
            }
            long rawNanos = System.nanoTime() - rawStartNs;

            // Time candidate prover over the exact same states and require exact equality + non-regression.
            long optStartNs = System.nanoTime();
            for (int i = 0; i < states.size(); i++) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    return false;
                }
                MachineState st = states.get(i);
                boolean optTerm = optSm.isTerminal(st);
                if (optTerm != expectedTerm.get(i)) {
                    return false;
                }
                List<Set<Move>> expSets = expectedLegals.get(i);
                for (int rIdx = 0; rIdx < rawRoles.size(); rIdx++) {
                    Set<Move> optMoves = Set.copyOf(optSm.getLegalMoves(st, rawRoles.get(rIdx)));
                    if (!optMoves.equals(expSets.get(rIdx))) {
                        return false;
                    }
                }
                MachineState expNext = expectedNext.get(i);
                if (expNext != null) {
                    MachineState optNext = optSm.getNextState(st, joints.get(i));
                    if (!optNext.equals(expNext)) {
                        return false;
                    }
                }
            }
            long optNanos = System.nanoTime() - optStartNs;

            return System.currentTimeMillis() <= deadlineMs && optNanos <= rawNanos;
        }
    }

    // =========================================================================
    // 2. Static GDL Goal-Clause X-Ray (Zero-Prover Approximate Goal Evaluation)
    // =========================================================================

    static final class StaticGoalAnalyzer {
        private static final int MAX_EXPANSION_HOPS = 2;
        private static final int MAX_VIEW_RULES = 8;
        private static final int MAX_CLAUSES_PER_ROLE = 24;
        private static final int MAX_ANCHOR_MATCHES = 16;
        private static final int MAX_STATIC_BINDINGS = 16;

        private record GoalClause(
            int targetScore,
            List<GdlSentence> requiredTrues,
            List<GdlSentence> forbiddenTrues,
            List<GdlSentence> staticChecks,
            boolean allGround
        ) {}

        private final List<List<GoalClause>> clausesByRole;
        private final Map<GdlConstant, List<GdlSentence>> staticFacts;
        private final Set<GdlSentence> staticFactSet;
        private final boolean hasAnyParameterizedClause;

        private StaticGoalAnalyzer(
            List<List<GoalClause>> clausesByRole,
            Map<GdlConstant, List<GdlSentence>> staticFacts,
            Set<GdlSentence> staticFactSet,
            boolean hasAnyParameterizedClause
        ) {
            this.clausesByRole = clausesByRole;
            this.staticFacts = staticFacts;
            this.staticFactSet = staticFactSet;
            this.hasAnyParameterizedClause = hasAnyParameterizedClause;
        }

        static StaticGoalAnalyzer build(List<Gdl> rawDescription, List<Role> roles) {
            List<Gdl> deOred = DeORer.run(rawDescription);
            Map<GdlConstant, List<GdlRule>> rulesByName = new HashMap<>();
            Map<GdlConstant, List<GdlSentence>> staticFacts = new HashMap<>();
            Set<GdlSentence> staticFactSet = new HashSet<>();
            Set<GdlConstant> hasNonEmptyRule = new HashSet<>();
            List<GdlRule> goalRules = new ArrayList<>();

            for (Gdl gdl : deOred) {
                if (gdl instanceof GdlSentence s) {
                    if (!GDL_KEYWORDS.contains(s.getName())) {
                        staticFacts.computeIfAbsent(s.getName(), k -> new ArrayList<>()).add(s);
                        staticFactSet.add(s);
                    }
                } else if (gdl instanceof GdlRule r) {
                    GdlConstant headName = r.getHead().getName();
                    if (headName.equals(GdlPool.GOAL)) {
                        goalRules.add(r);
                    } else if (r.arity() == 0 && !GDL_KEYWORDS.contains(headName)) {
                        staticFacts.computeIfAbsent(headName, k -> new ArrayList<>()).add(r.getHead());
                        staticFactSet.add(r.getHead());
                    } else if (r.arity() > 0 && !GDL_KEYWORDS.contains(headName)) {
                        hasNonEmptyRule.add(headName);
                        rulesByName.computeIfAbsent(headName, k -> new ArrayList<>()).add(r);
                    }
                }
            }

            // Exclude predicates with ground facts mixed with rules or recursive definitions.
            Map<GdlConstant, Set<GdlConstant>> deps = new HashMap<>();
            for (Map.Entry<GdlConstant, List<GdlRule>> entry : rulesByName.entrySet()) {
                Set<GdlConstant> d = deps.computeIfAbsent(entry.getKey(), k -> new HashSet<>());
                for (GdlRule r : entry.getValue()) {
                    for (GdlLiteral lit : r.getBody()) {
                        GdlJoinOptimizer.collectSentenceNames(lit, d);
                    }
                }
            }
            Set<GdlConstant> recursive = GdlJoinOptimizer.findRecursivePredicates(deps);

            Map<GdlConstant, List<GdlRule>> expandableViews = new HashMap<>();
            for (Map.Entry<GdlConstant, List<GdlRule>> entry : rulesByName.entrySet()) {
                GdlConstant name = entry.getKey();
                if (!recursive.contains(name) && !staticFacts.containsKey(name)
                    && entry.getValue().size() <= MAX_VIEW_RULES) {
                    expandableViews.put(name, entry.getValue());
                }
            }
            // Strip predicates that also have rules out of staticFacts.
            for (GdlConstant name : hasNonEmptyRule) {
                staticFacts.remove(name);
            }

            List<List<GoalClause>> clausesByRole = new ArrayList<>(roles.size());
            boolean anyParameterized = false;
            for (Role role : roles) {
                List<GoalClause> roleClauses = new ArrayList<>();
                VariableRenamer renamer = new VariableRenamer();
                for (GdlRule gr : goalRules) {
                    if (roleClauses.size() >= MAX_CLAUSES_PER_ROLE) {
                        break;
                    }
                    GdlSentence head = gr.getHead();
                    if (head.arity() != 2) {
                        continue;
                    }
                    if (!(head.get(1) instanceof GdlConstant scoreConst)) {
                        continue;
                    }
                    Integer score = tryParseInt(scoreConst);
                    if (score == null) {
                        continue;
                    }
                    GdlTerm roleTerm = head.get(0);
                    List<GdlLiteral> initialBody = gr.getBody();
                    if (roleTerm instanceof GdlVariable rv) {
                        Substitution sub = new Substitution();
                        sub.put(rv, role.getName());
                        List<GdlLiteral> substituted = new ArrayList<>(initialBody.size());
                        for (GdlLiteral l : initialBody) {
                            substituted.add(Substituter.substitute(l, sub));
                        }
                        initialBody = substituted;
                    } else if (!roleTerm.equals(role.getName())) {
                        continue;
                    }

                    List<List<GdlLiteral>> expandedBodies = expandBody(
                        initialBody, expandableViews, renamer, MAX_EXPANSION_HOPS, MAX_CLAUSES_PER_ROLE - roleClauses.size()
                    );
                    for (List<GdlLiteral> body : expandedBodies) {
                        if (roleClauses.size() >= MAX_CLAUSES_PER_ROLE) {
                            break;
                        }
                        GoalClause clause = toGoalClause(score, body, staticFacts);
                        if (clause != null) {
                            roleClauses.add(clause);
                            if (!clause.allGround()) {
                                anyParameterized = true;
                            }
                        }
                    }
                }
                clausesByRole.add(roleClauses);
            }

            return new StaticGoalAnalyzer(clausesByRole, staticFacts, staticFactSet, anyParameterized);
        }

        private static List<List<GdlLiteral>> expandBody(
            List<GdlLiteral> body,
            Map<GdlConstant, List<GdlRule>> expandableViews,
            VariableRenamer renamer,
            int remainingHops,
            int maxResults
        ) {
            List<List<GdlLiteral>> frontier = new ArrayList<>();
            frontier.add(body);
            if (remainingHops <= 0 || maxResults <= 0) {
                return frontier;
            }
            for (int hop = 0; hop < remainingHops && frontier.size() < maxResults; hop++) {
                List<List<GdlLiteral>> nextFrontier = new ArrayList<>();
                boolean expandedAny = false;
                for (List<GdlLiteral> current : frontier) {
                    int targetIdx = -1;
                    for (int i = 0; i < current.size(); i++) {
                        if (current.get(i) instanceof GdlSentence s && expandableViews.containsKey(s.getName())) {
                            targetIdx = i;
                            break;
                        }
                    }
                    if (targetIdx == -1) {
                        nextFrontier.add(current);
                        continue;
                    }
                    GdlSentence target = (GdlSentence) current.get(targetIdx);
                    List<GdlRule> defs = expandableViews.get(target.getName());
                    boolean matchedAny = false;
                    for (GdlRule rawDef : defs) {
                        if (nextFrontier.size() >= maxResults) {
                            break;
                        }
                        GdlRule def = renamer.rename(rawDef);
                        Substitution theta = Unifier.unify(def.getHead(), target);
                        if (theta == null) {
                            continue;
                        }
                        matchedAny = true;
                        expandedAny = true;
                        List<GdlLiteral> combined = new ArrayList<>(current.size() + def.arity());
                        for (int i = 0; i < current.size(); i++) {
                            if (i == targetIdx) {
                                for (GdlLiteral dl : def.getBody()) {
                                    combined.add(Substituter.substitute(dl, theta));
                                }
                            } else {
                                combined.add(Substituter.substitute(current.get(i), theta));
                            }
                        }
                        nextFrontier.add(combined);
                    }
                    if (!matchedAny) {
                        nextFrontier.add(current);
                    }
                }
                frontier = nextFrontier;
                if (!expandedAny) {
                    break;
                }
            }
            return frontier;
        }

        private static GoalClause toGoalClause(
            int score,
            List<GdlLiteral> body,
            Map<GdlConstant, List<GdlSentence>> staticFacts
        ) {
            List<GdlSentence> required = new ArrayList<>();
            List<GdlSentence> forbidden = new ArrayList<>();
            List<GdlSentence> statics = new ArrayList<>();
            boolean allGround = true;

            for (GdlLiteral lit : body) {
                if (lit instanceof GdlSentence s) {
                    if (s.getName().equals(GdlPool.TRUE)) {
                        required.add(s);
                        if (!s.isGround()) {
                            allGround = false;
                        }
                    } else if (s.arity() <= 2 && staticFacts.containsKey(s.getName())) {
                        statics.add(s);
                    }
                } else if (lit instanceof GdlNot n && n.getBody() instanceof GdlSentence ns
                    && ns.getName().equals(GdlPool.TRUE)) {
                    forbidden.add(ns);
                }
            }
            if (required.isEmpty()) {
                return null;
            }
            return new GoalClause(score, required, forbidden, statics, allGround);
        }

        double evaluateGoalCompletion(MachineState state, int roleIdx) {
            if (roleIdx < 0 || roleIdx >= clausesByRole.size()) {
                return -1.0;
            }
            List<GoalClause> clauses = clausesByRole.get(roleIdx);
            if (clauses.isEmpty()) {
                return -1.0;
            }
            Set<GdlSentence> facts = state.getContents();
            Map<GdlConstant, List<GdlSentence>> factsByInner = null;
            if (hasAnyParameterizedClause) {
                factsByInner = new HashMap<>();
                for (GdlSentence fact : facts) {
                    GdlConstant innerKey = innerNameKey(fact);
                    if (innerKey != null) {
                        factsByInner.computeIfAbsent(innerKey, k -> new ArrayList<>()).add(fact);
                    }
                }
            }

            double bestPosProgress = 0.0;
            double bestNegThreat = 0.0;

            for (GoalClause clause : clauses) {
                double completion = clause.allGround()
                    ? evaluateGroundClause(clause, facts)
                    : evaluateParameterizedClause(clause, facts, factsByInner);
                if (clause.targetScore() > 50) {
                    double weight = (clause.targetScore() - 50) / 50.0;
                    bestPosProgress = Math.max(bestPosProgress, completion * weight);
                } else if (clause.targetScore() < 50) {
                    double weight = (50 - clause.targetScore()) / 50.0;
                    bestNegThreat = Math.max(bestNegThreat, completion * weight);
                }
            }

            double score = 0.5 + 0.45 * bestPosProgress - 0.45 * bestNegThreat;
            return Math.max(0.02, Math.min(0.98, score));
        }

        private static double evaluateGroundClause(GoalClause clause, Set<GdlSentence> facts) {
            for (GdlSentence f : clause.forbiddenTrues()) {
                if (f.isGround() && facts.contains(f)) {
                    return 0.0;
                }
            }
            int matched = 0;
            for (GdlSentence req : clause.requiredTrues()) {
                if (facts.contains(req)) {
                    matched++;
                }
            }
            double ratio = matched / (double) clause.requiredTrues().size();
            return ratio * ratio;
        }

        private double evaluateParameterizedClause(
            GoalClause clause,
            Set<GdlSentence> facts,
            Map<GdlConstant, List<GdlSentence>> factsByInner
        ) {
            List<GdlSentence> reqs = clause.requiredTrues();
            int total = reqs.size();
            if (total == 0) {
                return 0.0;
            }

            // Pick the most selective anchor literal in requiredTrues.
            GdlSentence anchor = reqs.get(0);
            int bestPoolSize = Integer.MAX_VALUE;
            for (GdlSentence req : reqs) {
                if (req.isGround()) {
                    if (facts.contains(req)) {
                        anchor = req;
                        bestPoolSize = 1;
                        break;
                    }
                    continue;
                }
                GdlConstant key = innerNameKey(req);
                List<GdlSentence> pool = (key != null && factsByInner != null) ? factsByInner.get(key) : null;
                int poolSize = pool == null ? 0 : pool.size();
                if (poolSize > 0 && poolSize < bestPoolSize) {
                    bestPoolSize = poolSize;
                    anchor = req;
                }
            }

            List<GdlSentence> anchorCandidates;
            if (anchor.isGround()) {
                anchorCandidates = facts.contains(anchor) ? Collections.singletonList(anchor) : Collections.emptyList();
            } else {
                GdlConstant key = innerNameKey(anchor);
                anchorCandidates = (key != null && factsByInner != null)
                    ? factsByInner.getOrDefault(key, Collections.emptyList())
                    : Collections.emptyList();
            }
            if (anchorCandidates.isEmpty()) {
                return 0.0;
            }

            double bestCompletion = 0.0;
            int limit = Math.min(MAX_ANCHOR_MATCHES, anchorCandidates.size());
            for (int i = 0; i < limit; i++) {
                Substitution baseTheta = Unifier.unify(anchor, anchorCandidates.get(i));
                if (baseTheta == null) {
                    continue;
                }
                List<Substitution> bindings = propagateStaticChecks(baseTheta, clause.staticChecks());
                for (Substitution theta : bindings) {
                    boolean violated = false;
                    for (GdlSentence forb : clause.forbiddenTrues()) {
                        GdlSentence subForb = Substituter.substitute(forb, theta);
                        if (subForb.isGround() && facts.contains(subForb)) {
                            violated = true;
                            break;
                        }
                    }
                    if (violated) {
                        continue;
                    }
                    int matched = 0;
                    for (GdlSentence req : reqs) {
                        GdlSentence subReq = Substituter.substitute(req, theta);
                        if (subReq.isGround()) {
                            if (facts.contains(subReq)) {
                                matched++;
                            }
                        } else if (matchesAnyFact(subReq, factsByInner)) {
                            matched++;
                        }
                    }
                    double ratio = matched / (double) total;
                    double completion = ratio * ratio;
                    if (completion > bestCompletion) {
                        bestCompletion = completion;
                        if (bestCompletion >= 1.0) {
                            return 1.0;
                        }
                    }
                }
            }
            return bestCompletion;
        }

        private List<Substitution> propagateStaticChecks(Substitution initial, List<GdlSentence> checks) {
            List<Substitution> current = new ArrayList<>();
            current.add(initial);
            if (checks.isEmpty()) {
                return current;
            }

            // Up to 4 fixed-point passes so chains like (succ ?x1 ?x2), (succ ?x2 ?x3), (succ ?x3 ?x4) resolve fully.
            boolean[] resolved = new boolean[checks.size()];
            for (int pass = 0; pass < 4; pass++) {
                boolean progressed = false;
                for (int cIdx = 0; cIdx < checks.size(); cIdx++) {
                    if (resolved[cIdx]) {
                        continue;
                    }
                    GdlSentence check = checks.get(cIdx);
                    List<Substitution> next = new ArrayList<>();
                    boolean allGroundInPass = true;
                    boolean anyBoundInCheck = false;

                    for (Substitution theta : current) {
                        GdlSentence sub = Substituter.substitute(check, theta);
                        if (sub.isGround()) {
                            if (staticFactSet.contains(sub)) {
                                next.add(theta);
                            }
                            continue;
                        }
                        allGroundInPass = false;
                        if (!hasAnyConstant(sub)) {
                            next.add(theta);
                            continue;
                        }
                        anyBoundInCheck = true;
                        List<GdlSentence> candidates = staticFacts.getOrDefault(sub.getName(), Collections.emptyList());
                        int added = 0;
                        for (GdlSentence fact : candidates) {
                            if (next.size() >= MAX_STATIC_BINDINGS || added >= 4) {
                                break;
                            }
                            Substitution ext = Unifier.unify(sub, fact);
                            if (ext != null) {
                                next.add(theta.compose(ext));
                                added++;
                            }
                        }
                    }
                    if (allGroundInPass) {
                        resolved[cIdx] = true;
                        current = next;
                        progressed = true;
                    } else if (anyBoundInCheck) {
                        resolved[cIdx] = true;
                        current = next;
                        progressed = true;
                    }
                    if (current.isEmpty()) {
                        return current;
                    }
                }
                if (!progressed) {
                    break;
                }
            }
            return current;
        }

        private static boolean matchesAnyFact(
            GdlSentence pattern,
            Map<GdlConstant, List<GdlSentence>> factsByInner
        ) {
            if (factsByInner == null) {
                return false;
            }
            GdlConstant key = innerNameKey(pattern);
            List<GdlSentence> pool = key != null ? factsByInner.get(key) : null;
            if (pool == null) {
                return false;
            }
            for (GdlSentence fact : pool) {
                if (Unifier.unify(pattern, fact) != null) {
                    return true;
                }
            }
            return false;
        }

        private static boolean hasAnyConstant(GdlSentence sentence) {
            for (GdlTerm t : sentence.getBody()) {
                if (t instanceof GdlConstant) {
                    return true;
                }
            }
            return false;
        }

        private static GdlConstant innerNameKey(GdlSentence trueSentence) {
            if (!trueSentence.getName().equals(GdlPool.TRUE) || trueSentence.arity() != 1) {
                return null;
            }
            GdlTerm inner = trueSentence.get(0);
            if (inner instanceof GdlFunction fn) {
                return fn.getName();
            }
            if (inner instanceof GdlConstant c) {
                return c;
            }
            return null;
        }

        private static Integer tryParseInt(GdlConstant c) {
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
            return neg ? -val : val;
        }
    }

    // =========================================================================
    // 3. Isolated Bounded LRU Cache & StateMachine Proxy for ProteusGamer
    // =========================================================================

    static final class Cache {
        private final int maxGames;
        private final int maxStatesPerGame;
        private final Map<String, ProteusGameProfile> lru;
        private final ConcurrentHashMap<String, Object> buildLocks = new ConcurrentHashMap<>();

        Cache(int maxGames, int maxStatesPerGame) {
            this.maxGames = maxGames;
            this.maxStatesPerGame = maxStatesPerGame;
            this.lru = Collections.synchronizedMap(new LinkedHashMap<>(8, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ProteusGameProfile> eldest) {
                    return size() > Cache.this.maxGames;
                }
            });
        }

        ProteusGameProfile getOrCreate(List<Gdl> description) {
            String key = fingerprint(description);
            ProteusGameProfile existing = lru.get(key);
            if (existing != null) {
                return existing;
            }
            Object lock = buildLocks.computeIfAbsent(key, k -> new Object());
            try {
                synchronized (lock) {
                    existing = lru.get(key);
                    if (existing != null) {
                        return existing;
                    }
                    ProteusGameProfile created = ProteusGameProfile.build(description, maxStatesPerGame);
                    lru.put(key, created);
                    return created;
                }
            } finally {
                buildLocks.remove(key, lock);
            }
        }

        void clear() {
            synchronized (lru) {
                lru.clear();
            }
        }

        private static String fingerprint(List<Gdl> description) {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                for (Gdl gdl : description) {
                    digest.update(gdl.toString().getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) '\n');
                }
                return HexFormat.of().formatHex(digest.digest());
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }
    }

    static final class ProteusStateMachineProxy extends StateMachine {
        private final Cache cache;
        private volatile ProteusGameProfile profile;

        ProteusStateMachineProxy(Cache cache) {
            this.cache = cache;
        }

        @Override
        public void initialize(List<Gdl> description) {
            this.profile = cache.getOrCreate(description);
        }

        ProteusGameProfile profile() {
            ProteusGameProfile p = this.profile;
            if (p == null) {
                throw new IllegalStateException("ProteusStateMachineProxy has not been initialized");
            }
            return p;
        }

        @Override
        public int getGoal(MachineState state, Role role) throws GoalDefinitionException {
            return profile().stateMachine().getGoal(state, role);
        }

        @Override
        public boolean isTerminal(MachineState state) {
            return profile().stateMachine().isTerminal(state);
        }

        @Override
        public List<Role> getRoles() {
            return profile().stateMachine().getRoles();
        }

        @Override
        public MachineState getInitialState() {
            return profile().stateMachine().getInitialState();
        }

        @Override
        public List<Move> getLegalMoves(MachineState state, Role role) throws MoveDefinitionException {
            return profile().stateMachine().getLegalMoves(state, role);
        }

        @Override
        public MachineState getNextState(MachineState state, List<Move> moves) throws TransitionDefinitionException {
            return profile().stateMachine().getNextState(state, moves);
        }

        @Override
        public void doPerMoveWork() {
            // Keep bounded LRU cache warm across moves.
        }
    }
}
