package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** A watch history whose pages no longer read is set aside and refilled from the index, whatever code H2 reports. */
public class RecordingsWatchHistoryCorruptionTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static String url(String path) {
        return "jdbc:h2:file:" + path + ";FILE_LOCK=FS;TRACE_LEVEL_FILE=0;DB_CLOSE_ON_EXIT=FALSE";
    }

    /** A history with rows over several chunks, then zeroed pages in the newest chunk: H2 answers 50000. */
    private static void corruptHistory(String path) throws Exception {
        try (Connection c = DriverManager.getConnection(url(path) + ";RETENTION_TIME=0;MAX_COMPACT_TIME=0", "sa", "");
             Statement s = c.createStatement()) {
            RecordingsIndexSchema.ensureWatchedTable(s);
            for (int batch = 0; batch < 6; batch++) {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO recordings_watched VALUES (?, 1, 1, ?)")) {
                    for (int i = 0; i < 400; i++) {
                        ps.setString(1, String.format("%064d", batch * 1000 + i));
                        ps.setLong(2, batch * 1000 + i);
                        ps.executeUpdate();
                    }
                }
                s.execute("CHECKPOINT");
            }
            s.execute("SHUTDOWN IMMEDIATELY");
        } catch (SQLException closedByShutdown) {
            // SHUTDOWN IMMEDIATELY closes the connection under the statement.
        }
        byte[] file = Files.readAllBytes(new File(path + ".mv.db").toPath());
        List<Integer> chunks = new ArrayList<>();
        for (int off = 8192; off + 6 < file.length; off += 4096) {
            if (new String(file, off, 6, StandardCharsets.ISO_8859_1).equals("chunk:")) chunks.add(off);
        }
        int pages = chunks.get(chunks.size() - 1) + 4096;
        try (RandomAccessFile f = new RandomAccessFile(path + ".mv.db", "rw")) {
            f.seek(pages);
            f.write(new byte[(int) Math.min(file.length - pages - 4096, 16384)]);
        }
    }

    @Test
    public void aHistoryWithUnreadablePagesIsSetAsideAndRefilledFromTheIndex() throws Exception {
        String path = new File(temp.getRoot(), "watched").getAbsolutePath();
        corruptHistory(path);
        try (Connection index = DriverManager.getConnection(
                "jdbc:h2:mem:watch_idx_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
             Statement s = index.createStatement()) {
            RecordingsIndexSchema.ensureWatchedTable(s);
            s.execute("INSERT INTO recordings_watched VALUES ('a', 1, 1, 10), ('b', 2, 2, 20), ('c', 3, 3, 30)");

            RecordingsWatchHistory history = new RecordingsWatchHistory(url(path));
            history.restore(index);
            history.close();
        }
        String[] setAside = temp.getRoot().list((dir, name) -> name.startsWith("watched.mv.db.corrupt-"));
        assertTrue(setAside != null && setAside.length == 1);
        try (Connection c = DriverManager.getConnection(url(path), "sa", "");
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM recordings_watched")) {
            assertTrue(rs.next());
            assertEquals(3, rs.getInt(1));
        }
    }
}
