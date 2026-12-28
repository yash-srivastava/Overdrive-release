package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.List;

public class RecordingsIndexVolumeMutationTest {
    private Connection connection;
    private RecordingsIndex index;
    private Path historyPath;

    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @After
    public void closeConnection() throws Exception {
        if (index != null) index.close();
        if (connection != null) connection.close();
    }

    @Test
    public void duplicateFilenamesCanBeQueriedAndDeletedByPath() throws Exception {
        RecordingsIndex index = newIndex("mutations");
        Path firstDir = Files.createTempDirectory("recordings-volume-a");
        Path secondDir = Files.createTempDirectory("recordings-volume-b");
        File first = write(firstDir.resolve("cam_20260810_120000.mp4"));
        File second = write(secondDir.resolve("cam_20260810_120000.mp4"));

        assertTrue(index.upsert(first));
        assertTrue(index.upsert(second));
        assertEquals(2, index.queryCount(new RecordingsIndex.Filter()));

        List<JSONObject> rows = index.queryRecordings(new RecordingsIndex.Filter(), 10, 0);
        assertEquals(2, rows.size());
        assertEquals(rows.get(0).getString("filename"), rows.get(1).getString("filename"));
        assertNotEquals(rows.get(0).getString("id"), rows.get(1).getString("id"));
        assertTrue(rows.get(0).getString("videoUrl").startsWith("/video/id/"));
        assertTrue(rows.get(0).getString("thumbnailUrl").startsWith("/thumb/id/"));
        assertTrue(rows.get(0).getString("deleteUrl").startsWith("/api/recordings/id/"));

        String firstId = RecordingIdentity.fromFile(first).recordingId;
        RecordingsIndex.RecordingRef exact = index.resolveById(firstId);
        assertEquals(first.getAbsolutePath(), exact.absolutePath);

        assertTrue(index.removeByPath(first.getAbsolutePath()));
        assertEquals(1, index.queryCount(new RecordingsIndex.Filter()));
        assertFalse(index.containsPath(first.getAbsolutePath()));
        assertTrue(index.containsPath(second.getAbsolutePath()));
    }

    @Test
    public void offlineRowsArePreservedButHiddenFromQueriesAndStats() throws Exception {
        RecordingsIndex index = newIndex("offline");
        Path firstDir = Files.createTempDirectory("recordings-online");
        Path secondDir = Files.createTempDirectory("recordings-offline");
        File online = write(firstDir.resolve("event_20260810_120000.mp4"));
        File offline = write(secondDir.resolve("event_20260810_120001.mp4"));
        assertTrue(index.upsert(online));
        assertTrue(index.upsert(offline));

        String offlineId = RecordingIdentity.fromFile(offline).recordingId;
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE recordings SET is_available=FALSE WHERE recording_id=?")) {
            update.setString(1, offlineId);
            update.executeUpdate();
        }

        assertEquals(1, index.queryCount(new RecordingsIndex.Filter()));
        assertEquals(1, index.queryRecordings(new RecordingsIndex.Filter(), 10, 0).size());
        RecordingsIndex.Stats stats = index.queryStats();
        assertEquals(1L, stats.sentryCount);
        assertEquals(1, index.countRowsUnderRoots(Arrays.asList(
                firstDir.toString(), secondDir.toString())));
        try (PreparedStatement count = connection.prepareStatement(
                "SELECT COUNT(*) FROM recordings")) {
            try (java.sql.ResultSet result = count.executeQuery()) {
                assertTrue(result.next());
                assertEquals(2, result.getInt(1));
            }
        }
    }

    @Test
    public void watchedStateIsSharedButDoesNotFollowAReplacement() throws Exception {
        RecordingsIndex index = newIndex("watched");
        Path dir = Files.createTempDirectory("recordings-watched");
        File file = write(dir.resolve("event_20260810_120000.mp4"));
        assertTrue(index.upsert(file));
        RecordingsIndex.Filter filter = new RecordingsIndex.Filter();
        JSONObject before = index.queryRecordings(filter, 10, 0).get(0);
        String id = before.getString("id");
        long size = before.getLong("size");
        long mtime = before.getLong("mp4Mtime");
        assertFalse(before.getBoolean("watched"));
        assertTrue(index.markWatched(id, size, mtime));
        assertTrue(index.queryRecordings(filter, 10, 0).get(0).getBoolean("watched"));

        // Same path/id but a different physical clip must start unwatched.
        Files.write(file.toPath(), "replacement video".getBytes(StandardCharsets.UTF_8));
        assertTrue(index.upsert(file));
        JSONObject replacement = index.queryRecordings(filter, 10, 0).get(0);
        assertEquals(id, replacement.getString("id"));
        assertFalse(replacement.getBoolean("watched"));
        assertFalse(index.markWatched(id, size, mtime));
        assertTrue(index.markWatched(id, replacement.getLong("size"),
                replacement.getLong("mp4Mtime")));
        assertTrue(index.queryRecordings(filter, 10, 0).get(0).getBoolean("watched"));
    }

    @Test
    public void playlistSeeksAcrossSkippedRowsAndResumesFromUnwatchedEdge() throws Exception {
        RecordingsIndex index = newIndex("playlist");
        Path dir = Files.createTempDirectory("recordings-playlist");
        for (String name : Arrays.asList("event_20260810_120000.mp4", "dvr_p_20260810_120001.mp4",
                "cam_20260810_120002.mp4", "event_20260810_120003.mp4",
                "proximity_20260810_120004.mp4", "event_20260810_120005.mp4")) {
            assertTrue(index.upsert(write(dir.resolve(name))));
        }
        RecordingsIndex.Filter filter = new RecordingsIndex.Filter();
        List<JSONObject> rows = index.queryRecordings(filter, 10, 0);
        JSONObject oldest = rows.get(5);
        JSONObject newest = rows.get(0);
        assertTrue(index.markWatched(oldest.getString("id"), oldest.getLong("size"),
                oldest.getLong("mp4Mtime")));
        Set<String> skipped = new HashSet<>(Arrays.asList("dvr_p", "cam_"));
        RecordingsIndex.AdjacentResult resume = index.queryPlaylistRecording(filter, null,
                -1, true, false, skipped);
        assertEquals(RecordingsIndex.AdjacentResult.Status.FOUND, resume.status);
        assertEquals(rows.get(2).getString("id"), resume.recording.getString("id"));
        assertEquals(2, index.positionOfRecording(filter, resume.recording));
        assertEquals(newest.getString("id"), index.queryPlaylistRecording(filter, null,
                1, true, false, skipped).recording.getString("id"));
        assertEquals(rows.get(1).getString("id"), index.queryPlaylistRecording(filter,
                resume.recording.getString("id"), -1, false, true, skipped).recording.getString("id"));
        assertEquals(RecordingsIndex.AdjacentResult.Status.END, index.queryPlaylistRecording(filter,
                resume.recording.getString("id"), 1, false, true, skipped).status);
        // The anchor need not itself match the playlist. Manual navigation is unfiltered.
        assertEquals(rows.get(4).getString("id"), index.queryAdjacentRecording(filter,
                oldest.getString("id"), -1).recording.getString("id"));
        skipped.add("event_");
        assertEquals(rows.get(1).getString("id"), index.queryPlaylistRecording(filter, null,
                -1, true, false, skipped).recording.getString("id"));
        filter.type = "sentry";
        assertEquals(RecordingsIndex.AdjacentResult.Status.END, index.queryPlaylistRecording(filter,
                null, -1, true, false, skipped).status);
        // Same ID with a replaced file is once again eligible for resume.
        File replacement = dir.resolve(oldest.getString("filename")).toFile();
        Files.write(replacement.toPath(), "replacement video".getBytes(StandardCharsets.UTF_8));
        assertTrue(index.upsert(replacement));
        assertEquals(oldest.getString("id"), index.queryPlaylistRecording(filter, null,
                -1, true, false, Collections.emptySet()).recording.getString("id"));
    }

    @Test
    public void playlistSkipsPoweredOnAndParkedDvrIndependently() throws Exception {
        RecordingsIndex index = newIndex("playlist-dvr");
        Path dir = Files.createTempDirectory("recordings-playlist-dvr");
        for (String name : Arrays.asList("dvr_20260810_120000.mp4",
                "dvr_p_20260810_120001.mp4", "event_20260810_120002.mp4")) {
            assertTrue(index.upsert(write(dir.resolve(name))));
        }
        RecordingsIndex.Filter filter = new RecordingsIndex.Filter();
        List<JSONObject> rows = index.queryRecordings(filter, 10, 0);
        String poweredOn = rows.get(2).getString("id");
        String parked = rows.get(1).getString("id");
        JSONObject event = rows.get(0);
        String newest = event.getString("id");
        assertTrue(index.markWatched(newest, event.getLong("size"), event.getLong("mp4Mtime")));

        Set<String> skipOn = Collections.singleton("dvr_");
        Set<String> skipParked = Collections.singleton("dvr_p");
        Set<String> skipBoth = new HashSet<>(Arrays.asList("dvr_", "dvr_p"));
        assertEquals(poweredOn, index.queryPlaylistRecording(filter, null,
                -1, true, false, Collections.emptySet()).recording.getString("id"));
        for (int step : new int[] {-1, 1}) {
            assertEquals(parked, index.queryPlaylistRecording(filter, null,
                    step, true, false, skipOn).recording.getString("id"));
            assertEquals(poweredOn, index.queryPlaylistRecording(filter, null,
                    step, true, false, skipParked).recording.getString("id"));
            assertEquals(RecordingsIndex.AdjacentResult.Status.END, index.queryPlaylistRecording(
                    filter, null, step, true, false, skipBoth).status);
        }
        assertEquals(parked, index.queryPlaylistRecording(filter, newest,
                1, false, false, skipOn).recording.getString("id"));
        assertEquals(poweredOn, index.queryPlaylistRecording(filter, newest,
                1, false, false, skipParked).recording.getString("id"));
        assertEquals(parked, index.queryPlaylistRecording(filter, poweredOn,
                -1, false, false, skipOn).recording.getString("id"));
        assertEquals(RecordingsIndex.AdjacentResult.Status.END, index.queryPlaylistRecording(
                filter, newest, 1, false, false, skipBoth).status);
        assertEquals(poweredOn, index.queryAdjacentRecording(filter, parked, 1)
                .recording.getString("id"));
        assertEquals(3, index.queryCount(filter));
    }

    @Test
    public void watchedHistorySurvivesRestartAndAnEmptyRebuiltIndex() throws Exception {
        RecordingsIndex index = newIndex("history_before");
        Path dir = Files.createTempDirectory("recordings-history");
        File old = write(dir.resolve("event_20260810_120000.mp4"));
        File recent = write(dir.resolve("event_20260813_120000.mp4"));
        File newClip = write(dir.resolve("event_20260814_120000.mp4"));
        assertTrue(index.upsert(old));
        assertTrue(index.upsert(recent));
        // A mark made by the previous version, before the independent store existed.
        JSONObject legacy = index.queryRecordings(new RecordingsIndex.Filter(), 10, 0).get(1);
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO recordings_watched VALUES (?, ?, ?, 1)")) {
            insert.setString(1, legacy.getString("id"));
            insert.setLong(2, legacy.getLong("size"));
            insert.setLong(3, legacy.getLong("mp4Mtime"));
            insert.executeUpdate();
        }
        index.close();
        index = openIndex("history_before", historyPath);
        RecordingsIndex.Filter filter = new RecordingsIndex.Filter();
        assertTrue(index.queryRecordings(filter, 10, 0).get(1).getBoolean("watched"));
        JSONObject marked = index.queryRecordings(filter, 10, 0).get(0);
        assertTrue(index.markWatched(marked.getString("id"), marked.getLong("size"),
                marked.getLong("mp4Mtime")));

        // A completely new index represents the recovery/wipe path.
        index.close();
        index = openIndex("history_after", historyPath);
        assertTrue(index.upsert(old));
        assertTrue(index.upsert(recent));
        assertTrue(index.upsert(newClip));
        List<JSONObject> rows = index.queryRecordings(filter, 10, 0);
        assertFalse(rows.get(0).getBoolean("watched"));
        assertTrue(rows.get(1).getBoolean("watched"));
        assertTrue(rows.get(2).getBoolean("watched"));
        assertEquals(rows.get(0).getString("id"), index.queryPlaylistRecording(filter, null,
                -1, true, false, Collections.emptySet()).recording.getString("id"));

        Files.write(old.toPath(), "replacement video".getBytes(StandardCharsets.UTF_8));
        assertTrue(index.upsert(old));
        assertEquals(legacy.getString("id"), index.queryPlaylistRecording(filter, null,
                -1, true, false, Collections.emptySet()).recording.getString("id"));
    }

    @Test
    public void watchedClipStaysWatchedWhenTheCardReportsAnotherFileTime() throws Exception {
        RecordingsIndex index = newIndex("rounded_time");
        File file = write(temporaryFolder.newFolder("rounded").toPath().resolve(
                "event_20260810_120000.mp4"));
        long written = 1_786_363_201_000L;
        assertTrue(file.setLastModified(written));
        assertTrue(index.upsert(file));
        RecordingsIndex.Filter filter = new RecordingsIndex.Filter();
        JSONObject row = index.queryRecordings(filter, 10, 0).get(0);
        assertTrue(index.markWatched(row.getString("id"), row.getLong("size"),
                row.getLong("mp4Mtime")));

        // Mounted again after a restart (2 s steps), then read with summer time on.
        for (long time : new long[]{written - 1_000L, written - 3_600_000L}) {
            assertTrue(file.setLastModified(time));
            assertTrue(index.upsert(file));
            assertEquals(time, index.queryRecordings(filter, 10, 0).get(0).getLong("mp4Mtime"));
            assertTrue(index.queryRecordings(filter, 10, 0).get(0).getBoolean("watched"));
            assertEquals(RecordingsIndex.AdjacentResult.Status.END, index.queryPlaylistRecording(filter,
                    null, -1, true, false, Collections.emptySet()).status);
        }
        // A page loaded before the restart still sends the old time.
        assertTrue(index.markWatched(row.getString("id"), row.getLong("size"),
                row.getLong("mp4Mtime")));
    }

    @Test
    public void staleIndexCannotOverwriteTheDurableFileRevision() throws Exception {
        RecordingsIndex index = newIndex("stale_mirror");
        File file = write(Files.createTempDirectory("recordings-stale").resolve(
                "event_20260810_120000.mp4"));
        assertTrue(index.upsert(file));
        RecordingsIndex.Filter filter = new RecordingsIndex.Filter();
        JSONObject old = index.queryRecordings(filter, 10, 0).get(0);
        assertTrue(index.markWatched(old.getString("id"), old.getLong("size"),
                old.getLong("mp4Mtime")));
        Files.write(file.toPath(), "replacement video".getBytes(StandardCharsets.UTF_8));
        assertTrue(index.upsert(file));
        JSONObject replacement = index.queryRecordings(filter, 10, 0).get(0);
        assertTrue(index.markWatched(replacement.getString("id"), replacement.getLong("size"),
                replacement.getLong("mp4Mtime")));
        // Simulate a crash after the durable write but before updating the index.
        try (PreparedStatement stale = connection.prepareStatement(
                "UPDATE recordings_watched SET size_bytes = ?, mp4_mtime = ? WHERE recording_id = ?")) {
            stale.setLong(1, old.getLong("size"));
            stale.setLong(2, old.getLong("mp4Mtime"));
            stale.setString(3, old.getString("id"));
            stale.executeUpdate();
        }
        index.close();
        index = openIndex("stale_mirror", historyPath);
        assertTrue(index.queryRecordings(filter, 10, 0).get(0).getBoolean("watched"));
        assertEquals(RecordingsIndex.AdjacentResult.Status.END, index.queryPlaylistRecording(filter,
                null, -1, true, false, Collections.emptySet()).status);
    }

    @Test
    public void historyOutageKeepsIndexUsableAndRetryImportsNewerFallbackMarks() throws Exception {
        RecordingsIndex index = newIndex("history_outage");
        File file = write(temporaryFolder.newFolder("clips").toPath().resolve(
                "event_20260810_120000.mp4"));
        assertTrue(index.upsert(file));
        RecordingsIndex.Filter filter = new RecordingsIndex.Filter();
        JSONObject old = index.queryRecordings(filter, 10, 0).get(0);
        assertTrue(index.markWatched(old.getString("id"), old.getLong("size"),
                old.getLong("mp4Mtime")));
        index.close();

        // A regular file in place of the parent directory makes opening fail,
        // without deleting the previously durable history.
        Path parent = historyPath.getParent();
        Path saved = parent.resolveSibling("saved-history");
        Files.move(parent, saved);
        Files.write(parent, new byte[]{1});
        index = openIndex("history_outage", historyPath);
        assertTrue(index.isAvailable());
        assertTrue(index.queryRecordings(filter, 10, 0).get(0).getBoolean("watched"));
        Files.write(file.toPath(), "replacement video".getBytes(StandardCharsets.UTF_8));
        assertTrue(index.upsert(file));
        JSONObject replacement = index.queryRecordings(filter, 10, 0).get(0);
        assertFalse(replacement.getBoolean("watched"));
        assertTrue(index.markWatched(replacement.getString("id"), replacement.getLong("size"),
                replacement.getLong("mp4Mtime")));
        assertTrue(index.queryRecordings(filter, 10, 0).get(0).getBoolean("watched"));

        Files.delete(parent);
        Files.move(saved, parent);
        // Make the next ordinary query eligible for the throttled history retry.
        setField(historyOf(index), "lastAttemptNanos",
                System.nanoTime() - java.util.concurrent.TimeUnit.SECONDS.toNanos(31));
        assertTrue(index.queryRecordings(filter, 10, 0).get(0).getBoolean("watched"));
        index.close();

        index = openIndex("history_outage_rebuilt", historyPath);
        assertTrue(index.upsert(file));
        assertTrue(index.queryRecordings(filter, 10, 0).get(0).getBoolean("watched"));
    }

    @Test
    public void corruptHistoryIsPreservedAndReseededFromIndex() throws Exception {
        RecordingsIndex index = newIndex("history_corrupt");
        File file = write(temporaryFolder.newFolder("corrupt-clips").toPath().resolve(
                "event_20260810_120000.mp4"));
        assertTrue(index.upsert(file));
        RecordingsIndex.Filter filter = new RecordingsIndex.Filter();
        JSONObject row = index.queryRecordings(filter, 10, 0).get(0);
        assertTrue(index.markWatched(row.getString("id"), row.getLong("size"),
                row.getLong("mp4Mtime")));
        index.close();

        byte[] damaged = new byte[8192];
        Arrays.fill(damaged, (byte) 0x41);
        Files.write(historyPath.resolveSibling("watched.mv.db"), damaged);
        index = openIndex("history_corrupt", historyPath);
        assertTrue(index.isAvailable());
        assertTrue(index.queryRecordings(filter, 10, 0).get(0).getBoolean("watched"));
        try (java.util.stream.Stream<Path> files = Files.list(historyPath.getParent())) {
            assertTrue(files.anyMatch(path -> path.getFileName().toString()
                    .startsWith("watched.mv.db.corrupt-")));
        }
        index.close();

        index = openIndex("history_corrupt_rebuilt", historyPath);
        assertTrue(index.upsert(file));
        assertTrue(index.queryRecordings(filter, 10, 0).get(0).getBoolean("watched"));
    }

    @Test
    public void restoreCopiesOnlyDivergentMarksSinceSharedWatermark() throws Exception {
        RecordingsIndex index = newIndex("history_delta");
        RecordingsWatchHistory history = historyOf(index);
        // A future timestamp also exercises a backwards wall-clock adjustment.
        long base = System.currentTimeMillis() + 86_400_000;
        try (Connection durable = DriverManager.getConnection(
                     "jdbc:h2:file:" + historyPath.toAbsolutePath(), "sa", "");
             Statement local = connection.createStatement();
             Statement remote = durable.createStatement()) {
            local.executeUpdate("INSERT INTO recordings_watched VALUES ('base', 1, 2, " + base + ")");
            history.restore(connection);

            // Both stores can have changes newer than their last shared watermark.
            // The older index-only mark must not be skipped by the history's MAX.
            local.executeUpdate("INSERT INTO recordings_watched VALUES ('local', 3, 4, " + (base + 1) + ")");
            remote.executeUpdate("INSERT INTO recordings_watched VALUES ('remote', 5, 6, " + (base + 2) + ")");
            String same = "INSERT INTO recordings_watched VALUES ('same', 7, 8, " + (base + 3) + ")";
            local.executeUpdate(same);
            remote.executeUpdate(same);
            // Simulate a restore interrupted between the two watermark writes.
            remote.executeUpdate("UPDATE recordings_watch_sync SET watched_at = " + (base + 2));

            String trigger = "CREATE TRIGGER count_writes BEFORE INSERT, UPDATE ON recordings_watched"
                    + " FOR EACH ROW CALL \"" + WatchedWriteCounter.class.getName() + "\"";
            local.execute(trigger);
            remote.execute(trigger);
            WatchedWriteCounter.writes = 0;
            history.restore(connection);
            assertEquals(2, WatchedWriteCounter.writes);
            for (Statement store : Arrays.asList(local, remote)) {
                try (ResultSet rows = store.executeQuery("SELECT watched_at FROM recordings_watched"
                        + " ORDER BY watched_at")) {
                    for (int offset = 0; offset < 4; offset++) {
                        assertTrue(rows.next());
                        assertEquals(base + offset, rows.getLong(1));
                    }
                    assertFalse(rows.next());
                }
                try (ResultSet row = store.executeQuery("SELECT watched_at FROM recordings_watch_sync")) {
                    assertTrue(row.next());
                    assertEquals(base + 3, row.getLong(1));
                }
            }
            history.restore(connection);
            assertEquals(2, WatchedWriteCounter.writes);

            history.save(connection, "new-id", 9, 10);
            try (ResultSet row = local.executeQuery("SELECT watched_at FROM recordings_watched"
                    + " WHERE recording_id = 'new-id'")) {
                assertTrue(row.next());
                assertTrue(row.getLong(1) > base + 3);
            }
            assertEquals(4, WatchedWriteCounter.writes);
            history.restore(connection);
            assertEquals(4, WatchedWriteCounter.writes);
        }
    }

    public static class WatchedWriteCounter implements org.h2.api.Trigger {
        static int writes;

        @Override public void fire(Connection connection, Object[] oldRow, Object[] newRow) {
            writes++;
        }
    }

    private RecordingsIndex newIndex(String name) throws Exception {
        historyPath = temporaryFolder.newFolder("watch-history").toPath().resolve("watched");
        return openIndex(name, historyPath);
    }

    private RecordingsIndex openIndex(String name, Path historyPath) throws Exception {
        Class.forName("org.h2.Driver");
        connection = DriverManager.getConnection(
                "jdbc:h2:mem:volume_" + name + ";DB_CLOSE_DELAY=-1", "sa", "");
        RecordingsIndexSchema.ensure(connection);

        index = new RecordingsIndex("jdbc:h2:file:" + historyPath.toAbsolutePath());
        setField(index, "connection", connection);
        historyOf(index).restore(connection);
        setField(index, "initialized", true);
        setField(index, "everInitialized", true);
        return index;
    }

    private static RecordingsWatchHistory historyOf(RecordingsIndex index) throws Exception {
        Field field = RecordingsIndex.class.getDeclaredField("watchHistory");
        field.setAccessible(true);
        return (RecordingsWatchHistory) field.get(index);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static File write(Path path) throws Exception {
        Files.write(path, "video".getBytes(StandardCharsets.UTF_8));
        return path.toFile();
    }
}
