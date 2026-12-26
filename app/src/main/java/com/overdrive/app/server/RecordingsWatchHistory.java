package com.overdrive.app.server;

import com.overdrive.app.logging.DaemonLogger;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;

/** User-owned history, independent of the rebuildable recordings index. */
final class RecordingsWatchHistory {
    private static final DaemonLogger logger = DaemonLogger.getInstance("RecordingsIndex");
    private static final String SELECT = "SELECT recording_id, size_bytes, mp4_mtime, watched_at"
            + " FROM recordings_watched";
    private static final String MERGE = "MERGE INTO recordings_watched"
            + " (recording_id, size_bytes, mp4_mtime, watched_at)"
            + " KEY(recording_id) VALUES (?, ?, ?, ?)";

    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final String url;
    private Connection history;
    private long lastAttemptNanos;
    private boolean restoreAttempted;
    private boolean validateOnRetry;
    private long latestRevision;

    RecordingsWatchHistory(String url) {
        this.url = url;
    }

    // All calls run under the index monitor. History failure is not index failure.
    void restore(Connection index) {
        close();
        lastAttemptNanos = System.nanoTime();
        restoreAttempted = true;
        try {
            long indexLatest = latest(index);
            latestRevision = Math.max(latestRevision, indexLatest);
            Long indexWatermark = watermark(index);
            if (indexWatermark != null) latestRevision = Math.max(latestRevision, indexWatermark);
            long historyLatest = openHistory();
            long through = Math.max(indexLatest, historyLatest);
            latestRevision = Math.max(latestRevision, through);
            Long historyWatermark = watermark(history);
            if (historyWatermark != null) latestRevision = Math.max(latestRevision, historyWatermark);
            // A watermark is only a high-water mark, not proof that the newest row survived.
            // Reconcile both stores fully if either table's latest row is behind its marker.
            boolean indexBehind = indexWatermark != null && indexLatest < indexWatermark;
            boolean historyBehind = historyWatermark != null && historyLatest < historyWatermark;
            Long cutoff = indexWatermark == null || historyWatermark == null
                    || indexBehind || historyBehind
                    ? null : Math.min(indexWatermark, historyWatermark);
            if (cutoff != null && through <= cutoff) return;

            // Import outage marks first; on ties retain the durable revision.
            copy(index, history, cutoff, true);
            copy(history, index, cutoff, false);
            advanceWatermark(history, through);
            sync(history);
            advanceWatermark(index, through);
            sync(index);
        } catch (Exception e) {
            unavailable(e);
        }
    }

    void retryRestore(Connection index) {
        if (restoreAttempted && history == null
                && System.nanoTime() - lastAttemptNanos >= RETRY_NANOS) {
            restore(index);
        }
    }

    private long openHistory() throws SQLException {
        try {
            return openAndEnsure();
        } catch (SQLException e) {
            close();
            // Do not move files for lock, disk-full, or generic I/O errors.
            if (!com.overdrive.app.storage.H2StoreSalvage.isCorruption(e) || !url.startsWith("jdbc:h2:file:")) throw e;
            String path = url.substring("jdbc:h2:file:".length()).split(";", 2)[0];
            String backup = ".corrupt-" + System.nanoTime();
            logger.warn("Corrupt watch history; preserving artifacts and restoring from index");
            for (String suffix : new String[]{".mv.db", ".mv.db.tmp", ".h2.db",
                    ".newFile", ".tempFile"}) {
                File artifact = new File(path + suffix);
                if (artifact.exists() && (!artifact.isFile()
                        || !artifact.renameTo(new File(path + suffix + backup)))) {
                    throw new SQLException("Cannot preserve corrupt watch history: " + artifact, e);
                }
            }
            return openAndEnsure();
        }
    }

    private long openAndEnsure() throws SQLException {
        history = DriverManager.getConnection(url, "sa", "");
        try (Statement st = history.createStatement()) {
            RecordingsIndexSchema.ensureWatchedTable(st);
        }
        // Do not read the entire history on every boot. Validate all pages on
        // first import or after a corruption error in a later history operation.
        if (validateOnRetry || watermark(history) == null) {
            try (Statement st = history.createStatement(); ResultSet rows = st.executeQuery(SELECT)) {
                while (rows.next()) {
                    rows.getString(1);
                    rows.getLong(2);
                    rows.getLong(3);
                    rows.getLong(4);
                }
            }
        }
        long latest = latest(history);
        validateOnRetry = false;
        return latest;
    }

    private void unavailable(Exception e) {
        if (com.overdrive.app.storage.H2StoreSalvage.isCorruption(e)) {
            validateOnRetry = true;
        }
        close();
        lastAttemptNanos = System.nanoTime();
        logger.warn("Watch history unavailable; using recordings index: " + e.getMessage());
    }

    void save(Connection index, String id, long size, long mtime) throws SQLException {
        // Order revisions across all IDs, including clock rollback. A mark
        // made during an outage must be newer than the last shared watermark.
        long now = Math.max(System.currentTimeMillis(), latestRevision + 1);
        latestRevision = now;
        if (history != null) {
            try {
                merge(history, id, size, mtime, now);
                sync(history);
            } catch (SQLException e) {
                unavailable(e);
            }
        }
        merge(index, id, size, mtime, now);
        // In degraded mode the index is the only acknowledged durable copy.
        if (history == null) sync(index);
    }

    private static void merge(Connection target, String id, long size, long mtime, long at)
            throws SQLException {
        try (PreparedStatement ps = target.prepareStatement(MERGE)) {
            bind(ps, id, size, mtime, at);
            ps.executeUpdate();
        }
    }

    private static void bind(PreparedStatement ps, String id, long size, long mtime, long at)
            throws SQLException {
        ps.setString(1, id);
        ps.setLong(2, size);
        ps.setLong(3, mtime);
        ps.setLong(4, at);
    }

    private static long latest(Connection source) throws SQLException {
        try (Statement st = source.createStatement(); ResultSet row = st.executeQuery(
                "SELECT MAX(watched_at) FROM recordings_watched")) {
            row.next();
            return row.getLong(1);
        }
    }

    private static Long watermark(Connection source) throws SQLException {
        try (Statement st = source.createStatement(); ResultSet row = st.executeQuery(
                "SELECT watched_at FROM recordings_watch_sync WHERE id = 1")) {
            return row.next() ? row.getLong(1) : null;
        }
    }

    private static void advanceWatermark(Connection target, long at) throws SQLException {
        try (PreparedStatement ps = target.prepareStatement(
                "MERGE INTO recordings_watch_sync KEY(id) VALUES (1, ?)")) {
            ps.setLong(1, at);
            ps.executeUpdate();
        }
    }

    private static void copy(Connection source, Connection target, Long cutoff,
                             boolean preferTargetOnTie) throws SQLException {
        target.setAutoCommit(false);
        try (PreparedStatement read = source.prepareStatement(
                     cutoff == null ? SELECT : SELECT + " WHERE watched_at > ?");
             PreparedStatement write = target.prepareStatement(MERGE);
             PreparedStatement exists = target.prepareStatement(
                     "SELECT size_bytes, mp4_mtime, watched_at FROM recordings_watched"
                             + " WHERE recording_id = ?")) {
            if (cutoff != null) read.setLong(1, cutoff);
            int pending = 0;
            try (ResultSet rows = read.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString(1);
                    long size = rows.getLong(2);
                    long mtime = rows.getLong(3);
                    long at = rows.getLong(4);
                    exists.setString(1, id);
                    try (ResultSet match = exists.executeQuery()) {
                        if (match.next()) {
                            long targetAt = match.getLong(3);
                            boolean sameFile = match.getLong(1) == size && match.getLong(2) == mtime;
                            if (targetAt > at || (targetAt == at && (preferTargetOnTie || sameFile))) {
                                continue;
                            }
                        }
                    }
                    bind(write, id, size, mtime, at);
                    write.addBatch();
                    if (++pending == 500) {
                        write.executeBatch();
                        pending = 0;
                    }
                }
            }
            if (pending > 0) write.executeBatch();
            target.commit();
        } catch (SQLException e) {
            target.rollback();
            throw e;
        } finally {
            target.setAutoCommit(true);
        }
    }

    private static void sync(Connection target) throws SQLException {
        try (Statement st = target.createStatement()) {
            st.execute("CHECKPOINT SYNC");
        }
    }

    void close() {
        if (history == null) return;
        try {
            history.close();
        } catch (SQLException e) {
            logger.warn("Watch history close failed: " + e.getMessage());
        } finally {
            history = null;
        }
    }
}
