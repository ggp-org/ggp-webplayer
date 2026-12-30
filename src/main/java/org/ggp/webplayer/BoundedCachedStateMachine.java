package org.ggp.webplayer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.ggp.base.util.gdl.grammar.Gdl;
import org.ggp.base.util.statemachine.MachineState;
import org.ggp.base.util.statemachine.Move;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.StateMachine;
import org.ggp.base.util.statemachine.exceptions.GoalDefinitionException;
import org.ggp.base.util.statemachine.exceptions.MoveDefinitionException;
import org.ggp.base.util.statemachine.exceptions.TransitionDefinitionException;
import org.ggp.base.util.statemachine.implementation.prover.ProverStateMachine;

/**
 * Thread-safe, memory-bounded LRU caching wrapper around {@link ProverStateMachine}.
 * <p>
 * Unlike {@code ggp-base}'s {@code CachedStateMachine} (which uses an unsynchronized,
 * unbounded {@code HashMap}), this class enforces a hard cap on cached states so it stays
 * safely inside App Engine F1's {@code -Xmx240m} heap even under concurrent matches.
 */
final class BoundedCachedStateMachine extends StateMachine {
    static final int DEFAULT_MAX_CACHED_STATES = 512;

    private final ProverStateMachine backing;
    private final Map<MachineState, StateEntry> cache;

    private static final class StateEntry {
        final Map<Role, Integer> goals = new HashMap<>();
        final Map<Role, List<Move>> legalMoves = new HashMap<>();
        final Map<List<Move>, MachineState> nextStates = new HashMap<>();
        Boolean terminal;
    }

    BoundedCachedStateMachine(List<Gdl> description, int maxCachedStates) {
        this(createInitializedProver(description), maxCachedStates);
    }

    BoundedCachedStateMachine(ProverStateMachine initializedBacking, int maxCachedStates) {
        this.backing = initializedBacking;
        // Pre-populate roleIndices before concurrent reads.
        this.backing.getRoleIndices();
        this.cache = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<MachineState, StateEntry> eldest) {
                return size() > maxCachedStates;
            }
        });
    }

    private static ProverStateMachine createInitializedProver(List<Gdl> description) {
        ProverStateMachine prover = new ProverStateMachine();
        prover.initialize(description);
        return prover;
    }

    private StateEntry getOrCreateEntry(MachineState state) {
        synchronized (cache) {
            StateEntry entry = cache.get(state);
            if (entry == null) {
                entry = new StateEntry();
                cache.put(state, entry);
            }
            return entry;
        }
    }

    @Override
    public void initialize(List<Gdl> description) {
        // Already initialized at construction time so cached instances are reusable without re-init.
    }

    @Override
    public int getGoal(MachineState state, Role role) throws GoalDefinitionException {
        StateEntry entry = getOrCreateEntry(state);
        synchronized (entry) {
            Integer cached = entry.goals.get(role);
            if (cached != null) {
                return cached;
            }
            int computed = backing.getGoal(state, role);
            entry.goals.put(role, computed);
            return computed;
        }
    }

    @Override
    public boolean isTerminal(MachineState state) {
        StateEntry entry = getOrCreateEntry(state);
        synchronized (entry) {
            if (entry.terminal == null) {
                entry.terminal = backing.isTerminal(state);
            }
            return entry.terminal;
        }
    }

    @Override
    public List<Role> getRoles() {
        return backing.getRoles();
    }

    @Override
    public MachineState getInitialState() {
        return backing.getInitialState();
    }

    @Override
    public List<Move> getLegalMoves(MachineState state, Role role) throws MoveDefinitionException {
        StateEntry entry = getOrCreateEntry(state);
        synchronized (entry) {
            List<Move> cached = entry.legalMoves.get(role);
            if (cached != null) {
                return cached;
            }
            List<Move> computed = List.copyOf(backing.getLegalMoves(state, role));
            entry.legalMoves.put(role, computed);
            return computed;
        }
    }

    @Override
    public MachineState getNextState(MachineState state, List<Move> moves) throws TransitionDefinitionException {
        StateEntry entry = getOrCreateEntry(state);
        synchronized (entry) {
            MachineState cached = entry.nextStates.get(moves);
            if (cached != null) {
                return cached;
            }
            MachineState computed = backing.getNextState(state, moves);
            // Guard against unbounded per-state fanout on huge simultaneous games.
            if (entry.nextStates.size() < 64) {
                entry.nextStates.put(List.copyOf(moves), computed);
            }
            return computed;
        }
    }

    @Override
    public void doPerMoveWork() {
        // Keep bounded LRU cache warm across moves instead of wiping it.
    }

    /**
     * Bounded instance-local LRU cache of initialized {@link BoundedCachedStateMachine} instances
     * keyed by SHA-256 of the game's GDL rules.
     */
    static final class Cache {
        private final int maxGames;
        private final int maxStatesPerGame;
        private final Map<String, BoundedCachedStateMachine> lru;
        private final ConcurrentHashMap<String, Object> buildLocks = new ConcurrentHashMap<>();

        Cache(int maxGames, int maxStatesPerGame) {
            this.maxGames = maxGames;
            this.maxStatesPerGame = maxStatesPerGame;
            this.lru = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, BoundedCachedStateMachine> eldest) {
                    return size() > Cache.this.maxGames;
                }
            });
        }

        BoundedCachedStateMachine getOrCreate(List<Gdl> description) {
            String key = fingerprint(description);
            BoundedCachedStateMachine existing = lru.get(key);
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
                    BoundedCachedStateMachine created = new BoundedCachedStateMachine(description, maxStatesPerGame);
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

        int size() {
            return lru.size();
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

    /**
     * Per-request {@link StateMachine} proxy so {@code StateMachineGamer.resetStateFromMatch()}
     * and {@code metaGame()} transparently reuse the instance-local cached state machine.
     */
    static final class CacheBackedProxy extends StateMachine {
        private final Cache cache;
        private volatile BoundedCachedStateMachine delegate;

        CacheBackedProxy(Cache cache) {
            this.cache = cache;
        }

        @Override
        public void initialize(List<Gdl> description) {
            this.delegate = cache.getOrCreate(description);
        }

        private BoundedCachedStateMachine requireDelegate() {
            BoundedCachedStateMachine d = this.delegate;
            if (d == null) {
                throw new IllegalStateException("StateMachine has not been initialized");
            }
            return d;
        }

        @Override
        public int getGoal(MachineState state, Role role) throws GoalDefinitionException {
            return requireDelegate().getGoal(state, role);
        }

        @Override
        public boolean isTerminal(MachineState state) {
            return requireDelegate().isTerminal(state);
        }

        @Override
        public List<Role> getRoles() {
            return requireDelegate().getRoles();
        }

        @Override
        public MachineState getInitialState() {
            return requireDelegate().getInitialState();
        }

        @Override
        public List<Move> getLegalMoves(MachineState state, Role role) throws MoveDefinitionException {
            return requireDelegate().getLegalMoves(state, role);
        }

        @Override
        public MachineState getNextState(MachineState state, List<Move> moves) throws TransitionDefinitionException {
            return requireDelegate().getNextState(state, moves);
        }

        @Override
        public void doPerMoveWork() {
            // Delegate keeps its bounded LRU cache warm.
        }
    }
}
