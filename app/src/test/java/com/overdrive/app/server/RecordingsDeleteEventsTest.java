package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** delete-events: order, what an event owns when it is deleted, partnerIds, statuses, counts. */
public class RecordingsDeleteEventsTest {
    private final Map<String, RecordingsIndex.EventFiles> events = new HashMap<>();
    private final Set<String> failing = new HashSet<>();
    private final List<String> deletes = new ArrayList<>();
    private final List<String> resolved = new ArrayList<>();
    private String down;

    @Test
    public void withoutPartnerIdsTheRowGoesFirstThenEveryOwnedPartner() throws Exception {
        event("L1", ref("F1", "dvr_1.mp4"), ref("F1b", "dvr_1.mp4"), ref("P1", "dvr_p_1.mp4"));
        JSONObject reply = run(null, "L1");
        assertEquals(Arrays.asList("L1", "F1", "F1b", "P1"), deletes);
        assertEquals(Collections.singletonList("L1 deleted deletedIds=[L1,F1,F1b,P1]"),
                summary(reply));
        assertEquals(Arrays.asList(1, 0, 0, 0), counts(reply));
    }

    @Test
    public void aRowFailureTouchesNoPartnerAndAPartnerFailureIsPartial() throws Exception {
        event("L1", ref("F1", "dvr_1.mp4"));
        event("L2", ref("F2", "dvr_2.mp4"), ref("F3", "dvr_3.mp4"));
        failing.addAll(Arrays.asList("L1", "F2"));
        JSONObject reply = run(null, "L1", "L2");
        assertEquals(Arrays.asList("L1", "L2", "F2", "F3"), deletes);
        assertEquals(Arrays.asList("L1 failed error=delete_failed",
                "L2 partial deletedIds=[L2,F3] failedIds=[F2]"), summary(reply));
        assertEquals(Arrays.asList(1, 1, 0, 1), counts(reply));
    }

    @Test
    public void partnerIdsKeepUnlistedPartnersAndTakeTheListedOnesCopies() throws Exception {
        event("L1", ref("F1", "dvr_1.mp4"), ref("F1b", "dvr_1.mp4"), ref("P1", "dvr_p_1.mp4"));
        event("L2", ref("N1", "dvr_9.mp4"));
        // N1 is listed but owned by an event that is not selected: never touched.
        JSONObject reply = run(new HashSet<>(Arrays.asList("F1", "N1")), "L1");
        assertEquals(Arrays.asList("L1", "F1", "F1b"), deletes);
        assertEquals(Collections.singletonList("L1 deleted deletedIds=[L1,F1,F1b] keptIds=[P1]"),
                summary(reply));
        // Present but empty: the row alone, e.g. a partner that paired after the list was drawn.
        deletes.clear();
        reply = run(Collections.emptySet(), "L2");
        assertEquals(Collections.singletonList("L2"), deletes);
        assertEquals(Collections.singletonList("L2 deleted deletedIds=[L2] keptIds=[N1]"),
                summary(reply));
        // An unlisted partner that is also selected goes as its own row, and is not "kept".
        deletes.clear();
        event("N1");
        reply = run(Collections.emptySet(), "L2", "N1");
        assertEquals(Arrays.asList("L2", "N1"), deletes);
        assertEquals(Arrays.asList("L2 deleted deletedIds=[L2]", "N1 deleted deletedIds=[N1]"),
                summary(reply));
    }

    @Test
    public void goneOfflineUnavailableRepeatsAndCounts() throws Exception {
        event("L1", ref("F1", "dvr_1.mp4"));
        events.put("OFF", new RecordingsIndex.EventFiles(ref("OFF", "cam_off.mp4"), false,
                Collections.emptyList()));
        event("L3");
        event("L4");
        down = "L3";
        JSONObject reply = run(null, "L1", "F1", "L1", "GONE", "OFF", "L3", "L4");
        // F1 already went with L1, the repeated L1 is handled once, and after L3's index fault
        // L4 is not even resolved.
        assertEquals(Arrays.asList("L1", "GONE", "OFF", "L3"), resolved);
        assertEquals(Arrays.asList("L1", "F1"), deletes);
        assertEquals(Arrays.asList("L1 deleted deletedIds=[L1,F1]", "F1 deleted", "GONE gone",
                "OFF failed error=offline", "L3 failed error=unavailable",
                "L4 failed error=unavailable"), summary(reply));
        assertEquals(Arrays.asList(2, 0, 1, 3), counts(reply));
    }

    @Test
    public void requestErrorsAreAnsweredBeforeAnyDelete() throws Exception {
        String id = "0123456789abcdef0123456789abcdef";
        assertEquals("invalid_body", code(""));
        assertEquals("invalid_body", code("{nope"));
        assertEquals("no_ids", code("{\"ids\":[]}"));
        assertEquals("invalid_id", code("{\"ids\":[\"../cam_1.mp4\"]}"));
        assertEquals("invalid_id", code("{\"ids\":[\"" + id + "\"],\"partnerIds\":null}"));
        assertEquals("invalid_id", code("{\"ids\":[\"" + id + "\"],\"partnerIds\":[" + ids(1001)
                + "]}"));
        assertEquals("invalid_id", code("{\"ids\":[\"" + id + "\"],\"partnerIds\":[1]}"));
        assertEquals("max_batch", code("{\"ids\":[" + ids(101) + "]}"));
        // 100 events plus a repeat pass, and reach the index: not open in this JVM, so warming.
        assertEquals("warming", code("{\"ids\":[" + ids(100) + "," + ids(1) + "]}"));
    }

    private JSONObject run(Set<String> partnerIds, String... ids) throws Exception {
        return RecordingsApiHandler.runDeleteEvents(Arrays.asList(ids), partnerIds, id -> {
            resolved.add(id);
            if (id.equals(down)) return null;
            RecordingsIndex.EventFiles files = events.get(id);
            return files != null ? files
                    : new RecordingsIndex.EventFiles(null, false, Collections.emptyList());
        }, ref -> {
            deletes.add(ref.id);
            return failing.contains(ref.id) ? "delete_failed" : null;
        });
    }

    private void event(String id, RecordingsIndex.RecordingRef... partners) {
        events.put(id, new RecordingsIndex.EventFiles(ref(id, id + ".mp4"), true,
                Arrays.asList(partners)));
    }

    private static RecordingsIndex.RecordingRef ref(String id, String filename) {
        return new RecordingsIndex.RecordingRef(id, filename, "/INTERNAL/" + filename, null);
    }

    // One line per result: id, status, then error and the id lists when present.
    private static List<String> summary(JSONObject reply) throws Exception {
        assertTrue(reply.getBoolean("success"));
        List<String> out = new ArrayList<>();
        JSONArray results = reply.getJSONArray("results");
        for (int i = 0; i < results.length(); i++) {
            JSONObject result = results.getJSONObject(i);
            StringBuilder line = new StringBuilder(result.getString("id"))
                    .append(' ').append(result.getString("status"));
            for (String key : new String[] {"error", "deletedIds", "failedIds", "keptIds"}) {
                if (result.has(key)) {
                    line.append(' ').append(key).append('=')
                            .append(String.valueOf(result.get(key)).replace("\"", ""));
                }
            }
            out.add(line.toString());
        }
        return out;
    }

    private static List<Integer> counts(JSONObject reply) throws Exception {
        return Arrays.asList(reply.getInt("deleted"), reply.getInt("partial"),
                reply.getInt("gone"), reply.getInt("failed"));
    }

    // n distinct 32-hex ids, JSON-quoted and comma-separated.
    private static String ids(int n) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) out.append(',');
            out.append('"').append(String.format(Locale.US, "%032x", i)).append('"');
        }
        return out.toString();
    }

    // The request-error code; every request error is HTTP 200 with success:false.
    private static String code(String body) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(Messages.withLocale("en", () -> {
            try {
                return RecordingsApiHandler.handle("POST", "/api/recordings/delete-events",
                        body, out);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }));
        String response = out.toString("UTF-8");
        assertTrue(response, response.startsWith("HTTP/1.1 200"));
        JSONObject json = new JSONObject(response.substring(response.indexOf("\r\n\r\n") + 4));
        assertFalse(json.getBoolean("success"));
        if ("max_batch".equals(json.optString("code"))) assertEquals(100, json.getInt("max"));
        return json.optString("code");
    }
}
