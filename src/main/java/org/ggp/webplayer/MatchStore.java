package org.ggp.webplayer;

import java.util.Optional;

/**
 * Persistence abstraction for ongoing matches.
 */
public interface MatchStore {
    Optional<OngoingMatchRecord> load(String key);

    void save(OngoingMatchRecord record);

    /**
     * Atomically persists {@code record} only if the match still exists and {@code record.stepCount()}
     * strictly advances past the currently stored step count.
     */
    boolean saveIfStepAdvances(OngoingMatchRecord record);

    void delete(String key);
}
