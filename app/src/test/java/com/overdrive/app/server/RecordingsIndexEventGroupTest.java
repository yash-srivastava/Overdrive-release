package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.server.timeline.TimelineSchema;
import com.overdrive.app.util.RecordingSizeFormatter;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** group=event on the index: one order, the hide rule, partners, the pairs-table gate, eventFiles. */
public class RecordingsIndexEventGroupTest {
    private static final long T = 1_796_135_520_000L;   // 2026-12-01 14:32:00 UTC
    private static final long CAM = 150_000_000L, DVR = 60_000_000L;
    private static final String C0 = id("c0"), C1 = id("c1"), D0 = id("d0"), D1 = id("d1"),
            D2 = id("d2"), D3 = id("d3"), E0 = id("e0"), P0 = id("p0"), X0 = id("x0"),
            M0 = id("m0");

    private Connection connection;
    private RecordingsIndex index;

    private interface Case {
        void run() throws Exception;
    }

    @Test
    public void listCountAdjacentAndPositionShareOneOrder() throws Exception {
        onBothPlans("order", () -> {
            List<String> paged = new ArrayList<>();
            for (int offset = 0; offset < 12; offset += 2) {
                paged.addAll(ids(index.queryRecordings(grouped(), 2, offset)));
            }
            // d0, d1, p0 and d3 are owned by listed clips, so they are never rows.
            assertEquals(Arrays.asList(C1, C0, D2, X0, E0), paged);
            assertEquals(5, index.queryCount(grouped()));
            for (int i = 0; i < paged.size(); i++) {
                JSONObject row = new JSONObject().put("id", paged.get(i));
                assertEquals(i, index.positionOfRecording(grouped(), row));
                if (i == 0) continue;
                assertEquals(paged.get(i), adjacent(grouped(), paged.get(i - 1), 1));
                assertEquals(paged.get(i - 1), adjacent(grouped(), paged.get(i), -1));
            }
            assertEquals(RecordingsIndex.AdjacentResult.Status.END,
                    index.queryAdjacentRecording(grouped(), E0, 1).status);
            assertEquals(RecordingsIndex.AdjacentResult.Status.END,
                    index.queryAdjacentRecording(grouped(), C1, -1).status);
        });
    }

    @Test
    public void everyAvailableClipAppearsExactlyOnce() throws Exception {
        onBothPlans("invariant", () -> {
            mirror();
            sql("UPDATE recordings SET is_available = FALSE WHERE recording_id = '" + D1 + "'");
            List<String> seen = new ArrayList<>();
            for (JSONObject row : index.queryRecordings(grouped(), 100, 0)) {
                seen.add(row.getString("id"));
                JSONArray partners = row.getJSONArray("partners");
                for (int i = 0; i < partners.length(); i++) {
                    seen.add(partners.getJSONObject(i).getString("id"));
                    JSONArray copies = partners.getJSONObject(i).optJSONArray("copyIds");
                    if (copies != null) seen.addAll(strings(copies));
                }
            }
            // The Videos list is every available row.
            List<String> available =
                    ids(index.queryRecordings(new RecordingsIndex.Filter(), 100, 0));
            Collections.sort(seen);
            Collections.sort(available);
            assertEquals(available, seen);
        });
    }

    @Test
    public void followerShowsAloneWhenItsOwnerIsNotListed() throws Exception {
        onBothPlans("alone", () -> {
            sql("UPDATE recordings SET is_available = FALSE WHERE recording_id = '" + C0 + "'");
            assertListed(grouped(), C1, D0, D2, X0, E0);
            sql("UPDATE recordings SET is_available = TRUE WHERE recording_id = '" + C0 + "'");
            RecordingsIndex.Filter f = grouped();
            f.type = "normal";   // d3's owner is a proximity_ clip
            assertListed(f, C1, C0, D2, D3);
            f = grouped();
            f.types = Collections.singleton("oemDashcam");
            assertListed(f, D1, D0, D2, D3);
            sql("UPDATE recordings SET storage = 'SD_CARD' WHERE recording_id = '" + D0 + "'");
            f = grouped();
            f.storages = Collections.singleton("SD_CARD");
            assertListed(f, D0);
            sql("UPDATE recordings SET ymd = '2026-12-02' WHERE recording_id = '" + D1 + "'");
            f = grouped();
            f.date = "2026-12-02";
            assertListed(f, D1);
        });
    }

    @Test
    public void rowsCarryPartnersSpansAndEventSize() throws Exception {
        String[] spanKeys = {"start", "end", "eventStart", "eventEnd", "eventSize"};
        onBothPlans("decoration", () -> {
            mirror();
            sql("UPDATE recordings SET is_available = FALSE WHERE recording_id = '" + D1 + "'");
            List<JSONObject> rows = index.queryRecordings(grouped(), 100, 0);
            JSONObject c0 = rows.get(1);
            // The mirror is the same file, so its size counts once.
            assertEquals(Arrays.asList(T, T + 60_000L, T, T + 66_000L, CAM + DVR),
                    longs(c0, spanKeys));
            assertEquals(RecordingSizeFormatter.format(CAM + DVR, Locale.US),
                    c0.getString("eventSizeFormatted"));
            assertEquals(1, c0.getJSONArray("partners").length());
            JSONObject d0 = partner(c0);
            assertEquals(D0, d0.getString("id"));   // the copy on c0's storage
            assertEquals("/video/id/" + D0, d0.getString("videoUrl"));
            assertEquals(Arrays.asList(T + 6_000L, T + 66_000L, 6_000L),
                    longs(d0, "start", "end", "offsetMs"));
            assertEquals(Collections.singletonList(M0), strings(d0.getJSONArray("copyIds")));
            // An offline partner is excluded; a lone clip is its own event.
            assertEquals(Arrays.asList(T + 60_000L, T + 120_000L, T + 60_000L, T + 120_000L, CAM),
                    longs(rows.get(0), spanKeys));
            assertEquals(0, rows.get(0).getJSONArray("partners").length());
            assertEquals(0, rows.get(2).getJSONArray("partners").length());

            JSONObject next = index.queryAdjacentRecording(grouped(), C1, 1).recording;
            assertEquals(longs(c0, spanKeys), longs(next, spanKeys));
            assertEquals(D0, partner(next).getString("id"));

            sql("UPDATE recordings SET storage = 'SD_CARD' WHERE recording_id = '" + C0 + "'");
            JSONObject shown = partner(index.queryRecordings(grouped(), 100, 0).get(1));
            assertEquals(M0, shown.getString("id"));
            assertEquals(Collections.singletonList(D0), strings(shown.getJSONArray("copyIds")));
            // No copy on the row's storage: the lowest root_rank is shown.
            sql("UPDATE recordings SET storage = 'USB' WHERE recording_id = '" + C0 + "'");
            shown = partner(index.queryRecordings(grouped(), 100, 0).get(1));
            assertEquals(D0, shown.getString("id"));
            // An open-ended own span gives no event span: clients need both ends.
            sql("UPDATE recording_timeline SET tl_end_ms = NULL WHERE recording_id = '" + C0 + "'");
            assertEquals(Arrays.asList(T, null, null, null, CAM + DVR),
                    longs(index.queryRecordings(grouped(), 100, 0).get(1), spanKeys));
            // Unknown own span: no span keys and no offset; the size still adds up.
            sql("DELETE FROM recording_timeline WHERE recording_id = '" + C0 + "'");
            JSONObject unknown = index.queryRecordings(grouped(), 100, 0).get(1);
            assertEquals(Arrays.asList(null, null, null, null, CAM + DVR),
                    longs(unknown, spanKeys));
            assertEquals(Arrays.asList(T + 6_000L, null),
                    longs(partner(unknown), "start", "offsetMs"));
            // Partners are ordered by start: "dvr_p_" sorts after "dvr_2026" by file name.
            row(id("d4"), "dvr_p_20261201_143203.mp4", "sentry", 3, 33, "INTERNAL", 0, null);
            sql("MERGE INTO recording_pairs KEY(follower_id) VALUES ('" + id("d4") + "', '"
                    + C0 + "', 0)");
            JSONArray two =
                    index.queryRecordings(grouped(), 100, 0).get(1).getJSONArray("partners");
            assertEquals(id("d4"), two.getJSONObject(0).getString("id"));
            assertEquals(D0, two.getJSONObject(1).getString("id"));
        });
    }

    @Test
    public void hiddenPartnerSeeksFromItsOwner() throws Exception {
        onBothPlans("anchor", () -> {
            assertEquals(D2, adjacent(grouped(), D0, 1));
            assertEquals(C1, adjacent(grouped(), D0, -1));
            // Videos mode, or an owner that is not listed: the clip is its own anchor.
            assertEquals(C0, adjacent(new RecordingsIndex.Filter(), D0, 1));
            RecordingsIndex.Filter dashcam = grouped();
            dashcam.types = Collections.singleton("oemDashcam");
            assertEquals(D1, adjacent(dashcam, D0, -1));
            // An event between c0 and d0: step -1 from d0 must start at c0, not at d0.
            row(id("e1"), "event_20261201_143203.mp4", "sentry", 3, 33, "INTERNAL", 0, null);
            assertEquals(id("e1"), adjacent(grouped(), D0, -1));
        });
    }

    @Test
    public void overlapsNextFlagsTheNextEventsFirstSeconds() throws Exception {
        onBothPlans("next", () -> {
            // c1 starts at 60 s, more than 1 s before d0 ends (66 s); no 360 clip starts in d1.
            assertEquals(Arrays.asList(true, true), next(listed(C0)));
            assertEquals(Arrays.asList(false, false), next(listed(C1)));
            // The row is the OR of its partners: d4 ends at 33 s.
            row(id("d4"), "dvr_p_20261201_143203.mp4", "sentry", 3, 33, "INTERNAL", 0, null);
            sql("MERGE INTO recording_pairs KEY(follower_id) VALUES ('" + id("d4") + "', '"
                    + C0 + "', 0)");
            assertEquals(Arrays.asList(true, false, true), next(listed(C0)));
            // Without c1, c0's own mirror copy (same name, span 500 ms later) is not "next".
            sql("UPDATE recordings SET is_available = FALSE WHERE recording_id = '" + C1 + "'");
            row(id("c2"), "cam_20261201_143200.mp4", "normal", 0, 60, "SD_CARD", 1, null);
            sql("UPDATE recording_timeline SET tl_start_ms = " + (T + 500L)
                    + " WHERE recording_id = '" + id("c2") + "'");
            assertEquals(Arrays.asList(false, false, false), next(listed(C0)));
            // c1 is back. More than 1 s counts: d0 ending 1,000 ms into c1 does not, 1,001 ms does.
            sql("UPDATE recordings SET is_available = TRUE WHERE recording_id = '" + C1 + "'");
            endAt(D0, 61_000L);
            assertEquals(Arrays.asList(false, false, false), next(listed(C0)));
            endAt(D0, 61_001L);
            assertEquals(Arrays.asList(true, false, true), next(listed(C0)));
            // A copy that reaches c1 flags the partner shown in its place: both go together.
            endAt(D0, 60_000L);
            assertEquals(Arrays.asList(false, false, false), next(listed(C0)));
            mirror();   // m0 still ends at 66 s
            assertEquals(Arrays.asList(true, false, true), next(listed(C0)));
        });
    }

    @Test
    public void eventFilesResolveOnlyOwnedAvailablePartners() throws Exception {
        onBothPlans("files", () -> {
            mirror();
            assertEquals(Arrays.asList(C0, D0, M0), files(C0));   // with the owned mirror copy
            // d0 covers c1's first 6 s but is c0's, so it is never looked up for c1.
            assertEquals(Arrays.asList(C1, D1), files(C1));
            sql("UPDATE recordings SET is_available = FALSE WHERE recording_id = '" + D1 + "'");
            assertEquals(Collections.singletonList(C1), files(C1));
            assertEquals(Collections.singletonList(D0), files(D0));   // a follower leads nothing
            RecordingsIndex.EventFiles unknown = index.eventFiles(id("zz"));
            assertTrue(unknown.row == null && !unknown.rowAvailable);
            sql("UPDATE recordings SET is_available = FALSE WHERE recording_id = '" + C0 + "'");
            RecordingsIndex.EventFiles offline = index.eventFiles(C0);
            assertEquals(C0, offline.row.id);
            assertTrue(!offline.rowAvailable && offline.partners.isEmpty());
            set("pairsTableAvailable", false);
            assertTrue(index.eventFiles(C1) == null);
        });
    }

    @Test
    public void videosModeIsUnchanged() throws Exception {
        onBothPlans("videos", () -> {
            List<JSONObject> rows = index.queryRecordings(new RecordingsIndex.Filter(), 100, 0);
            rows.add(index.queryAdjacentRecording(new RecordingsIndex.Filter(), C1, 1).recording);
            assertEquals(10, rows.size());
            for (JSONObject row : rows) {
                assertFalse(row.has("partners") || row.has("start") || row.has("end")
                        || row.has("eventStart") || row.has("eventEnd") || row.has("eventSize")
                        || row.has("overlapsNext"));
            }
        });
        RecordingsIndex.Filter f = new RecordingsIndex.Filter();
        f.type = "sentry";
        f.date = "2026-12-01";
        List<Object> args = new ArrayList<>();
        assertEquals("is_available = TRUE AND type = ? AND ymd = ?", where(f, args));
        assertEquals(Arrays.asList("sentry", "2026-12-01"), args);
        f.groupEvents = true;
        args.clear();
        assertEquals("is_available = TRUE AND type = ? AND ymd = ?"
                + " AND NOT EXISTS (SELECT 1 FROM recording_pairs p JOIN recordings l"
                + " ON l.recording_id = p.leader_id WHERE p.follower_id = recordings.recording_id"
                + " AND is_available = TRUE AND type = ? AND ymd = ?)", where(f, args));
        assertEquals(Arrays.asList("sentry", "2026-12-01", "sentry", "2026-12-01"), args);
    }

    @Test
    public void missingTablesServeVideosAndKeepTheIndexUp() throws Exception {
        onBothPlans("gate", () -> {
            List<String> grouped = ids(index.queryRecordings(grouped(), 100, 0));
            // A failed attach leaves every row as it was, and the handler re-runs Videos.
            sql("DROP TABLE recording_timeline");
            List<JSONObject> rows = index.queryRecordings(grouped(), 100, 0);
            assertEquals(grouped, ids(rows));
            for (JSONObject row : rows) assertFalse(row.has("partners"));
            assertFalse(RecordingsApiHandler.eventsAttached(rows));
            assertFalse(index.queryAdjacentRecording(grouped(), C1, 1).recording.has("partners"));
            // Without recording_pairs, the gate serves Videos everywhere.
            assertTrue(index.eventGroupsAvailable());
            sql("DROP TABLE recording_pairs");
            assertFalse(TimelineSchema.pairsTableExists(connection));
            set("pairsTableAvailable", false);
            List<JSONObject> videos = index.queryRecordings(new RecordingsIndex.Filter(), 100, 0);
            assertEquals(ids(videos), ids(index.queryRecordings(grouped(), 100, 0)));
            assertEquals(9, index.queryCount(grouped()));
            assertEquals(C0, adjacent(grouped(), D0, 1));
            assertEquals(2, index.positionOfRecording(grouped(), new JSONObject().put("id", D0)));
            // Neither fault reopened the store or took the index down.
            assertEquals(0, index.reconnectCount());
            assertTrue(index.isAvailable());
        });
        assertTrue(RecordingsApiHandler.eventsAttached(Collections.emptyList()));
    }

    // Every case runs with and without the USE INDEX hint, each on a fresh store.
    private void onBothPlans(String name, Case body) throws Exception {
        for (boolean sorted : new boolean[] {false, true}) {
            Class.forName("org.h2.Driver");
            connection = DriverManager.getConnection("jdbc:h2:mem:events_" + name + sorted);
            Constructor<RecordingsIndex> make = RecordingsIndex.class.getDeclaredConstructor();
            make.setAccessible(true);
            index = make.newInstance();
            set("connection", connection);
            set("initialized", true);
            set("everInitialized", true);
            // The real schema and gate code: recordings, the timeline tables and both flags.
            Method createSchema = RecordingsIndex.class.getDeclaredMethod("createSchema");
            createSchema.setAccessible(true);
            createSchema.invoke(index);
            set("sortIndexAvailable", sorted);
            // Older first: e0 owns p0, x0 owns d3, d2 is alone, c0 owns d0, c1 owns d1.
            row(E0, "event_20261201_142200.mp4", "sentry", -600, -570, "INTERNAL", 0, P0);
            row(X0, "proximity_20261201_142700.mp4", "proximity", -300, -270, "INTERNAL", 0, D3);
            row(D2, "dvr_20261201_143000.mp4", "oemDashcam", -120, -60, "INTERNAL", 0, null);
            row(C0, "cam_20261201_143200.mp4", "normal", 0, 60, "INTERNAL", 0, D0);
            row(C1, "cam_20261201_143300.mp4", "normal", 60, 120, "INTERNAL", 0, D1);
            row(P0, "dvr_p_20261201_142203.mp4", "sentry", -597, -567, "INTERNAL", 0, null);
            row(D3, "dvr_20261201_142704.mp4", "oemDashcam", -296, -266, "INTERNAL", 0, null);
            row(D0, "dvr_20261201_143206.mp4", "oemDashcam", 6, 66, "INTERNAL", 0, null);
            row(D1, "dvr_20261201_143306.mp4", "oemDashcam", 66, 126, "INTERNAL", 0, null);
            try {
                body.run();
            } catch (AssertionError e) {
                throw new AssertionError("sortIndexAvailable=" + sorted + ": " + e.getMessage(), e);
            } finally {
                connection.close();
            }
        }
    }

    // d0' : the same file on the SD card, also owned by c0.
    private void mirror() throws Exception {
        row(M0, "dvr_20261201_143206.mp4", "oemDashcam", 6, 66, "SD_CARD", 1, null);
        sql("MERGE INTO recording_pairs KEY(follower_id) VALUES ('" + M0 + "', '" + C0 + "', 0)");
    }

    // An index row, its span (seconds from T) and the clip it owns.
    private void row(String id, String name, String type, int fromS, int toS, String storage,
                     int rank, String follower) throws Exception {
        sql("MERGE INTO recordings (recording_id, filename, abs_path, root_id, volume_id,"
                + " relative_path, root_rank, type, ts_ms, size_bytes, ymd, storage)"
                + " KEY(recording_id) VALUES ('" + id + "', '" + name + "', '/" + storage + "/"
                + name + "', '" + storage + "', '" + storage + "', '" + name + "', " + rank + ", '"
                + type + "', " + (T + fromS * 1000L) + ", " + (name.startsWith("dvr_") ? DVR : CAM)
                + ", '2026-12-01', '" + storage + "')");
        sql("MERGE INTO recording_timeline (recording_id, tl_start_ms, tl_end_ms, tl_failed)"
                + " KEY(recording_id) VALUES ('" + id + "', " + (T + fromS * 1000L) + ", "
                + (T + toS * 1000L) + ", FALSE)");
        if (follower != null) {
            sql("MERGE INTO recording_pairs KEY(follower_id)"
                    + " VALUES ('" + follower + "', '" + id + "', 0)");
        }
    }

    private void endAt(String id, long msFromT) throws Exception {
        sql("UPDATE recording_timeline SET tl_end_ms = " + (T + msFromT)
                + " WHERE recording_id = '" + id + "'");
    }

    private void sql(String statement) throws Exception {
        try (Statement st = connection.createStatement()) {
            st.execute(statement);
        }
    }

    private void assertListed(RecordingsIndex.Filter f, String... expected) throws Exception {
        assertEquals(Arrays.asList(expected), ids(index.queryRecordings(f, 100, 0)));
        assertEquals(expected.length, index.queryCount(f));
    }

    private JSONObject listed(String id) throws Exception {
        for (JSONObject row : index.queryRecordings(grouped(), 100, 0)) {
            if (id.equals(row.getString("id"))) return row;
        }
        throw new AssertionError(id + " is not listed");
    }

    // The row's overlapsNext, then each partner's.
    private static List<Boolean> next(JSONObject row) throws Exception {
        List<Boolean> out = new ArrayList<>();
        out.add(row.getBoolean("overlapsNext"));
        JSONArray partners = row.getJSONArray("partners");
        for (int i = 0; i < partners.length(); i++) {
            out.add(partners.getJSONObject(i).getBoolean("overlapsNext"));
        }
        return out;
    }

    // An available row's id, then its partners' ids.
    private List<String> files(String id) {
        RecordingsIndex.EventFiles files = index.eventFiles(id);
        assertTrue(files.rowAvailable);
        List<String> out = new ArrayList<>();
        out.add(files.row.id);
        for (RecordingsIndex.RecordingRef partner : files.partners) out.add(partner.id);
        return out;
    }

    private String adjacent(RecordingsIndex.Filter f, String from, int step) throws Exception {
        return index.queryAdjacentRecording(f, from, step).recording.getString("id");
    }

    private static RecordingsIndex.Filter grouped() {
        RecordingsIndex.Filter f = new RecordingsIndex.Filter();
        f.groupEvents = true;
        return f;
    }

    private static String where(RecordingsIndex.Filter f, List<Object> args) throws Exception {
        Method buildWhere = RecordingsIndex.class.getDeclaredMethod(
                "buildWhere", RecordingsIndex.Filter.class, StringBuilder.class, List.class);
        buildWhere.setAccessible(true);
        StringBuilder where = new StringBuilder();
        buildWhere.invoke(null, f, where, args);
        return where.toString();
    }

    private static JSONObject partner(JSONObject row) throws Exception {
        return row.getJSONArray("partners").getJSONObject(0);
    }

    // The values of these keys, null for an absent key.
    private static List<Long> longs(JSONObject o, String... keys) {
        List<Long> out = new ArrayList<>();
        for (String key : keys) out.add(o.has(key) ? o.optLong(key) : null);
        return out;
    }

    private static List<String> ids(List<JSONObject> rows) throws Exception {
        List<String> out = new ArrayList<>();
        for (JSONObject row : rows) out.add(row.getString("id"));
        return out;
    }

    private static List<String> strings(JSONArray array) throws Exception {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) out.add(array.getString(i));
        return out;
    }

    // A 32-hex row id, as the adjacent and position routes require.
    private static String id(String tag) {
        StringBuilder hex = new StringBuilder();
        for (char ch : tag.toCharArray()) hex.append(String.format(Locale.US, "%02x", (int) ch));
        return String.format(Locale.US, "%32s", hex).replace(' ', '0');
    }

    private void set(String name, Object value) throws Exception {
        Field field = RecordingsIndex.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(index, value);
    }
}
