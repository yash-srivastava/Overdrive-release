package com.overdrive.app.mcp.tools;

import com.overdrive.app.mcp.McpArgs;
import com.overdrive.app.mcp.McpCallContext;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpRateLimiter;
import com.overdrive.app.mcp.McpSchema;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpTool;
import com.overdrive.app.mcp.McpToolResult;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Camera tools: one still from the car's cameras ({@code get_camera_snapshot}) and the still of one Sentry event
 * ({@code get_event_snapshot}). Both are read-only, in the {@code camera} rate bucket, and return a JPEG of at most
 * 1280 px wide and about 250 KB after their JSON. Construction, schemas and results are pure JVM; the camera work is
 * in {@link CameraLive} and {@link CameraClips}.
 */
public final class CameraTools {

    static final String BUCKET = McpRateLimiter.BUCKET_CAMERA;
    static final String MIME_JPEG = "image/jpeg";
    static final String SOURCE_LIVE = "live";
    static final String SOURCE_EVENT_CLIP = "event_clip";
    static final String FRAME_DETECTION = "detection";
    static final String FRAME_CLIP = "clip";

    static final String CAMERA_SNAPSHOT = "get_camera_snapshot";
    static final String EVENT_SNAPSHOT = "get_event_snapshot";
    /** A recordings-index id, as list_sentry_events returns it. */
    static final String EVENT_ID_PATTERN = "^[0-9a-fA-F]{32}$";

    private static final Set<String> CAMERA_KEYS = Collections.singleton("camera");
    private static final Set<String> EVENT_KEYS = Collections.singleton("event_id");
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx", Locale.ROOT);

    private static final List<McpTool> ALL = Collections.unmodifiableList(Arrays.<McpTool>asList(
            new CameraSnapshotTool(), new EventSnapshotTool()));

    private CameraTools() {}

    public static List<McpTool> all() {
        return ALL;
    }

    // ── tools ─────────────────────────────────────────────────────────────────────────────────────────────────

    static final class CameraSnapshotTool implements McpTool {
        @Override public String name() { return CAMERA_SNAPSHOT; }

        @Override public String title() { return "Camera snapshot"; }

        @Override public String description() {
            return "One still frame from the front, rear, left or right camera, or all of them in one mosaic (the car "
                    + "maps cameras per model; tiles lists the mosaic top-left, top-right, bottom-left, bottom-right). "
                    + "Returns capturedAt — always tell the user when the frame was taken (clockUnset instead when "
                    + "the car's clock isn't set). If the cameras are off the "
                    + "car wakes them for this (a few seconds, at most once every 2 minutes) and may answer busy with "
                    + "retryAfterSec, or car_asleep when the battery is too low for the cameras; it also answers busy "
                    + "while the car's own camera view is using the cameras or another snapshot is being taken. On "
                    + "DiLink 5 cars stills work only while the car is on or Sentry/recording is using the cameras "
                    + "(otherwise car_asleep: the car can't be woken for one). A "
                    + "frame can also come from the latest event clip (source event_clip) when this car can't take a "
                    + "live picture. Cars whose camera feed is one combined picture only support all. No live stream.";
        }

        @Override public JSONObject inputSchema() {
            return McpSchema.object()
                    .enumeration("camera", "Which camera: front, rear, left, right, or all for one mosaic of the four",
                            CameraViews.FRONT, CameraViews.REAR, CameraViews.LEFT, CameraViews.RIGHT, CameraViews.ALL)
                    .required("camera")
                    .build();
        }

        @Override public McpScope scope() { return McpScope.READ; }

        @Override public String rateBucket() { return BUCKET; }

        @Override public McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception {
            return CameraLive.snapshot(cameraArg(args));
        }
    }

    static final class EventSnapshotTool implements McpTool {
        @Override public String name() { return EVENT_SNAPSHOT; }

        @Override public String title() { return "Sentry event snapshot"; }

        @Override public String description() {
            return "A still from one Sentry event (event_id from list_sentry_events), with the event's time and kind "
                    + "(clockUnset instead of time when the car's clock wasn't set). frame is detection (the event's "
                    + "own still: the moment it fired, boxed when an object was detected) or clip (a frame cut from "
                    + "the event's video). not_found when the event has been deleted.";
        }

        @Override public JSONObject inputSchema() {
            return McpSchema.object()
                    .string("event_id", "Event id from list_sentry_events or get_sentry_status", 32)
                    .pattern("event_id", EVENT_ID_PATTERN)
                    .required("event_id")
                    .build();
        }

        @Override public McpScope scope() { return McpScope.READ; }

        @Override public String rateBucket() { return BUCKET; }

        @Override public McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception {
            return CameraClips.eventSnapshot(eventIdArg(args));
        }
    }

    // ── arguments ─────────────────────────────────────────────────────────────────────────────────────────────

    /** The validated {@code camera} argument (lower-case). */
    static String cameraArg(JSONObject args) throws McpArgs.Invalid {
        McpArgs.onlyKeys(args, CAMERA_KEYS);
        return McpArgs.oneOf(args, "camera", CameraViews.CAMERAS, true);
    }

    /** The validated {@code event_id}: a recordings-index id (32 hex digits), lower-case. */
    static String eventIdArg(JSONObject args) throws McpArgs.Invalid {
        McpArgs.onlyKeys(args, EVENT_KEYS);
        String id = McpArgs.id(args, "event_id", true).toLowerCase(Locale.ROOT);
        if (!isEventId(id)) {
            throw new McpArgs.Invalid("'event_id' is not an event id; use an id from list_sentry_events");
        }
        return id;
    }

    static boolean isEventId(String s) {
        if (s == null || s.length() != 32) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    // ── results ───────────────────────────────────────────────────────────────────────────────────────────────

    /** A live still: {@code {camera, capturedAt, ageSec, source:"live", wokeCameras[, tiles]}} and the JPEG. */
    static McpToolResult liveResult(String camera, long capturedAtMs, long nowMs, byte[] jpeg, boolean woke,
                                    String[] tiles, ZoneId zone) {
        JSONObject info = snapshotInfo(camera, capturedAtMs, nowMs, SOURCE_LIVE, woke, tiles, null, zone);
        return McpToolResult.image(info, jpeg, MIME_JPEG)
                .audit(label(camera) + ", live" + (woke ? ", woke cameras" : ""));
    }

    /** A frame of an event clip: the clip's time, {@code source:"event_clip"} and its {@code eventId}. */
    static McpToolResult clipResult(String camera, long clipTimeMs, long nowMs, byte[] jpeg, String eventId,
                                    String[] tiles, ZoneId zone) {
        JSONObject info = snapshotInfo(camera, clipTimeMs, nowMs, SOURCE_EVENT_CLIP, false, tiles, eventId, zone);
        return McpToolResult.image(info, jpeg, MIME_JPEG).audit(label(camera) + ", event clip");
    }

    /** An event still: {@code {id, time, kind, frame}} ({@code clockUnset} instead of a pre-2020 time) and the JPEG. */
    static McpToolResult eventResult(String id, long timeMs, String kind, String frame, byte[] jpeg, ZoneId zone) {
        JSONObject info = new JSONObject();
        put(info, "id", id);
        if (timeMs >= ReadFormat.CLOCK_FLOOR_MS) {
            put(info, "time", isoTime(timeMs, zone));
        } else {
            // Recorded while the head unit's clock wasn't set: no time to give.
            put(info, "clockUnset", true);
        }
        put(info, "kind", kind);
        put(info, "frame", frame);
        return McpToolResult.image(info, jpeg, MIME_JPEG)
                .audit("event " + id + ", " + (FRAME_DETECTION.equals(frame) ? "detection still" : "clip frame"));
    }

    static JSONObject snapshotInfo(String camera, long capturedAtMs, long nowMs, String source, boolean woke,
                                   String[] tiles, String eventId, ZoneId zone) {
        JSONObject info = new JSONObject();
        put(info, "camera", camera);
        long ageSec = Math.max(0L, (nowMs - capturedAtMs) / 1000L);
        if (capturedAtMs >= ReadFormat.CLOCK_FLOOR_MS) {
            put(info, "capturedAt", isoTime(capturedAtMs, zone));
            put(info, "ageSec", ageSec);
        } else {
            // The head unit's clock wasn't set (a time before 2020, the read tools' floor): no time to give.
            put(info, "clockUnset", true);
            // A live frame was taken just now on the same clock, so its age still holds.
            if (SOURCE_LIVE.equals(source)) put(info, "ageSec", ageSec);
        }
        put(info, "source", source);
        put(info, "wokeCameras", woke);
        if (tiles != null) put(info, "tiles", new JSONArray(Arrays.asList(tiles)));
        if (eventId != null) put(info, "eventId", eventId);
        return info;
    }

    /** {@code busy} with {@code details.retryAfterSec} (and {@code wokeCameras} when this call woke them). */
    static McpToolResult busy(int retryAfterSec, String message, boolean woke, String audit) {
        JSONObject details = new JSONObject();
        put(details, "retryAfterSec", Math.max(1, retryAfterSec));
        if (woke) put(details, "wokeCameras", true);
        return McpToolResult.error(McpErrors.BUSY, message, details).audit(audit);
    }

    static McpToolResult refuse(String code, String message, String audit) {
        return McpToolResult.error(code, message).audit(audit);
    }

    /**
     * ISO-8601 at second precision with the car's UTC offset, e.g. {@code 2026-12-20T09:41:07+08:00}: the same
     * shape the read tools use for their times.
     */
    static String isoTime(long epochMs, ZoneId zone) {
        return ISO.format(Instant.ofEpochMilli(epochMs).atZone(zone));
    }

    /** Activity-log wording: "rear camera", "all cameras". */
    static String label(String camera) {
        return CameraViews.ALL.equals(camera) ? "all cameras" : camera + " camera";
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
