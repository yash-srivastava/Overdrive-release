package com.overdrive.app.server.timeline;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.Test;

public class RecordingPairsTest {
    private static final long T = 1_786_363_200_000L;
    private static final long D = 120_000L;

    @Test
    public void pairingIsTheSameWhicheverClipIsWrittenFirst() throws Exception {
        try (Connection c = open("order")) {
            String[] ids = {"c0", "c1", "d0", "d1"};
            String[] names = {"cam_0.mp4", "cam_1.mp4", "dvr_0.mp4", "dvr_1.mp4"};
            long[] starts = {0L, D, 4_000L, D + 4_000L};
            Map<String, String> expected = map("d0", "c0:116000", "d1", "c1:116000");
            for (int[] order : new int[][]{{0, 1, 2, 3}, {3, 2, 1, 0}, {2, 0, 3, 1}, {1, 3, 0, 2}}) {
                try (Statement st = c.createStatement()) {
                    st.execute("DELETE FROM recording_pairs");
                    st.execute("DELETE FROM recording_timeline");
                }
                for (int i : order) write(c, ids[i], names[i], starts[i], starts[i] + D);
                assertEquals(expected, pairs(c));
            }
        }
    }

    @Test
    public void leaderSpanMoveReleasesItsFollower() throws Exception {
        try (Connection c = open("move")) {
            write(c, "c0", "cam_0.mp4", 0L, D);
            write(c, "d0", "dvr_0.mp4", 5_000L, D + 5_000L);
            assertEquals(map("d0", "c0:115000"), pairs(c));
            // Clear of d0: only the leader's current followers can release it.
            write(c, "c0", "cam_0.mp4", 200_000L, 320_000L);
            assertTrue(pairs(c).isEmpty());
            write(c, "c0", "cam_0.mp4", 1_000L, D + 1_000L);
            assertEquals(map("d0", "c0:116000"), pairs(c));
        }
    }

    @Test
    public void droppingALeaderRehomesOrFreesItsFollowers() throws Exception {
        try (Connection c = open("drop")) {
            // An SD rehome indexes the copy (c2) before it removes the source (c1): they tie.
            write(c, "c1", "cam_0.mp4", 0L, D);
            write(c, "c2", "cam_0.mp4", 0L, D);
            write(c, "d1", "dvr_0.mp4", 5_000L, D + 5_000L);
            write(c, "e1", "event_0.mp4", 1_000_000L, 1_030_000L);
            write(c, "p1", "dvr_p_0.mp4", 1_002_000L, 1_028_000L);
            assertEquals(map("d1", "c1:115000", "p1", "e1:26000"), pairs(c));
            TimelineLedger.onRowRemoving(c, "c1");
            TimelineLedger.onRowRemoving(c, "e1");
            assertEquals(map("d1", "c2:115000"), pairs(c));
            // The index may re-run its delete body.
            RecordingPairs.drop(c, "c1");
            RecordingPairs.drop(c, "e1");
            assertEquals(map("d1", "c2:115000"), pairs(c));
            TimelineLedger.onRowRemoving(c, "d1");
            assertTrue(pairs(c).isEmpty());
        }
    }

    @Test
    public void offlineLeaderAndStoreReopenKeepThePair() throws Exception {
        try (Connection c = open("offline")) {
            write(c, "c0", "cam_0.mp4", 0L, D);
            try (Statement st = c.createStatement()) {
                st.execute("UPDATE recordings SET is_available = FALSE WHERE recording_id = 'c0'");
            }
            write(c, "d0", "dvr_0.mp4", 4_000L, D + 4_000L);
            // A store reopen runs the DDL again.
            TimelineSchema.ensure(c);
            assertTrue(TimelineSchema.isReady());
            assertEquals(map("d0", "c0:116000"), pairs(c));
        }
    }

    @Test(timeout = 5_000L)
    public void backfillPagesResumeFromTheCursor() throws Exception {
        try (Connection c = open("backfill")) {
            // Spans stored by an older build, never paired.
            row(c, "a1", "cam_0.mp4", 0L, D);
            row(c, "a2", "dvr_0.mp4", 4_000L, D + 4_000L);
            row(c, "a3", "cam_1.mp4", D, 2 * D);
            row(c, "a4", "dvr_1.mp4", D + 4_000L, 2 * D + 4_000L);
            row(c, "a5", "dvr_p_0.mp4", 500_000L, 530_000L);
            assertEquals("", RecordingPairs.cursor(c));
            List<String> followers = new ArrayList<>();
            List<String> cursors = new ArrayList<>();
            String next;
            do {
                next = RecordingPairs.backfillPage(c, RecordingPairs.cursor(c), 2, followers);
                cursors.add(RecordingPairs.saveCursor(c, next));
            } while (!RecordingPairs.DONE.equals(next));
            assertEquals(Arrays.asList("a2", "a4", "a5", RecordingPairs.DONE), cursors);
            assertEquals(RecordingPairs.DONE, RecordingPairs.cursor(c));
            assertEquals(Arrays.asList("a2", "a4", "a5"), followers);
            for (String id : followers) RecordingPairs.recompute(c, id, null);
            assertEquals(map("a2", "a1:116000", "a4", "a3:116000"), pairs(c));
        }
    }

    private static Connection open(String name) throws Exception {
        Class.forName("org.h2.Driver");
        Connection c = DriverManager.getConnection(
                "jdbc:h2:mem:pairs_" + name + ";DB_CLOSE_DELAY=-1", "sa", "");
        Method ensure = Class.forName("com.overdrive.app.server.RecordingsIndexSchema")
                .getDeclaredMethod("ensure", Connection.class);
        ensure.setAccessible(true);
        ensure.invoke(null, c);
        TimelineSchema.ensure(c);
        return c;
    }

    // An index row and its stored span, offsets from T.
    private static void row(Connection c, String id, String fileName, long from, long to)
            throws Exception {
        try (Statement st = c.createStatement()) {
            st.execute("MERGE INTO recordings (recording_id, filename, abs_path, root_id, volume_id,"
                    + " relative_path, type, ts_ms) KEY(recording_id) VALUES ('" + id + "', '"
                    + fileName + "', '/" + id + "', 'root', 'vol', '" + id + "', 'normal', 1)");
            st.execute("MERGE INTO recording_timeline (recording_id, tl_start_ms, tl_end_ms,"
                    + " tl_failed) KEY(recording_id) VALUES ('" + id + "', " + (T + from) + ", "
                    + (T + to) + ", FALSE)");
        }
    }

    // What TimelineEnricher.write does for the pairs: store the span, then afterWrite.
    private static void write(Connection c, String id, String fileName, long from, long to)
            throws Exception {
        row(c, id, fileName, from, to);
        RecordingPairs.afterWrite(c, id, fileName, T + from, T + to);
    }

    private static Map<String, String> map(String... kv) {
        Map<String, String> out = new TreeMap<>();
        for (int i = 0; i < kv.length; i += 2) out.put(kv[i], kv[i + 1]);
        return out;
    }

    private static Map<String, String> pairs(Connection c) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT follower_id, leader_id, overlap_ms FROM recording_pairs")) {
            while (rs.next()) out.put(rs.getString(1), rs.getString(2) + ":" + rs.getLong(3));
        }
        return out;
    }
}
