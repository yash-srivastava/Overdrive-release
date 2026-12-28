package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpToolResult;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;

/** What the agent receives: the JSON fields, the image block, errors with retryAfterSec, and the activity line. */
public class CameraToolsResultTest {

    private static final ZoneId UTC = ZoneOffset.UTC;
    private static final ZoneId PLUS_8 = ZoneOffset.ofHours(8);
    // 2026-12-20T01:41:07.250Z
    private static final long T = 1_797_730_867_250L;

    @Test
    public void liveStillCarriesItsCaptureTimeAndTheJpeg() throws Exception {
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
        McpToolResult r = CameraTools.liveResult("rear", T, T + 4_500L, jpeg, false, null, UTC);

        assertFalse(r.isError());
        assertTrue(r.hasImage());
        JSONObject s = r.structured();
        assertEquals("rear", s.getString("camera"));
        assertEquals("2026-12-20T01:41:07+00:00", s.getString("capturedAt"));
        assertEquals(4L, s.getLong("ageSec"));
        assertEquals("live", s.getString("source"));
        assertFalse(s.getBoolean("wokeCameras"));
        assertFalse(s.has("tiles"));
        assertFalse(s.has("eventId"));
        assertEquals("rear camera, live", r.auditSummary());

        JSONObject call = r.toCallToolResult();
        assertFalse(call.getBoolean("isError"));
        JSONArray content = call.getJSONArray("content");
        assertEquals(2, content.length());
        assertEquals("text", content.getJSONObject(0).getString("type"));
        assertEquals("rear", new JSONObject(content.getJSONObject(0).getString("text")).getString("camera"));
        JSONObject image = content.getJSONObject(1);
        assertEquals("image", image.getString("type"));
        assertEquals("image/jpeg", image.getString("mimeType"));
        assertArrayEquals(jpeg, Base64.getDecoder().decode(image.getString("data")));
        assertEquals("live", call.getJSONObject("structuredContent").getString("source"));
    }

    @Test
    public void mosaicNamesItsTilesAndAWakeIsReported() throws Exception {
        McpToolResult r = CameraTools.liveResult("all", T, T, new byte[] {1}, true, CameraViews.mosaicTiles(), UTC);
        JSONObject s = r.structured();
        assertTrue(s.getBoolean("wokeCameras"));
        JSONArray tiles = s.getJSONArray("tiles");
        assertEquals(4, tiles.length());
        assertEquals("front", tiles.getString(0));
        assertEquals("right", tiles.getString(1));
        assertEquals("rear", tiles.getString(2));
        assertEquals("left", tiles.getString(3));
        assertEquals(0L, s.getLong("ageSec"));
        assertEquals("all cameras, live, woke cameras", r.auditSummary());
    }

    @Test
    public void clipFrameIsLabelledWithTheClipTimeNotNow() throws Exception {
        long clip = T - 3_600_000L;
        McpToolResult r = CameraTools.clipResult("front", clip, T, new byte[] {1}, "abc", null, UTC);
        JSONObject s = r.structured();
        assertEquals("event_clip", s.getString("source"));
        assertEquals("2026-12-20T00:41:07+00:00", s.getString("capturedAt"));
        assertEquals(3600L, s.getLong("ageSec"));
        assertEquals("abc", s.getString("eventId"));
        assertFalse(s.getBoolean("wokeCameras"));
        assertEquals("front camera, event clip", r.auditSummary());
    }

    @Test
    public void eventStillCarriesIdTimeKindAndFrame() throws Exception {
        McpToolResult r = CameraTools.eventResult("abc", T, "sentry", CameraTools.FRAME_DETECTION,
                new byte[] {1, 2}, PLUS_8);
        JSONObject s = r.structured();
        assertEquals("abc", s.getString("id"));
        assertEquals("2026-12-20T09:41:07+08:00", s.getString("time"));
        assertEquals("sentry", s.getString("kind"));
        assertEquals("detection", s.getString("frame"));
        assertTrue(r.hasImage());
        assertEquals("event abc, detection still", r.auditSummary());
        assertEquals("event abc, clip frame",
                CameraTools.eventResult("abc", T, "proximity", CameraTools.FRAME_CLIP, new byte[] {1}, UTC)
                        .auditSummary());
    }

    @Test
    public void busyCarriesRetryAfterSec() throws Exception {
        McpToolResult r = CameraTools.busy(3, "The cameras are warming up. Try again in 3 seconds.", true,
                "rear camera: warming up");
        assertTrue(r.isError());
        assertEquals(McpErrors.BUSY, r.errorCode());
        assertFalse(r.hasImage());
        JSONObject error = r.structured().getJSONObject("error");
        assertEquals("busy", error.getString("code"));
        assertEquals(3, error.getJSONObject("details").getInt("retryAfterSec"));
        assertTrue(error.getJSONObject("details").getBoolean("wokeCameras"));
        assertEquals("rear camera: warming up", r.auditSummary());
        JSONObject call = r.toCallToolResult();
        assertTrue(call.getBoolean("isError"));
        assertEquals(1, call.getJSONArray("content").length());
        // Hosts that only pass the text to the model still see the code and the wait.
        JSONObject text = new JSONObject(call.getJSONArray("content").getJSONObject(0).getString("text"));
        assertEquals("busy", text.getJSONObject("error").getString("code"));
        assertEquals(3, text.getJSONObject("error").getJSONObject("details").getInt("retryAfterSec"));

        JSONObject details = CameraTools.busy(0, "x", false, "a").structured()
                .getJSONObject("error").getJSONObject("details");
        assertEquals(1, details.getInt("retryAfterSec"));
        assertFalse(details.has("wokeCameras"));
    }

    @Test
    public void refusalsKeepTheirCode() throws Exception {
        McpToolResult r = CameraTools.refuse(McpErrors.NOT_FOUND, "gone", "event x: not found");
        assertEquals(McpErrors.NOT_FOUND, r.errorCode());
        assertEquals("gone", r.structured().getJSONObject("error").getString("message"));
        assertFalse(r.structured().getJSONObject("error").has("details"));
        assertEquals("event x: not found", r.auditSummary());
    }

    @Test
    public void timesAreIso8601AtSecondPrecisionWithTheOffset() {
        assertEquals("1970-01-01T00:00:00+00:00", CameraTools.isoTime(0L, UTC));
        assertEquals("1970-01-01T00:00:00+00:00", CameraTools.isoTime(999L, UTC));
        assertEquals("2026-12-20T09:41:07+08:00", CameraTools.isoTime(T, PLUS_8));
        assertEquals("2026-12-19T20:41:07-05:00", CameraTools.isoTime(T, ZoneOffset.ofHours(-5)));
    }

    @Test
    public void aCarClockThatWasNeverSetGivesNoTime() throws Exception {
        long unset = 86_400_000L * 365L;   // 1971: a head unit that booted without network time
        JSONObject live = CameraTools.liveResult("rear", unset, unset + 2_000L, new byte[] {1}, false, null, UTC)
                .structured();
        assertFalse(live.has("capturedAt"));
        assertTrue(live.getBoolean("clockUnset"));
        assertEquals("a live frame is still fresh", 2L, live.getLong("ageSec"));
        assertEquals("live", live.getString("source"));

        JSONObject clip = CameraTools.clipResult("front", unset, T, new byte[] {1}, "abc", null, UTC).structured();
        assertFalse(clip.has("capturedAt"));
        assertFalse("its age against a set clock would be bogus", clip.has("ageSec"));
        assertTrue(clip.getBoolean("clockUnset"));

        long floor = ReadFormat.CLOCK_FLOOR_MS;   // the read tools' 2020-01-01
        assertTrue(CameraTools.snapshotInfo("left", floor, floor, "live", false, null, null, UTC).has("capturedAt"));
        assertFalse(CameraTools.snapshotInfo("left", floor - 1, floor, "live", false, null, null, UTC)
                .has("capturedAt"));
        assertFalse(CameraTools.snapshotInfo("left", T, T, "live", false, null, null, UTC).has("clockUnset"));
    }

    @Test
    public void anEventRecordedWithoutAClockGivesNoTime() throws Exception {
        long unset = 86_400_000L * 365L;
        JSONObject s = CameraTools.eventResult("abc", unset, "sentry", CameraTools.FRAME_DETECTION,
                new byte[] {1}, UTC).structured();
        assertFalse(s.has("time"));
        assertTrue(s.getBoolean("clockUnset"));
        assertEquals("abc", s.getString("id"));
        assertEquals("sentry", s.getString("kind"));
        JSONObject set = CameraTools.eventResult("abc", ReadFormat.CLOCK_FLOOR_MS, "sentry",
                CameraTools.FRAME_CLIP, new byte[] {1}, UTC).structured();
        assertEquals("2020-01-01T00:00:00+00:00", set.getString("time"));
        assertFalse(set.has("clockUnset"));
    }

    @Test
    public void ageIsNeverNegative() throws Exception {
        JSONObject s = CameraTools.snapshotInfo("left", T, T - 5_000L, "live", false, null, null, UTC);
        assertEquals(0L, s.getLong("ageSec"));
    }

    @Test
    public void activityLabels() {
        assertEquals("all cameras", CameraTools.label("all"));
        assertEquals("front camera", CameraTools.label("front"));
    }
}
