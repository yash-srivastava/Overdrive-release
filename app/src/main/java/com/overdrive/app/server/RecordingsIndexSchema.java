package com.overdrive.app.server;

import java.io.File;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class RecordingsIndexSchema {
    // v5: additive nullable columns parking_session_id / event_cameras /
    // peak_confidence (Parking Intelligence session grouping + camera and
    // confidence filters). Added via ALTER TABLE ADD COLUMN IF NOT EXISTS in
    // ensure(); the v4 identity migration is untouched.
    // v6: SORT_INDEX, created by createIndexes() IF NOT EXISTS (no data migration).
    // v7: nullable deterrent_flags (1 cloud, 2 screen) from the sidecar deterrents[] marks.
    // v8: independent watched-recordings table; survives recording row upserts.
    // v9: per-action cloud deterrent counts, derived from sidecar firing marks.
    // v10: full deterministic list sort index and forward-only newer seek index.
    static final int VERSION = 10;

    // H2 only index-sorts when the index STARTS with the ORDER BY column, so this
    // cannot be folded into idx_rec_available_ts.
    static final String SORT_INDEX = "idx_rec_ts_rank_id";
    static final String NEWER_INDEX = "idx_rec_ts_rank_id_asc";

    private static final String[] LEGACY_COLUMNS = {
        "filename", "abs_path", "type", "camera_id", "ts_ms", "size_bytes",
        "mp4_mtime", "sidecar_mtime", "schema_version", "peak_severity",
        "peak_proximity", "person_count", "vehicle_count", "bike_count",
        "animal_count", "hero_thumb", "actor_classes", "place_short",
        "place_medium", "place_display", "place_country", "place_source",
        "start_lat", "start_lng", "ymd", "storage"
    };

    private RecordingsIndexSchema() {}

    static void ensure(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement()) {
            createMetaTable(statement);
        }
        if (!tableExists(connection, "RECORDINGS")) {
            try (Statement statement = connection.createStatement()) {
                createV4Table(statement);
            }
        } else if (!columnExists(connection, "RECORDINGS", "RECORDING_ID")) {
            migrateV3(connection);
        }
        ensureV5Columns(connection);
        try (Statement statement = connection.createStatement()) {
            createIndexes(statement);
            // Keep watched state separate from the derived recording rows:
            // MERGE/upsert of a sidecar must not reset the watched flag.
            ensureWatchedTable(statement);
            statement.execute("UPDATE recordings SET type = 'replay'"
                    + " WHERE type <> 'replay'"
                    + " AND filename LIKE 'replay\\_%' ESCAPE '\\'");
            statement.execute("MERGE INTO recordings_meta KEY(meta_key) VALUES"
                    + "('schema_version', '" + VERSION + "')");
        }
    }

    static void ensureWatchedTable(Statement statement) throws java.sql.SQLException {
        statement.execute("CREATE TABLE IF NOT EXISTS recordings_watched ("
                + "recording_id VARCHAR(64) PRIMARY KEY, "
                + "size_bytes BIGINT NOT NULL, "
                + "mp4_mtime BIGINT NOT NULL, "
                + "watched_at BIGINT NOT NULL)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_watched_at"
                + " ON recordings_watched(watched_at)");
        statement.execute("CREATE TABLE IF NOT EXISTS recordings_watch_sync ("
                + "id INT PRIMARY KEY, watched_at BIGINT NOT NULL)");
    }

    /**
     * v5 additive columns. Nullable, no defaults required, so existing rows
     * simply read NULL until the next reconcile re-parses their sidecar.
     */
    private static void ensureV5Columns(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement()) {
            if (!columnExists(connection, "RECORDINGS", "PARKING_SESSION_ID")) {
                statement.execute("ALTER TABLE recordings ADD COLUMN IF NOT EXISTS"
                        + " parking_session_id VARCHAR(64)");
            }
            if (!columnExists(connection, "RECORDINGS", "EVENT_CAMERAS")) {
                statement.execute("ALTER TABLE recordings ADD COLUMN IF NOT EXISTS"
                        + " event_cameras VARCHAR(32)");
            }
            if (!columnExists(connection, "RECORDINGS", "PEAK_CONFIDENCE")) {
                statement.execute("ALTER TABLE recordings ADD COLUMN IF NOT EXISTS"
                        + " peak_confidence DOUBLE");
            }
            if (!columnExists(connection, "RECORDINGS", "DETERRENT_FLAGS")) {
                statement.execute("ALTER TABLE recordings ADD COLUMN IF NOT EXISTS"
                        + " deterrent_flags INT");
            }
            if (!columnExists(connection, "RECORDINGS", "CLOUD_DETERRENT_ACTIONS")) {
                statement.execute("ALTER TABLE recordings ADD COLUMN IF NOT EXISTS"
                        + " cloud_deterrent_actions VARCHAR(256)");
                // Reconcile normally skips unchanged sidecars. Make existing cloud
                // clips eligible for a one-time refresh so old indexes can show
                // their recorded action and frequency without a full rescan.
                statement.execute("UPDATE recordings SET sidecar_mtime = 0"
                        + " WHERE deterrent_flags IN (1, 3)");
            }
        }
    }

    private static void migrateV3(Connection connection) throws Exception {
        List<Map<String, Object>> legacyRows = readLegacyRows(connection);
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS recordings_v3_backup");
            statement.execute("ALTER TABLE recordings RENAME TO recordings_v3_backup");
            createV4Table(statement);
            copyLegacyRows(connection, legacyRows);
            statement.execute("DROP TABLE recordings_v3_backup");
            connection.commit();
        } catch (Exception migrationFailure) {
            try {
                connection.rollback();
            } catch (Exception ignored) {
            }
            // This is a derived index; a clean table is safer than a half-migration.
            try (Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS recordings");
                statement.execute("DROP TABLE IF EXISTS recordings_v3_backup");
                createV4Table(statement);
                connection.commit();
            }
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    private static List<Map<String, Object>> readLegacyRows(Connection connection)
            throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT * FROM recordings")) {
            ResultSetMetaData meta = result.getMetaData();
            while (result.next()) {
                Map<String, Object> row = new HashMap<>();
                for (int index = 1; index <= meta.getColumnCount(); index++) {
                    row.put(meta.getColumnLabel(index).toLowerCase(Locale.US),
                            result.getObject(index));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    private static void copyLegacyRows(Connection connection,
                                       List<Map<String, Object>> rows) throws Exception {
        String sql = "INSERT INTO recordings (recording_id, filename, abs_path, root_id,"
                + " volume_id, relative_path, root_rank, is_available,"
                + String.join(", ", LEGACY_COLUMNS).substring(
                        "filename, abs_path, ".length())
                + ") VALUES (" + placeholders(32) + ")";
        try (PreparedStatement insert = connection.prepareStatement(sql)) {
            for (Map<String, Object> legacy : rows) {
                String absolutePath = String.valueOf(legacy.get("abs_path"));
                RecordingIdentity identity = RecordingIdentity.fromPath(absolutePath);
                int parameter = 1;
                insert.setString(parameter++, identity.recordingId);
                insert.setObject(parameter++, legacy.get("filename"));
                insert.setString(parameter++, absolutePath);
                insert.setString(parameter++, identity.rootId);
                insert.setString(parameter++, identity.volumeId);
                insert.setString(parameter++, identity.relativePath);
                insert.setInt(parameter++, 100);
                insert.setBoolean(parameter++, new File(absolutePath).isFile());
                for (int index = 2; index < LEGACY_COLUMNS.length; index++) {
                    insert.setObject(parameter++, legacy.get(LEGACY_COLUMNS[index]));
                }
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static void createV4Table(Statement statement) throws Exception {
        statement.execute(
            "CREATE TABLE IF NOT EXISTS recordings (" +
            "  recording_id    VARCHAR(64) PRIMARY KEY," +
            "  filename        VARCHAR(256) NOT NULL," +
            "  abs_path        VARCHAR(768) NOT NULL," +
            "  root_id         VARCHAR(64) NOT NULL," +
            "  volume_id       VARCHAR(128) NOT NULL," +
            "  relative_path   VARCHAR(768) NOT NULL," +
            "  root_rank       INT NOT NULL DEFAULT 100," +
            "  is_available    BOOLEAN NOT NULL DEFAULT TRUE," +
            "  type            VARCHAR(16) NOT NULL," +
            "  camera_id       INT DEFAULT 0," +
            "  ts_ms           BIGINT NOT NULL," +
            "  size_bytes      BIGINT NOT NULL DEFAULT 0," +
            "  mp4_mtime       BIGINT NOT NULL DEFAULT 0," +
            "  sidecar_mtime   BIGINT NOT NULL DEFAULT 0," +
            "  schema_version  INT DEFAULT 0," +
            "  peak_severity   VARCHAR(16)," +
            "  peak_proximity  VARCHAR(16)," +
            "  person_count    INT DEFAULT 0," +
            "  vehicle_count   INT DEFAULT 0," +
            "  bike_count      INT DEFAULT 0," +
            "  animal_count    INT DEFAULT 0," +
            "  hero_thumb      VARCHAR(256)," +
            "  actor_classes   VARCHAR(256)," +
            "  place_short     VARCHAR(128)," +
            "  place_medium    VARCHAR(192)," +
            "  place_display   VARCHAR(256)," +
            "  place_country   VARCHAR(8)," +
            "  place_source    VARCHAR(32)," +
            "  start_lat       DOUBLE," +
            "  start_lng       DOUBLE," +
            "  ymd             VARCHAR(10)," +
            "  storage         VARCHAR(16)," +
            "  parking_session_id VARCHAR(64)," +
            "  event_cameras   VARCHAR(32)," +
            "  peak_confidence DOUBLE," +
            "  deterrent_flags INT," +
            "  cloud_deterrent_actions VARCHAR(256)," +
            "  UNIQUE(volume_id, relative_path)" +
            ")"
        );
    }

    private static void createIndexes(Statement statement) throws Exception {
        statement.execute("CREATE INDEX IF NOT EXISTS idx_rec_available_ts"
                + " ON recordings(is_available, ts_ms DESC)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_rec_filename_rank"
                + " ON recordings(filename, is_available, root_rank, ts_ms DESC)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_rec_root_id"
                + " ON recordings(root_id)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_rec_type_ts"
                + " ON recordings(type, ts_ms DESC)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_rec_ymd ON recordings(ymd)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_rec_place ON recordings(place_short)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_rec_country ON recordings(place_country)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_rec_severity ON recordings(peak_severity)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_rec_storage ON recordings(storage)");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_rec_parking"
                + " ON recordings(parking_session_id)");
        // The old two-column index cannot satisfy the stable id tie-break.
        // Replace it only after the new index exists, so an interrupted
        // upgrade never leaves the list without a usable sort index.
        statement.execute("CREATE INDEX IF NOT EXISTS " + SORT_INDEX
                + " ON recordings(ts_ms DESC, root_rank ASC, recording_id ASC)");
        // H2 cannot traverse a descending index backwards for the newer seek.
        statement.execute("CREATE INDEX IF NOT EXISTS " + NEWER_INDEX
                + " ON recordings(ts_ms ASC, root_rank DESC, recording_id DESC)");
        statement.execute("DROP INDEX IF EXISTS idx_rec_ts_rank");
    }

    /** Every index {@link #createIndexes} creates. PK and UNIQUE constraint indexes are not here. */
    private static final String[] SECONDARY_INDEXES = {
        "idx_rec_available_ts", "idx_rec_filename_rank", "idx_rec_root_id", "idx_rec_type_ts",
        "idx_rec_ymd", "idx_rec_place", "idx_rec_country", "idx_rec_severity", "idx_rec_storage",
        "idx_rec_parking", SORT_INDEX, NEWER_INDEX,
    };

    /** Rebuilds the secondary indexes of recordings from its rows (an index that lost a row's entry). */
    static void rebuildSecondaryIndexes(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement()) {
            for (String index : SECONDARY_INDEXES) statement.execute("DROP INDEX IF EXISTS " + index);
            createIndexes(statement);
        }
    }

    /** True when {@link #SORT_INDEX} exists; gate for the USE INDEX hint. */
    static boolean sortIndexExists(Connection connection) {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES"
                        + " WHERE TABLE_NAME = ? AND INDEX_NAME = ?")) {
            ps.setString(1, "RECORDINGS");
            ps.setString(2, SORT_INDEX.toUpperCase(Locale.US));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        } catch (Exception e) {
            return false;
        }
    }

    private static void createMetaTable(Statement statement) throws Exception {
        statement.execute("CREATE TABLE IF NOT EXISTS recordings_meta ("
                + "meta_key VARCHAR(64) PRIMARY KEY, meta_value VARCHAR(256))");
    }

    private static boolean tableExists(Connection connection, String table) throws Exception {
        DatabaseMetaData meta = connection.getMetaData();
        try (ResultSet result = meta.getTables(null, null, table, new String[]{"TABLE"})) {
            return result.next();
        }
    }

    private static boolean columnExists(Connection connection, String table, String column)
            throws Exception {
        DatabaseMetaData meta = connection.getMetaData();
        try (ResultSet result = meta.getColumns(null, null, table, column)) {
            return result.next();
        }
    }

    private static String placeholders(int count) {
        StringBuilder sql = new StringBuilder();
        for (int index = 0; index < count; index++) {
            if (index > 0) sql.append(',');
            sql.append('?');
        }
        return sql.toString();
    }
}
