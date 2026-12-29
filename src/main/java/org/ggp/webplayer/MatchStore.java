package org.ggp.webplayer;

import java.util.Optional;

/**
 * Persistence abstraction for ongoing matches.
 */
public interface MatchStore {
    Optional<OngoingMatchRecord> load(String key);

    void save(OngoingMatchRecord record);

    void delete(String key);
}
