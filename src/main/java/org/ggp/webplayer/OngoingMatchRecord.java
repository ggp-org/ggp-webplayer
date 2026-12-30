package org.ggp.webplayer;

import java.time.Instant;

/**
 * Immutable representation of an {@code OngoingMatch} Datastore entity.
 */
public record OngoingMatchRecord(
    String key,
    String matchJson,
    String gameJson,
    String myRole,
    Instant updatedAt,
    Instant expireAt,
    int stepCount
) {
    public OngoingMatchRecord(
        String key,
        String matchJson,
        String gameJson,
        String myRole,
        Instant updatedAt,
        Instant expireAt
    ) {
        this(key, matchJson, gameJson, myRole, updatedAt, expireAt, 0);
    }
}
