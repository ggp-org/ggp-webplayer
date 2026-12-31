package org.ggp.webplayer;

import com.google.cloud.Timestamp;
import com.google.cloud.datastore.Blob;
import com.google.cloud.datastore.BlobValue;
import com.google.cloud.datastore.Datastore;
import com.google.cloud.datastore.DatastoreException;
import com.google.cloud.datastore.Entity;
import com.google.cloud.datastore.Key;
import com.google.cloud.datastore.LongValue;
import com.google.cloud.datastore.StringValue;
import com.google.cloud.datastore.Transaction;
import external.JSON.JSONArray;
import external.JSON.JSONObject;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.ggp.cloud.datastore.DatastoreClients;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cloud Datastore persistence for {@code OngoingMatch} entities with {@code expireAt} TTL field.
 * Stores zlib-compressed {@link BlobValue} payloads ({@code matchJSONZlib}, {@code gameJSONZlib})
 * while retaining backwards-compatible reads of legacy uncompressed {@code matchJSON}/{@code gameJSON}.
 */
public final class DatastoreMatchStore implements MatchStore {
    private static final Logger LOG = LoggerFactory.getLogger(DatastoreMatchStore.class);
    public static final String KIND = "OngoingMatch";
    static final String PROP_MATCH_ZLIB = "matchJSONZlib";
    static final String PROP_GAME_ZLIB = "gameJSONZlib";
    static final String PROP_MATCH_LEGACY = "matchJSON";
    static final String PROP_GAME_LEGACY = "gameJSON";
    static final String PROP_LAST_CHOSEN_MOVE = "lastChosenMove";
    private static final int MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024;
    private static final int BUFFER_SIZE = 4096;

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
        return decodeEntity(key, entity);
    }

    @Override
    public void save(OngoingMatchRecord record) {
        Key dsKey = datastore.newKeyFactory().setKind(KIND).newKey(record.key());
        datastore.put(encodeEntity(dsKey, record));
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
            int storedStep = resolveStepCount(existing);
            if (record.stepCount() <= storedStep) {
                tx.rollback();
                return false;
            }
            tx.put(encodeEntity(dsKey, record));
            tx.commit();
            return true;
        } catch (DatastoreException e) {
            if (tx.isActive()) {
                tx.rollback();
            }
            LOG.warn("Failed to save advancing match state for {}: {}", record.key(), e.getMessage());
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

    static Entity encodeEntity(Key dsKey, OngoingMatchRecord record) {
        Instant updated = record.updatedAt() != null ? record.updatedAt() : Instant.now();
        byte[] matchZlib = compressUtf8(record.matchJson());
        byte[] gameZlib = compressUtf8(record.gameJson());
        Entity.Builder builder = Entity.newBuilder(dsKey)
            .set(PROP_MATCH_ZLIB, BlobValue.newBuilder(Blob.copyFrom(matchZlib)).setExcludeFromIndexes(true).build())
            .set(PROP_GAME_ZLIB, BlobValue.newBuilder(Blob.copyFrom(gameZlib)).setExcludeFromIndexes(true).build())
            .set("myRole", record.myRole())
            .set("stepCount", LongValue.newBuilder(record.stepCount()).setExcludeFromIndexes(true).build())
            .set("updatedAt", toTimestamp(updated));
        if (record.lastChosenMove() != null && !record.lastChosenMove().isBlank()) {
            builder.set(PROP_LAST_CHOSEN_MOVE, StringValue.newBuilder(record.lastChosenMove()).setExcludeFromIndexes(true).build());
        }
        if (record.expireAt() != null) {
            builder.set("expireAt", toTimestamp(record.expireAt()));
        }
        return builder.build();
    }

    static Optional<OngoingMatchRecord> decodeEntity(String key, Entity entity) {
        if (entity == null) {
            return Optional.empty();
        }
        String matchJson = readCompressedOrLegacy(entity, PROP_MATCH_ZLIB, PROP_MATCH_LEGACY);
        String gameJson = readCompressedOrLegacy(entity, PROP_GAME_ZLIB, PROP_GAME_LEGACY);
        String myRole = DatastoreClients.getStringOrDefault(entity, "myRole", "");
        if (matchJson.isBlank() || gameJson.isBlank() || myRole.isBlank()) {
            return Optional.empty();
        }
        int stepCount = resolveStepCount(entity, matchJson);
        Instant updatedAt = DatastoreClients.getInstant(entity, "updatedAt").orElse(Instant.now());
        Instant expireAt = DatastoreClients.getInstant(entity, "expireAt").orElse(null);
        String lastChosenMove = DatastoreClients.getStringOrDefault(entity, PROP_LAST_CHOSEN_MOVE, "");
        return Optional.of(new OngoingMatchRecord(key, matchJson, gameJson, myRole, updatedAt, expireAt, stepCount, lastChosenMove));
    }

    private static String readCompressedOrLegacy(Entity entity, String blobProp, String legacyProp) {
        if (entity.contains(blobProp) && !entity.isNull(blobProp)) {
            Blob blob = entity.getBlob(blobProp);
            return decompressUtf8(blob.toByteArray());
        }
        return DatastoreClients.getStringOrDefault(entity, legacyProp, "");
    }

    static byte[] compressUtf8(String input) {
        byte[] inputBytes = (input == null ? "" : input).getBytes(StandardCharsets.UTF_8);
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            deflater.setInput(inputBytes);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(32, inputBytes.length / 4));
            byte[] buf = new byte[BUFFER_SIZE];
            while (!deflater.finished()) {
                int count = deflater.deflate(buf);
                if (count > 0) {
                    out.write(buf, 0, count);
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    static String decompressUtf8(byte[] compressed) {
        if (compressed == null || compressed.length == 0) {
            return "";
        }
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(MAX_DECOMPRESSED_BYTES, Math.max(64, compressed.length * 4)));
            byte[] buf = new byte[BUFFER_SIZE];
            int total = 0;
            while (!inflater.finished()) {
                int count = inflater.inflate(buf);
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw new IllegalArgumentException("Truncated or invalid zlib stream in OngoingMatch");
                    }
                    continue;
                }
                total += count;
                if (total > MAX_DECOMPRESSED_BYTES) {
                    throw new IllegalArgumentException("Decompressed OngoingMatch exceeds " + MAX_DECOMPRESSED_BYTES + " bytes");
                }
                out.write(buf, 0, count);
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (DataFormatException e) {
            throw new IllegalArgumentException("Invalid zlib stream in OngoingMatch", e);
        } finally {
            inflater.end();
        }
    }

    private static int resolveStepCount(Entity entity) {
        if (entity.contains("stepCount") && !entity.isNull("stepCount")) {
            return (int) DatastoreClients.getLongOrDefault(entity, "stepCount", 0L);
        }
        return extractMoveCount(readCompressedOrLegacy(entity, PROP_MATCH_ZLIB, PROP_MATCH_LEGACY));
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
