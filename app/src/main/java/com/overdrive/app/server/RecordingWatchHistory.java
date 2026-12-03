package com.overdrive.app.server;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** Durable user state, independent of the disposable recordings index. */
final class RecordingWatchHistory {
    private static final String COLUMNS = "recording_id, size_bytes, mp4_mtime, watched_at";
    private static final String MERGE = "MERGE INTO recordings_watched (" + COLUMNS
            + ") KEY(recording_id) VALUES (?, ?, ?, ?)";
    private final String jdbcUrl;

    RecordingWatchHistory(String jdbcUrl) {
        this.jdbcUrl = jdbcUrl;
    }

    private Connection open() throws SQLException {
        Connection history = DriverManager.getConnection(jdbcUrl, "sa", "");
        try (Statement statement = history.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS recordings_watched ("
                    + "recording_id VARCHAR(64) PRIMARY KEY, size_bytes BIGINT NOT NULL, "
                    + "mp4_mtime BIGINT NOT NULL, watched_at BIGINT NOT NULL)");
            return history;
        } catch (SQLException e) {
            history.close();
            throw e;
        }
    }

    /** Import older index-only history without overwriting a durable revision. */
    void importLegacy(Connection index) throws SQLException {
        try (Connection history = open()) {
            copy(index, history, false);
        }
    }

    /** Keep the existing indexed joins for List, Timeline and playlist queries. */
    void restore(Connection index) throws SQLException {
        try (Connection history = open()) {
            copy(index, history, false);
            copy(history, index, true);
        }
    }

    void save(String id, long size, long mtime, long watchedAt) throws SQLException {
        try (Connection history = open(); PreparedStatement save = history.prepareStatement(MERGE)) {
            save.setString(1, id);
            save.setLong(2, size);
            save.setLong(3, mtime);
            save.setLong(4, watchedAt);
            save.executeUpdate();
            sync(history);
        }
    }

    private static void copy(Connection source, Connection target, boolean overwrite)
            throws SQLException {
        String existsSql = "SELECT 1 FROM recordings_watched WHERE recording_id = ?"
                + (overwrite ? " AND size_bytes = ? AND mp4_mtime = ? AND watched_at = ?" : "");
        int pending = 0;
        boolean changed = false;
        try (Statement read = source.createStatement();
             ResultSet rows = read.executeQuery("SELECT " + COLUMNS + " FROM recordings_watched");
             PreparedStatement exists = target.prepareStatement(existsSql);
             PreparedStatement write = target.prepareStatement(MERGE)) {
            while (rows.next()) {
                exists.setString(1, rows.getString(1));
                if (overwrite) {
                    for (int i = 2; i <= 4; i++) exists.setLong(i, rows.getLong(i));
                }
                try (ResultSet match = exists.executeQuery()) {
                    if (match.next()) continue;
                }
                write.setString(1, rows.getString(1));
                for (int i = 2; i <= 4; i++) write.setLong(i, rows.getLong(i));
                write.addBatch();
                changed = true;
                if (++pending == 500) {
                    write.executeBatch();
                    pending = 0;
                }
            }
            if (pending != 0) write.executeBatch();
        }
        if (changed) sync(target);
    }

    private static void sync(Connection connection) throws SQLException {
        try (Statement sync = connection.createStatement()) {
            sync.execute("CHECKPOINT SYNC");
        }
    }
}
