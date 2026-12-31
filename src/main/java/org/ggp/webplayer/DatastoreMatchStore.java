package org.ggp.webplayer;

import com.google.cloud.Timestamp;
import com.google.cloud.datastore.Datastore;
import com.google.cloud.datastore.DatastoreException;
import com.google.cloud.datastore.Entity;
import com.google.cloud.datastore.Key;
import com.google.cloud.datastore.LongValue;
import com.google.cloud.datastore.StringValue;
import com.google.cloud.datastore.Transaction;
import external.JSON.JSONArray;
import external.JSON.JSONObject;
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
        int stepCount = resolveStepCount(entity, matchJson);
        Instant updatedAt = DatastoreClients.getInstant(entity, "updatedAt").orElse(Instant.now());
        Instant expireAt = DatastoreClients.getInstant(entity, "expireAt").orElse(null);
        return Optional.of(new OngoingMatchRecord(key, matchJson, gameJson, myRole, updatedAt, expireAt, stepCount));
    }

    @Override
    public void save(OngoingMatchRecord record) {
        Key dsKey = datastore.newKeyFactory().setKind(KIND).newKey(record.key());
        datastore.put(buildEntity(dsKey, record));
    }

    @Override
    public boolean saveIfStepAdvances(OngoingMatchRecord record) {
        if (record == null || record.key() == null || record.key().isBlank()) {
            return false;
        }
        Key dsKey = datastore.newKeyFactory().setKind(KIND).newKey(record.key());
        Transaction tx = datastore.newTransaction();
        try {
            Entity existing = tx.get(dsKey);
            if (existing == null) {
                tx.rollback();
                return false;
            }
            int storedStep = resolveStepCount(
                existing,
                DatastoreClients.getStringOrDefault(existing, "matchJSON", "")
            );
            if (record.stepCount() <= storedStep) {
                tx.rollback();
                return false;
            }
            tx.put(buildEntity(dsKey, record));
            tx.commit();
            return true;
        } catch (DatastoreException e) {
            if (tx.isActive()) {
                tx.rollback();
            }
            org.slf4j.LoggerFactory.getLogger(DatastoreMatchStore.class)
                .warn("Failed to save advancing match state for {}: {}", record.key(), e.getMessage());
            return false;
        }
    }

    @Override
    public void delete(String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        Key dsKey = datastore.newKeyFactory().setKind(KIND).newKey(key);
        datastore.delete(dsKey);
    }

    private static Entity buildEntity(Key dsKey, OngoingMatchRecord record) {
        Instant updated = record.updatedAt() != null ? record.updatedAt() : Instant.now();
        Entity.Builder builder = Entity.newBuilder(dsKey)
            .set("matchJSON", StringValue.newBuilder(record.matchJson()).setExcludeFromIndexes(true).build())
            .set("gameJSON", StringValue.newBuilder(record.gameJson()).setExcludeFromIndexes(true).build())
            .set("myRole", record.myRole())
            .set("stepCount", LongValue.newBuilder(record.stepCount()).setExcludeFromIndexes(true).build())
            .set("updatedAt", toTimestamp(updated));
        if (record.expireAt() != null) {
            builder.set("expireAt", toTimestamp(record.expireAt()));
        }
        return builder.build();
    }

    private static int resolveStepCount(Entity entity, String matchJson) {
        if (entity.contains("stepCount") && !entity.isNull("stepCount")) {
            return (int) DatastoreClients.getLongOrDefault(entity, "stepCount", 0L);
        }
        return extractMoveCount(matchJson);
    }

    static int extractMoveCount(String matchJson) {
        if (matchJson == null || matchJson.isBlank()) {
            return 0;
        }
        try {
            JSONArray moves = new JSONObject(matchJson).optJSONArray("moves");
            return moves != null ? moves.length() : 0;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static Timestamp toTimestamp(Instant instant) {
        return Timestamp.ofTimeSecondsAndNanos(instant.getEpochSecond(), instant.getNano());
    }
}
