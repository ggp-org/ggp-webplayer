package org.ggp.webplayer;

import com.google.cloud.Timestamp;
import com.google.cloud.datastore.Datastore;
import com.google.cloud.datastore.Entity;
import com.google.cloud.datastore.Key;
import com.google.cloud.datastore.StringValue;
import java.time.Instant;
import java.util.Optional;
import org.ggp.cloud.datastore.DatastoreClients;

/**
 * Cloud Datastore persistence for {@code OngoingMatch} entities with {@code expireAt} TTL field.
 */
public final class DatastoreMatchStore implements MatchStore {
    public static final String KIND = "OngoingMatch";

    private final Datastore datastore;

    public DatastoreMatchStore(Datastore datastore) {
        this.datastore = datastore;
    }

    @Override
    public Optional<OngoingMatchRecord> load(String key) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        Key dsKey = datastore.newKeyFactory().setKind(KIND).newKey(key);
        Entity entity = datastore.get(dsKey);
        if (entity == null) {
            return Optional.empty();
        }
        String matchJson = DatastoreClients.getStringOrDefault(entity, "matchJSON", "");
        String gameJson = DatastoreClients.getStringOrDefault(entity, "gameJSON", "");
        String myRole = DatastoreClients.getStringOrDefault(entity, "myRole", "");
        if (matchJson.isBlank() || gameJson.isBlank() || myRole.isBlank()) {
            return Optional.empty();
        }
        Instant updatedAt = DatastoreClients.getInstant(entity, "updatedAt").orElse(Instant.now());
        Instant expireAt = DatastoreClients.getInstant(entity, "expireAt").orElse(null);
        return Optional.of(new OngoingMatchRecord(key, matchJson, gameJson, myRole, updatedAt, expireAt));
    }

    @Override
    public void save(OngoingMatchRecord record) {
        Key dsKey = datastore.newKeyFactory().setKind(KIND).newKey(record.key());
        Instant updated = record.updatedAt() != null ? record.updatedAt() : Instant.now();
        Entity.Builder builder = Entity.newBuilder(dsKey)
            .set("matchJSON", StringValue.newBuilder(record.matchJson()).setExcludeFromIndexes(true).build())
            .set("gameJSON", StringValue.newBuilder(record.gameJson()).setExcludeFromIndexes(true).build())
            .set("myRole", record.myRole())
            .set("updatedAt", toTimestamp(updated));
        if (record.expireAt() != null) {
            builder.set("expireAt", toTimestamp(record.expireAt()));
        }
        datastore.put(builder.build());
    }

    @Override
    public void delete(String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        Key dsKey = datastore.newKeyFactory().setKind(KIND).newKey(key);
        datastore.delete(dsKey);
    }

    private static Timestamp toTimestamp(Instant instant) {
        return Timestamp.ofTimeSecondsAndNanos(instant.getEpochSecond(), instant.getNano());
    }
}
