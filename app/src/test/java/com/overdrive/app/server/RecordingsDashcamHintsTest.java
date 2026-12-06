package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/** The Events toggle hints: hasDashcamClips in the index, and where the handler puts both hints. */
public class RecordingsDashcamHintsTest {

    @Test
    public void hasDashcamClipsFollowsDashcamRowsOnAnyVolume() throws Exception {
        Class.forName("org.h2.Driver");
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:dashcam_hint;DB_CLOSE_DELAY=-1", "sa", "")) {
            RecordingsIndexSchema.ensure(connection);
            Constructor<RecordingsIndex> make = RecordingsIndex.class.getDeclaredConstructor();
            make.setAccessible(true);
            RecordingsIndex index = make.newInstance();
            set(index, "connection", connection);
            set(index, "initialized", true);
            set(index, "everInitialized", true);
            Path dir = Files.createTempDirectory("recordings-dashcam");

            assertEquals(Boolean.FALSE, index.hasDashcamClips());
            assertTrue(index.upsert(write(dir, "cam_20261201_143200.mp4")));
            assertTrue(index.upsert(write(dir, "event_20261201_143300.mp4")));
            // Names just outside the dvr_ range.
            assertTrue(index.upsert(write(dir, "dvr.mp4")));
            assertTrue(index.upsert(write(dir, "dvra_20261201_143400.mp4")));
            assertEquals(Boolean.FALSE, index.hasDashcamClips());

            File parked = write(dir, "dvr_p_20261201_143500.mp4");
            assertTrue(index.upsert(parked));
            assertEquals(Boolean.TRUE, index.hasDashcamClips());
            // A removed SD card keeps its rows offline: the Events toggle stays.
            try (Statement st = connection.createStatement()) {
                st.execute("UPDATE recordings SET is_available = FALSE"
                        + " WHERE filename = 'dvr_p_20261201_143500.mp4'");
            }
            assertEquals(Boolean.TRUE, index.hasDashcamClips());
            assertTrue(index.removeById(RecordingIdentity.fromFile(parked).recordingId));
            assertEquals(Boolean.FALSE, index.hasDashcamClips());
            assertTrue(index.upsert(write(dir, "dvr_20261201_143600.mp4")));
            assertEquals(Boolean.TRUE, index.hasDashcamClips());

            // An index that cannot answer gives unknown, never false.
            set(index, "everInitialized", false);
            assertNull(index.hasDashcamClips());
        }
    }

    @Test
    public void handlerPutsTheHintsOnlyWhereTheyAreKnown() throws IOException {
        String api = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/server/RecordingsApiHandler.java");
        String list = methodBody(api, "private static void listRecordings(");
        // Marked after the Videos fallback, only on an Events page, with the open segments read lazily.
        assertBefore(list, "eventsAttached(rows)", "PairPending.mark(");
        assertTrue(methodBody(list, "if (\"event\".equals(group)) {").contains("PairPending.mark("));
        assertTrue(list.contains("RecordingSpanHints::openSegments"));
        assertFalse(list.contains(".openSegments()"));
        // Only next to the group echo: never on a plain Videos, warming or reconciling reply.
        assertOnlyIn(list, methodBody(list, "if (group != null && !reconcileKicked) {"),
                "putDashcamHint(response, idx)");
        // A warming index would answer false: /stats leaves the key out then.
        String stats = methodBody(api, "private static void getStorageStats(");
        int warming = stats.indexOf("if (isWarming(snap))");
        assertTrue(warming >= 0);
        assertOnlyIn(stats, methodBody(stats.substring(warming), "} else {"), "putDashcamHint(");
    }

    private static void assertOnlyIn(String source, String block, String call) {
        assertTrue(call, block.contains(call));
        assertEquals(call, source.indexOf(call), source.lastIndexOf(call));
    }

    private static void assertBefore(String source, String first, String second) {
        int firstIndex = source.indexOf(first);
        int secondIndex = source.indexOf(second);
        assertTrue(first + " must precede " + second,
                firstIndex >= 0 && secondIndex >= 0 && firstIndex < secondIndex);
    }

    private static String methodBody(String source, String signature) {
        int start = source.indexOf(signature);
        if (start < 0) throw new AssertionError("Could not locate " + signature);
        int openingBrace = source.indexOf('{', start);
        int depth = 0;
        for (int i = openingBrace; i < source.length(); i++) {
            char current = source.charAt(i);
            if (current == '{') depth++;
            if (current == '}' && --depth == 0) {
                return source.substring(openingBrace, i + 1);
            }
        }
        throw new AssertionError("Unbalanced method body for " + signature);
    }

    private static String readRepositoryFile(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate repository file: " + relativePath);
    }

    private static File write(Path dir, String name) throws Exception {
        Path path = dir.resolve(name);
        Files.write(path, "video".getBytes(StandardCharsets.UTF_8));
        return path.toFile();
    }

    private static void set(RecordingsIndex index, String name, Object value) throws Exception {
        Field field = RecordingsIndex.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(index, value);
    }
}
