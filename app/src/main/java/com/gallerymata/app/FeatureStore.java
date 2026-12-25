package com.gallerymata.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Embedding cache plus the move journal, which also drives undo and the recent-folder order. */
final class FeatureStore extends SQLiteOpenHelper {
    private static final String DB_NAME = "gallery_mata.db";
    /** Database version that introduced the current embedding model. Older embeddings are discarded. */
    private static final int EMBEDDING_VERSION = 3;
    private static final int FACE_SIZE = 128;

    FeatureStore(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, 4);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        createFeatures(db);
        createFaces(db);
        db.execSQL("CREATE TABLE moves (id INTEGER PRIMARY KEY AUTOINCREMENT, batch_id INTEGER NOT NULL, uri TEXT NOT NULL, old_path TEXT NOT NULL, new_path TEXT NOT NULL, moved_at INTEGER NOT NULL, undone INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX moves_batch_idx ON moves(batch_id, undone)");
    }

    /** The move journal is kept: undo must survive app updates. */
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < EMBEDDING_VERSION) {
            db.execSQL("DROP TABLE IF EXISTS features");
            createFeatures(db);
        }
        if (oldVersion < 4) createFaces(db);
    }

    private static void createFaces(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE faces (uri TEXT PRIMARY KEY, modified INTEGER NOT NULL, vectors BLOB NOT NULL)");
    }

    /** Null when the file was never searched for faces, empty when it has none. */
    List<float[]> faces(String uri, long modified) {
        try (Cursor cursor = getReadableDatabase().query("faces", new String[]{"vectors"},
                "uri=? AND modified=?", new String[]{uri, Long.toString(modified)}, null, null, null)) {
            if (!cursor.moveToFirst()) return null;
            float[] all = toFloats(cursor.getBlob(0));
            List<float[]> result = new ArrayList<>();
            for (int i = 0; i < all.length; i += FACE_SIZE) result.add(Arrays.copyOfRange(all, i, i + FACE_SIZE));
            return result;
        }
    }

    void putFaces(String uri, long modified, List<float[]> faces) {
        ContentValues values = new ContentValues();
        values.put("uri", uri);
        values.put("modified", modified);
        values.put("vectors", toBytes(faces.toArray(new float[0][])));
        getWritableDatabase().insertWithOnConflict("faces", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private static byte[] toBytes(float[]... vectors) {
        int size = 0;
        for (float[] vector : vectors) size += vector.length * 4;
        ByteBuffer buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        for (float[] vector : vectors) for (float value : vector) buffer.putFloat(value);
        return buffer.array();
    }

    private static float[] toFloats(byte[] bytes) {
        float[] result = new float[bytes.length / 4];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(result);
        return result;
    }

    private static void createFeatures(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE features (uri TEXT PRIMARY KEY, modified INTEGER NOT NULL, vector BLOB NOT NULL, tokens TEXT NOT NULL)");
    }

    FeatureRecord get(String uri, long modified) {
        try (Cursor cursor = getReadableDatabase().query(
                "features", new String[]{"vector", "tokens"},
                "uri=? AND modified=?", new String[]{uri, Long.toString(modified)},
                null, null, null)) {
            if (!cursor.moveToFirst()) return null;
            float[] vector = toFloats(cursor.getBlob(0));
            Set<String> tokens = decodeTokens(cursor.getString(1));
            return new FeatureRecord(vector, tokens);
        }
    }

    void put(String uri, long modified, FeatureRecord record) {
        ContentValues values = new ContentValues();
        values.put("uri", uri);
        values.put("modified", modified);
        values.put("vector", toBytes(record.vector));
        values.put("tokens", String.join("\u001F", record.tokens));
        getWritableDatabase().insertWithOnConflict("features", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    long nextBatchId() {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT COALESCE(MAX(batch_id), 0) + 1 FROM moves", null)) {
            return cursor.moveToFirst() ? cursor.getLong(0) : 1L;
        }
    }

    void recordMove(long batchId, String uri, String oldPath, String newPath) {
        ContentValues values = new ContentValues();
        values.put("batch_id", batchId);
        values.put("uri", uri);
        values.put("old_path", oldPath);
        values.put("new_path", newPath);
        values.put("moved_at", System.currentTimeMillis());
        values.put("undone", 0);
        getWritableDatabase().insert("moves", null, values);
    }

    List<MoveRecord> latestUndoBatch() {
        List<MoveRecord> result = new java.util.ArrayList<>();
        long batch = -1;
        try (Cursor c = getReadableDatabase().rawQuery("SELECT MAX(batch_id) FROM moves WHERE undone=0", null)) {
            if (c.moveToFirst() && !c.isNull(0)) batch = c.getLong(0);
        }
        if (batch < 0) return result;
        try (Cursor c = getReadableDatabase().query("moves",
                new String[]{"uri", "old_path", "new_path"}, "batch_id=? AND undone=0",
                new String[]{Long.toString(batch)}, null, null, "id ASC")) {
            while (c.moveToNext()) result.add(new MoveRecord(c.getString(0), c.getString(1), c.getString(2), batch));
        }
        return result;
    }

    void markUndone(long batchId, String uri) {
        ContentValues values = new ContentValues();
        values.put("undone", 1);
        getWritableDatabase().update("moves", values, "batch_id=? AND uri=?",
                new String[]{Long.toString(batchId), uri});
    }

    /** Destination folders of past moves, latest first. */
    List<String> recentDestinations() {
        List<String> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT new_path FROM moves WHERE undone=0 GROUP BY new_path ORDER BY MAX(id) DESC", null)) {
            while (c.moveToNext()) result.add(c.getString(0));
        }
        return result;
    }

    /** Files the user filed into a folder through this app: the best examples of what belongs there. */
    Set<String> filedInto(String path) {
        Set<String> result = new LinkedHashSet<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT uri FROM moves WHERE undone=0 AND new_path=? ORDER BY id DESC LIMIT 100",
                new String[]{path})) {
            while (c.moveToNext()) result.add(c.getString(0));
        }
        return result;
    }

    private static Set<String> decodeTokens(String encoded) {
        if (encoded == null || encoded.trim().isEmpty()) return new HashSet<>();
        return new HashSet<>(Arrays.asList(encoded.split("\u001F", -1)));
    }

    static final class MoveRecord {
        final String uri;
        final String oldPath;
        final String newPath;
        final long batchId;

        MoveRecord(String uri, String oldPath, String newPath, long batchId) {
            this.uri = uri;
            this.oldPath = oldPath;
            this.newPath = newPath;
            this.batchId = batchId;
        }
    }
}
