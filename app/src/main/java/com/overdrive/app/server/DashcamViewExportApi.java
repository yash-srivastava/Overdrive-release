package com.overdrive.app.server;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.server.timeline.RecordingSpanHints;
import com.overdrive.app.server.timeline.SpanRules;
import com.overdrive.app.server.timeline.TimelineData;
import com.overdrive.app.storage.StorageManager;
import com.overdrive.app.storage.removable.RemovableStorageFs;
import com.overdrive.app.surveillance.CameraLoadProbe;
import com.overdrive.app.surveillance.DashcamViewExporter;
import com.overdrive.app.surveillance.RangeCopyExporter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * "Export Dashcam view": renders a grid + windshield range into one shareable replay_*.mp4 in the
 * recordings folder (listed, downloadable and backed up like an instant replay). One job at a time,
 * only on request, only while parked. It may run while the cameras are only monitoring (Sentry /
 * Proximity Guard armed, nothing being written): it then runs slower than real time, pauses while the
 * camera load rises above its parked baseline, and stops within one wait slice when a recording,
 * event clip, pre-roll flush, live view or ACC ON starts ({@link CameraLoadProbe}).
 *
 * The same job also saves the plain grid ("layout":"grid"): the clips are joined without re-encoding
 * ({@link RangeCopyExporter}), so the range may be longer and several picked clips can be joined.
 * "layout":"camera" with "camera":"front"|"right"|"rear"|"left" re-encodes that one 2x2 tile at its
 * recorded size, through the same renderer and gates as the Dashcam view.
 *
 * <pre>
 * GET  /api/recordings/dashcam-view/available?ids=a,b  ids whose clip can be exported (+ "grid", "camera")
 * POST /api/recordings/dashcam-view/export {"id"} | {"from","to"} | {"ids":[..]} (grid or camera),
 *      optional "layout":"dashcam"|"grid"|"camera", "camera", "audio":true|false  start (202) or refuse (409 + code)
 * POST /api/recordings/dashcam-view/excerpt {"id","fp","startMs","endMs","layout"} clip-relative grid or camera
 * GET  /api/recordings/dashcam-view/export             job status and progress
 * POST /api/recordings/dashcam-view/cancel             cancel the running job
 * </pre>
 */
public final class DashcamViewExportApi {
    private static final DaemonLogger logger = DaemonLogger.getInstance("DashcamViewExport");

    static final String PREFIX = "/api/recordings/dashcam-view/";
    public static final long MAX_RANGE_MS = 5L * 60_000L;
    // Grid copies only read and write files, so they may cover much more.
    public static final long MAX_COPY_RANGE_MS = 60L * 60_000L;
    // One MP4 file: FAT32 and the muxer's 32-bit offsets both stop at 4 GiB.
    public static final long MAX_COPY_BYTES = 3_900L * 1024L * 1024L;
    // One camera is re-encoded on the head unit like the Dashcam view, at a quarter of the pixels.
    public static final long MAX_CAMERA_RANGE_MS = 15L * 60_000L;
    private static final long MIN_RANGE_MS = 1_000L;
    // Room kept free for the recorders after the export (same as an instant replay).
    private static final long RESERVE_BYTES = 200L * 1024L * 1024L;
    // The job stops when the volume drops below this while writing.
    private static final long MIN_FREE_WHILE_WRITING = 100L * 1024L * 1024L;
    private static final int MAX_IDS = 50;
    private static final long AVAILABLE_TTL_MS = 30_000L;
    private static final Set<String> LEADER_TYPES =
            new HashSet<>(Arrays.asList("normal", "sentry", "proximity"));
    private static final List<String> ROLES = Arrays.asList("front", "right", "rear", "left");

    private DashcamViewExportApi() {}

    /** @return true when handled */
    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        if (!path.startsWith(PREFIX)) return false;
        String rest = path.substring(PREFIX.length());
        String query = "";
        int q = rest.indexOf('?');
        if (q >= 0) {
            query = rest.substring(q + 1);
            rest = rest.substring(0, q);
        }
        if (rest.equals("available") && "GET".equals(method)) {
            serveAvailable(out, query);
            return true;
        }
        if (rest.equals("export") && "GET".equals(method)) {
            JSONObject res = new JSONObject();
            res.put("success", true);
            Job job = current;
            res.put("job", job != null ? job.json() : JSONObject.NULL);
            HttpResponse.sendJson(out, res.toString());
            return true;
        }
        if ((rest.equals("export") || rest.equals("excerpt")) && "POST".equals(method)) {
            startExport(out, body, rest.equals("excerpt"));
            return true;
        }
        if (rest.equals("cancel") && "POST".equals(method)) {
            Job job = current;
            if (job != null && job.running()) {
                job.cancel = true;
                job.abort.abort("cancelled");
            }
            JSONObject res = new JSONObject();
            res.put("success", true);
            res.put("job", job != null ? job.json() : JSONObject.NULL);
            HttpResponse.sendJson(out, res.toString());
            return true;
        }
        HttpResponse.sendJson(out, 404, error("not_found", "Unknown endpoint").toString());
        return true;
    }

    private static JSONObject error(String code, String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("success", false);
            o.put("code", code);
            o.put("error", message);
        } catch (Exception ignored) {
        }
        return o;
    }

    // ------------------------------------------------------------------ gate

    /**
     * Null when an export may run now, else the refusal code. Cheap; also polled while a job runs as a
     * backup to the {@link CameraLoadProbe} start signal. Monitoring alone (pano running, nothing being
     * written) is allowed.
     */
    static String busyReason() {
        // Not "busy": the web page reads that code as "an export is already running".
        if (!CameraDaemon.isRunning() || CameraDaemon.isProcessRestartPending()) return "camera_busy";
        if (!CameraDaemon.isAccOffAdmitted()) return "acc_on";
        com.overdrive.app.surveillance.GpuSurveillancePipeline pano = CameraDaemon.getGpuPipeline();
        if (pano != null) {
            if (pano.isRecording() || pano.getPendingRecordingPrefix() != null) return "recording";
            if (pano.isStreamingEnabled()) return "live_view";
            try {
                com.overdrive.app.surveillance.GpuMosaicRecorder rec = pano.getRecorder();
                com.overdrive.app.surveillance.HardwareEventRecorderGpu enc = rec != null ? rec.getEncoder() : null;
                if (enc != null && enc.isPreRecordFlushInProgress()) return "recording";
            } catch (Throwable ignored) {
            }
        }
        com.overdrive.app.camera.OemDashcamPipeline oem = CameraDaemon.getOemDashcamPipeline();
        if (oem != null && oem.isRecording()) return "recording";
        return null;
    }

    /** True while the recorder writes to the card (sentry event, pre-record flush). */
    private static boolean recorderWriting() {
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline pano = CameraDaemon.getGpuPipeline();
            com.overdrive.app.surveillance.GpuMosaicRecorder rec = pano != null ? pano.getRecorder() : null;
            com.overdrive.app.surveillance.HardwareEventRecorderGpu enc = rec != null ? rec.getEncoder() : null;
            return enc != null && enc.isWritingToFile();
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean monitoring() {
        com.overdrive.app.surveillance.GpuSurveillancePipeline pano = CameraDaemon.getGpuPipeline();
        com.overdrive.app.camera.OemDashcamPipeline oem = CameraDaemon.getOemDashcamPipeline();
        return (pano != null && pano.isRunning()) || (oem != null && oem.isRunning());
    }

    private static String gateMessage(String code) {
        if ("acc_on".equals(code)) return "Saving runs only while the car is parked. Turn the car off and try again.";
        if ("recording".equals(code)) return "The car is recording right now. Try again when it's done.";
        if ("live_view".equals(code)) return "Close the live camera view, then try again.";
        if ("codecs_busy".equals(code)) return "The car's video hardware is busy. Try again later.";
        return "The camera service is busy. Try again in a moment.";
    }

    // ------------------------------------------------------------------ planning

    static final class Plan {
        final long from;
        final long to;
        final List<DashcamViewExporter.Item> leaders = new ArrayList<>();
        final List<DashcamViewExporter.Item> followers = new ArrayList<>();
        /** Grid copy (no re-encode) instead of the Dashcam view render. */
        boolean copy;
        boolean audio = true;
        /** Copy only: source bytes the range covers (the output is about this size). */
        long bytes;
        /** Single camera: the role whose tile is saved; null otherwise. */
        String camera;
        /** Single camera: the clips' played time; gaps between them are left out of the video. */
        long playMs;

        Plan(long from, long to) {
            this.from = from;
            this.to = to;
        }
    }

    static final class Refusal extends Exception {
        final String code;

        Refusal(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** Leader (grid) and follower (windshield) clips for [from, to); throws when the view isn't available. */
    static Plan plan(long from, long to, String prefer) throws Refusal {
        if (to - from < MIN_RANGE_MS) throw new Refusal("range", "The range is too short.");
        if (to - from > MAX_RANGE_MS) throw new Refusal("range", "Export at most 5 minutes at a time.");
        List<TimelineData.PlanItem> grid;
        List<TimelineData.PlanItem> oem;
        try {
            grid = TimelineData.playbackPlan(from, to, LEADER_TYPES, prefer);
            oem = TimelineData.playbackPlan(from, to, null, null, true);
        } catch (Throwable t) {
            throw new Refusal("index", "The recordings index is not ready yet. Try again shortly.");
        }
        Plan plan = new Plan(from, to);
        DashcamViewExporter.Grid first = null;
        long gridMs = 0;
        for (TimelineData.PlanItem p : grid) {
            TimelineData.ClipRef c = p.clip;
            if (c == null || isOem(c)) continue;
            File file = c.absPath != null ? new File(c.absPath) : null;
            DashcamViewExporter.Grid g = file != null && c.available
                    && SpanRules.SRC_WRITER.equals(c.spanSrc) ? gridFor(file) : null;
            if (g == null) throw new Refusal("unavailable", "Dashcam view isn't available for this range.");
            if (first == null) first = g;
            else if (g.width != first.width || g.height != first.height) {
                throw new Refusal("unavailable", "The range mixes recordings of different sizes.");
            }
            plan.leaders.add(new DashcamViewExporter.Item(file, c.start, p.playFromWall, p.playToWall, g));
            gridMs += p.playToWall - p.playFromWall;
        }
        if (gridMs < MIN_RANGE_MS) throw new Refusal("unavailable", "Dashcam view isn't available for this range.");
        long oemMs = 0;
        for (TimelineData.PlanItem p : oem) {
            TimelineData.ClipRef c = p.clip;
            if (c == null || !c.available || c.absPath == null || !SpanRules.SRC_WRITER.equals(c.spanSrc)) continue;
            plan.followers.add(new DashcamViewExporter.Item(new File(c.absPath), c.start, p.playFromWall,
                    p.playToWall, null));
            oemMs += p.playToWall - p.playFromWall;
        }
        if (oemMs < MIN_RANGE_MS) {
            throw new Refusal("no_dashcam", "No windshield camera recording covers this range.");
        }
        return plan;
    }

    /** Grid clips for [from, to), joined as recorded; no sidecar geometry needed. */
    static Plan planCopy(long from, long to, String prefer) throws Refusal {
        return planCopy(from, to, prefer, null);
    }

    /** As {@link #planCopy(long, long, String)}, or with {@code camera} one tile of the same clips. */
    static Plan planCopy(long from, long to, String prefer, String camera) throws Refusal {
        if (to - from < MIN_RANGE_MS) throw new Refusal("range", "The range is too short.");
        checkLength(to - from, camera);
        List<TimelineData.PlanItem> grid;
        try {
            grid = TimelineData.playbackPlan(from, to, LEADER_TYPES, prefer);
        } catch (Throwable t) {
            throw new Refusal("index", "The recordings index is not ready yet. Try again shortly.");
        }
        Plan plan = newPlan(from, to, camera);
        for (TimelineData.PlanItem p : grid) addCopy(plan, p.clip, p.playFromWall, p.playToWall);
        if (plan.leaders.isEmpty()) throw new Refusal("unavailable", "No recordings cover this range.");
        capSize(plan);
        return plan;
    }

    /** The picked clips, each whole, in time order (a clip overlapping the previous one starts after it). */
    static Plan planIds(List<TimelineData.ClipRef> clips) throws Refusal {
        return planIds(clips, null);
    }

    /** As {@link #planIds(List)}, or with {@code camera} one tile of the picked clips. */
    static Plan planIds(List<TimelineData.ClipRef> clips, String camera) throws Refusal {
        List<TimelineData.ClipRef> sorted = new ArrayList<>(clips);
        java.util.Collections.sort(sorted, (a, b) -> Long.compare(a.start, b.start));
        List<long[]> spans = new ArrayList<>();
        List<TimelineData.ClipRef> kept = new ArrayList<>();
        long total = 0;
        long prevTo = Long.MIN_VALUE;
        for (TimelineData.ClipRef c : sorted) {
            if (c == null || c.end == null || !LEADER_TYPES.contains(c.type) || isOem(c)) {
                throw new Refusal("unavailable", "One of the picked recordings can't be joined.");
            }
            long from = Math.max(c.start, prevTo);
            if (c.end - from < MIN_RANGE_MS) continue;
            spans.add(new long[]{from, c.end});
            kept.add(c);
            total += c.end - from;
            prevTo = c.end;
        }
        if (kept.isEmpty()) throw new Refusal("unavailable", "No recordings to join.");
        checkLength(total, camera);
        Plan plan = newPlan(spans.get(0)[0], prevTo, camera);
        for (int i = 0; i < kept.size(); i++) addCopy(plan, kept.get(i), spans.get(i)[0], spans.get(i)[1]);
        if (plan.leaders.isEmpty()) throw new Refusal("unavailable", "No recordings to join.");
        capSize(plan);
        return plan;
    }

    /** Pin a selection to its source. A wall-clock query could choose a different overlapping clip. */
    static Plan planExcerpt(TimelineData.ClipRef clip, String fingerprint, long startMs, long endMs,
                            String camera) throws Refusal {
        if (clip == null || clip.end == null || !clip.available || clip.absPath == null
                || !LEADER_TYPES.contains(clip.type) || isOem(clip) || !clip.fp().equals(fingerprint)) {
            throw new Refusal("unavailable", "Recording unavailable or replaced.");
        }
        long span = clip.end - clip.start;
        if (startMs < 0 || endMs <= startMs || endMs > span || endMs - startMs < MIN_RANGE_MS) {
            throw new Refusal("range", "Select at least one second within the recording.");
        }
        checkLength(endMs - startMs, camera);
        Plan plan = newPlan(clip.start + startMs, clip.start + endMs, camera);
        addCopy(plan, clip, plan.from, plan.to);
        capSize(plan);
        return plan;
    }

    private static Plan newPlan(long from, long to, String camera) {
        Plan plan = new Plan(from, to);
        plan.copy = camera == null;
        plan.camera = camera;
        return plan;
    }

    private static void checkLength(long ms, String camera) throws Refusal {
        if (camera != null && ms > MAX_CAMERA_RANGE_MS) {
            throw new Refusal("range_camera", "Save at most 15 minutes of one camera at a time.");
        }
        if (ms > MAX_COPY_RANGE_MS) throw new Refusal("range_grid", "Export at most 60 minutes at a time.");
    }

    private static void capSize(Plan plan) throws Refusal {
        if (plan.copy && estimateBytes(plan) > MAX_COPY_BYTES) {
            throw new Refusal("size_grid", "The video would be over 3.9 GB, more than one file can hold. "
                    + "Choose a shorter range or fewer recordings.");
        }
    }

    private static void addCopy(Plan plan, TimelineData.ClipRef c, long from, long to) throws Refusal {
        if (c == null || isOem(c) || !c.available || c.absPath == null || to <= from) return;
        File file = new File(c.absPath);
        DashcamViewExporter.Grid g = null;
        if (plan.camera != null) {
            g = cameraGrid(c, file);
            if (g == null) throw new Refusal("no_tiles", "One camera can't be cut out of these recordings.");
            DashcamViewExporter.Grid first = plan.leaders.isEmpty() ? g : plan.leaders.get(0).grid;
            if (g.width != first.width || g.height != first.height) {
                throw new Refusal("mixed_sizes", "The recordings were saved at different sizes.");
            }
            plan.playMs += to - from;
        }
        plan.leaders.add(new DashcamViewExporter.Item(file, c.start, from, to, g));
        long span = c.end != null ? c.end - c.start : 0L;
        plan.bytes += span > 0 ? Math.round((double) c.sizeBytes * Math.min(1.0, (to - from) / (double) span))
                : c.sizeBytes;
    }

    /** The clip's tiles for cutting one camera out: only its sidecar grid block proves them (cached). */
    static DashcamViewExporter.Grid cameraGrid(TimelineData.ClipRef c, File mp4) {
        return "dashcam".equals(c.layout) ? null : gridFor(mp4);
    }

    private static boolean isOem(TimelineData.ClipRef c) {
        return "oemDashcam".equals(c.type) || "single".equals(c.layout);
    }

    private static final Map<String, Object> GRID_CACHE = new LinkedHashMap<String, Object>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
            return size() > 256;
        }
    };
    private static final Object NO_GRID = new Object();

    /** The clip's sidecar grid block per the #1414 contract parsing rule, or null. */
    static DashcamViewExporter.Grid gridFor(File mp4) {
        File parent = mp4.getParentFile();
        if (parent == null || !mp4.getName().endsWith(".mp4")) return null;
        File json = new File(parent, mp4.getName().substring(0, mp4.getName().length() - 4) + ".json");
        RemovableStorageFs.FileStamp stamp;
        try {
            stamp = RemovableStorageFs.fileStamp(json);
        } catch (Throwable t) {
            return null;
        }
        if (stamp == null || stamp.length <= 0) return null;
        String key = json.getAbsolutePath() + "|" + stamp.length + "|" + stamp.mtime;
        synchronized (GRID_CACHE) {
            Object hit = GRID_CACHE.get(key);
            if (hit != null) return hit == NO_GRID ? null : (DashcamViewExporter.Grid) hit;
        }
        DashcamViewExporter.Grid g = null;
        try {
            if (stamp.length <= 1_048_576) {
                JSONObject root = new JSONObject(new String(RemovableStorageFs.readAllBytes(json),
                        StandardCharsets.UTF_8));
                g = parseGrid(root.optJSONObject("grid"));
            }
        } catch (Throwable ignored) {
            g = null;
        }
        synchronized (GRID_CACHE) {
            GRID_CACHE.put(key, g != null ? g : NO_GRID);
        }
        return g;
    }

    static DashcamViewExporter.Grid parseGrid(JSONObject grid) {
        if (grid == null || grid.optInt("v", 0) != 1) return null;
        JSONObject frame = grid.optJSONObject("frame");
        JSONArray tiles = grid.optJSONArray("tiles");
        JSONObject dash = grid.optJSONObject("dashcam");
        if (frame == null || tiles == null || dash == null || tiles.length() != 4) return null;
        DashcamViewExporter.Grid g = new DashcamViewExporter.Grid();
        g.width = frame.optInt("width", 0);
        g.height = frame.optInt("height", 0);
        if (g.width < 2 || g.width > 8192 || g.height < 2 || g.height > 8192) return null;
        List<String> order = new ArrayList<>(4);
        for (int i = 0; i < 4; i++) {
            String role = tiles.optString(i, "");
            if (!ROLES.contains(role) || order.contains(role)) return null;
            order.add(role);
            g.roles[i] = role;
        }
        double aspect = grid.optDouble("aspect", Double.NaN);
        if (!(aspect >= 0.25 && aspect <= 1.0)) return null;
        double split = dash.optDouble("split", Double.NaN);
        if (!(split > 0.0 && split < 1.0)) return null;
        JSONArray cells = dash.optJSONArray("cells");
        if (cells == null || cells.length() != 3) return null;
        for (int i = 0; i < 3; i++) {
            int tile = order.indexOf(cells.optString(i, ""));
            if (tile < 0) return null;
            g.cellTiles[i] = tile;
        }
        g.aspect = (float) aspect;
        g.split = (float) split;
        g.raw = grid.optBoolean("raw", false);
        int strip = grid.optInt("strip", 0);
        g.strip = strip > 0 && strip * 2 < g.height ? strip : 0;
        return g;
    }

    // ------------------------------------------------------------------ availability

    private static final Map<String, long[]> AVAILABLE_CACHE = new LinkedHashMap<String, long[]>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, long[]> eldest) {
            return size() > 512;
        }
    };

    private static void serveAvailable(OutputStream out, String query) throws Exception {
        String ids = null;
        for (String part : query.split("&")) {
            if (part.startsWith("ids=")) ids = java.net.URLDecoder.decode(part.substring(4), "UTF-8");
        }
        JSONArray ok = new JSONArray();
        JSONArray capped = new JSONArray();
        JSONArray grid = new JSONArray();
        JSONArray camera = new JSONArray();
        if (ids != null) {
            int n = 0;
            for (String id : ids.split(",")) {
                if (!id.matches("[a-fA-F0-9]{32}") || n++ >= MAX_IDS) continue;
                int a = availableFor(id);
                if (a > 0) ok.put(id);
                if (a > 1) capped.put(id);
                if (copyable(id)) {
                    grid.put(id);
                    if (cameraReady(id)) camera.put(id);
                }
            }
        }
        JSONObject res = new JSONObject();
        res.put("success", true);
        res.put("ids", ok);
        // Clips longer than maxSeconds: only their first maxSeconds are saved.
        res.put("capped", capped);
        res.put("maxSeconds", MAX_RANGE_MS / 1000L);
        // Clips that can be saved as the recorded grid (alone or joined with other picked clips).
        res.put("grid", grid);
        res.put("gridMaxSeconds", MAX_COPY_RANGE_MS / 1000L);
        // Clips one camera can be saved from (re-encoded on the car, like the Dashcam view).
        res.put("camera", camera);
        res.put("cameraMaxSeconds", MAX_CAMERA_RANGE_MS / 1000L);
        HttpResponse.sendJson(out, res.toString());
    }

    /** 0 not exportable, 1 exportable, 2 exportable but longer than the cap (first part saved). */
    private static int availableFor(String id) {
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (AVAILABLE_CACHE) {
            long[] hit = AVAILABLE_CACHE.get(id);
            if (hit != null && now - hit[0] < AVAILABLE_TTL_MS) return (int) hit[1];
        }
        int ok = 0;
        try {
            TimelineData.ClipRef c = TimelineData.clip(id);
            long[] range = rangeFor(c);
            if (range != null && plan(range[0], range[1], c.type) != null) {
                ok = c.end - c.start > MAX_RANGE_MS ? 2 : 1;
            }
        } catch (Refusal r) {
            ok = 0;
        } catch (Throwable t) {
            return 0; // index unavailable: not cached
        }
        synchronized (AVAILABLE_CACHE) {
            AVAILABLE_CACHE.put(id, new long[]{now, ok});
        }
        return ok;
    }

    private static boolean copyable(String id) {
        try {
            TimelineData.ClipRef c = TimelineData.clip(id);
            return c != null && c.end != null && c.available && c.absPath != null
                    && LEADER_TYPES.contains(c.type) && !isOem(c) && c.end - c.start >= MIN_RANGE_MS;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean cameraReady(String id) {
        try {
            TimelineData.ClipRef c = TimelineData.clip(id);
            return cameraGrid(c, new File(c.absPath)) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** The clip's own span, capped to {@link #MAX_RANGE_MS} from its start; null when not exportable. */
    private static long[] rangeFor(TimelineData.ClipRef c) {
        if (c == null || c.end == null || !LEADER_TYPES.contains(c.type) || isOem(c)) return null;
        long end = Math.min(c.end, c.start + MAX_RANGE_MS);
        return end - c.start >= MIN_RANGE_MS ? new long[]{c.start, end} : null;
    }

    // ------------------------------------------------------------------ jobs

    static final class Job {
        final String sourceId;
        final long from;
        final long to;
        final long startedAt = System.currentTimeMillis();
        String layout = "dashcam";
        String camera;
        volatile String state = "running";
        volatile float progress;
        volatile String code;
        volatile String error;
        volatile String filename;
        volatile String recordingId;
        /** Non-null when the save is fine but the recordings limit will now remove older clips. */
        volatile String note;
        volatile boolean cancel;
        volatile boolean paused;
        volatile Thread thread;
        final DashcamViewExporter.Abort abort = new DashcamViewExporter.Abort();

        Job(String sourceId, long from, long to) {
            this.sourceId = sourceId;
            this.from = from;
            this.to = to;
        }

        boolean running() {
            return "running".equals(state);
        }

        JSONObject json() throws Exception {
            JSONObject o = new JSONObject();
            o.put("state", state);
            o.put("layout", layout);
            o.put("camera", camera != null ? camera : JSONObject.NULL);
            o.put("progress", Math.round(progress * 1000f) / 1000.0);
            o.put("paused", paused);
            o.put("sourceId", sourceId != null ? sourceId : JSONObject.NULL);
            o.put("from", from);
            o.put("to", to);
            o.put("startedAt", startedAt);
            o.put("code", code != null ? code : JSONObject.NULL);
            o.put("error", error != null ? error : JSONObject.NULL);
            o.put("filename", filename != null ? filename : JSONObject.NULL);
            o.put("id", recordingId != null ? recordingId : JSONObject.NULL);
            o.put("note", note != null ? note : JSONObject.NULL);
            o.put("videoUrl", recordingId != null ? "/video/id/" + recordingId : JSONObject.NULL);
            return o;
        }
    }

    private static volatile Job current;
    private static final Object START_LOCK = new Object();

    private static void startExport(OutputStream out, String body, boolean excerpt) throws Exception {
        JSONObject req;
        try {
            req = new JSONObject(body != null && !body.isEmpty() ? body : "{}");
        } catch (Throwable t) {
            HttpResponse.sendJson(out, 400, error("bad_request", "Invalid request").toString());
            return;
        }
        Job job;
        synchronized (START_LOCK) {
            Job running = current;
            if (running != null && running.running()) {
                HttpResponse.sendJson(out, 409, error("busy", "An export is already running.").toString());
                return;
            }
            final long epoch = CameraLoadProbe.busyEpoch();
            String gate = busyReason();
            if (gate != null) {
                HttpResponse.sendJson(out, 409, error(gate, gateMessage(gate)).toString());
                return;
            }
            String sourceId = null;
            long from;
            long to;
            String prefer = null;
            String layout = req.optString("layout", "dashcam");
            boolean copy = "grid".equals(layout);
            String camera = null;
            try {
                if ("camera".equals(layout)) {
                    camera = req.optString("camera", "");
                    if (!ROLES.contains(camera)) throw new Refusal("bad_request", "Unknown camera");
                } else if (!copy && !"dashcam".equals(layout)) {
                    throw new Refusal("bad_request", "Unknown layout");
                }
                boolean tiles = copy || camera != null;
                JSONArray ids = req.optJSONArray("ids");
                String id = req.optString("id", "");
                if (excerpt && (!tiles || ids != null || id.isEmpty())) {
                    throw new Refusal("bad_request", "Select one recording for the excerpt.");
                }
                Plan picked = null;
                if (ids != null) {
                    if (!tiles) throw new Refusal("bad_request", "Several recordings can't be joined as the Dashcam view");
                    if (ids.length() == 0 || ids.length() > MAX_IDS) throw new Refusal("bad_request", "Invalid recording ids");
                    List<TimelineData.ClipRef> clips = new ArrayList<>();
                    for (int i = 0; i < ids.length(); i++) {
                        String one = ids.optString(i, "");
                        if (!one.matches("[a-fA-F0-9]{32}")) throw new Refusal("bad_request", "Invalid recording id");
                        try {
                            clips.add(TimelineData.clip(one));
                        } catch (Throwable t) {
                            throw new Refusal("index", "The recordings index is not ready yet. Try again shortly.");
                        }
                    }
                    picked = planIds(clips, camera);
                    from = picked.from;
                    to = picked.to;
                } else if (!id.isEmpty()) {
                    if (!id.matches("[a-fA-F0-9]{32}")) throw new Refusal("bad_request", "Invalid recording id");
                    TimelineData.ClipRef c;
                    try {
                        c = TimelineData.clip(id);
                    } catch (Throwable t) {
                        throw new Refusal("index", "The recordings index is not ready yet. Try again shortly.");
                    }
                    if (excerpt) {
                        picked = planExcerpt(c, req.optString("fp"), req.optLong("startMs", -1),
                                req.optLong("endMs", -1), camera);
                        File file = new File(c.absPath);
                        if (!RecordingsApiHandler.indexPathAllowed(file)
                                || RemovableStorageFs.matchReadableFile(file, c.sizeBytes, c.mp4Mtime)
                                != RemovableStorageFs.FileMatch.MATCH) {
                            throw new Refusal("unavailable", "Recording unavailable or replaced.");
                        }
                        from = picked.from;
                        to = picked.to;
                    } else {
                        long[] range = tiles ? (copyable(id) ? new long[]{c.start, c.end} : null) : rangeFor(c);
                        if (range == null) throw new Refusal("unavailable", tiles ? "This recording can't be saved as one video."
                                : "Dashcam view isn't available for this recording.");
                        sourceId = id;
                        from = range[0];
                        to = range[1];
                        prefer = c.type;
                    }
                } else {
                    from = req.optLong("from", 0L);
                    to = req.optLong("to", 0L);
                    if (from <= 0 || to <= from) throw new Refusal("bad_request", "Invalid range");
                }
                Plan plan = picked != null ? picked
                        : tiles ? planCopy(from, to, prefer, camera) : plan(from, to, prefer);
                plan.audio = req.optBoolean("audio", true);
                File dir = outputDirFor(plan);
                // The card can drop for a few seconds around ACC OFF: then the job waits for it.
                File output = dirReady(dir) ? prepareOutput(plan, dir) : null;
                job = new Job(sourceId, from, to);
                job.layout = copy ? "grid" : camera != null ? "camera" : "dashcam";
                job.camera = camera;
                job.filename = output != null ? output.getName() : null;
                launch(job, plan, dir, output, epoch);
            } catch (Refusal r) {
                HttpResponse.sendJson(out, "bad_request".equals(r.code) ? 400 : 409,
                        error(r.code, r.getMessage()).toString());
                return;
            }
            current = job;
        }
        JSONObject res = new JSONObject();
        res.put("success", true);
        res.put("job", job.json());
        HttpResponse.sendJson(out, 202, res.toString());
    }

    /** Estimated output bytes: encoder bitrate (upper bound) plus audio and container slack. */
    static long estimateBytes(Plan plan) {
        if (plan.copy) return plan.bytes + plan.bytes / 50 + 1_048_576L;
        DashcamViewExporter.Grid g = plan.leaders.get(0).grid;
        int gw = plan.camera != null ? g.width / 2 : g.width;
        int gh = plan.camera != null ? g.height / 2 : g.height;
        int w = Math.min(gw, DashcamViewExporter.MAX_OUTPUT_WIDTH);
        int h = Math.round((float) w * gh / gw);
        long seconds = ((plan.camera != null ? plan.playMs : plan.to - plan.from) + 999) / 1000;
        long video = (long) DashcamViewExporter.bitrateFor(w, h, 30) / 8L * seconds;
        return video + video / 10 + 24_000L * seconds + 1_048_576L;
    }

    /**
     * Where the export goes: the folder of the source grid clip when it is a recordings clip (cam_*),
     * else the recordings folder on the same volume. Never another volume.
     */
    static File outputDirFor(Plan plan) throws Refusal {
        File source = plan.leaders.get(0).file;
        File parent = source.getParentFile();
        if (parent != null && source.getName().startsWith("cam")) return parent;
        File dir;
        try {
            dir = StorageManager.getInstance().recordingsDirOnVolumeOf(source);
        } catch (Throwable t) {
            dir = null;
        }
        if (dir == null) throw new Refusal("storage", "The recordings folder isn't available.");
        return dir;
    }

    static boolean dirReady(File dir) {
        try {
            return StorageManager.getInstance().isRecordingsDirReady(dir);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Space, limit and file name in a ready {@code dir}; refuses when it can't take the video. */
    private static File prepareOutput(Plan plan, File dir) throws Refusal {
        long need = estimateBytes(plan);
        long free;
        StorageManager storage;
        try {
            storage = StorageManager.getInstance();
            if (!RemovableStorageFs.exists(dir) && !RemovableStorageFs.mkdirs(dir) && !RemovableStorageFs.exists(dir)) {
                throw new Refusal("storage", "The recordings folder can't be written.");
            }
            free = RemovableStorageFs.statFsAvailableBytes(dir.getAbsolutePath());
        } catch (Refusal r) {
            throw r;
        } catch (Throwable t) {
            throw new Refusal("storage", "The recordings storage can't be read.");
        }
        if (free < need + RESERVE_BYTES) {
            throw new Refusal("storage_full", "Not enough free space to save the video: it needs about "
                    + StorageManager.formatSize(need + RESERVE_BYTES) + " (including room kept for recording), "
                    + StorageManager.formatSize(Math.max(0L, free)) + " is free. Delete some recordings and try again.");
        }
        long limit = recordingsLimitBytes(storage);
        if (limit > 0 && need > limit / 2) {
            throw new Refusal("storage_limit", "This video would take more than half of the recordings storage limit ("
                    + StorageManager.formatSize(limit) + "). Choose a shorter clip or raise the limit.");
        }
        // Named by the range end like an instant replay (stamped at save time = clip end).
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(plan.to));
        for (int suffix = 0; suffix < 100; suffix++) {
            String name = "replay_" + stamp + (suffix == 0 ? "" : "_" + suffix) + ".mp4";
            File candidate = new File(dir, name);
            if (!RemovableStorageFs.exists(candidate) && !RemovableStorageFs.exists(tmpOf(candidate))) {
                return candidate;
            }
        }
        throw new Refusal("storage", "Couldn't pick an output file name.");
    }

    private static File tmpOf(File output) {
        return new File(output.getAbsolutePath() + ".tmp");
    }

    private static void launch(final Job job, final Plan plan, final File dir, final File output,
                               final long epoch) {
        final float strength;
        float s;
        try {
            s = com.overdrive.app.config.UnifiedConfigManager.getRectifyStrength() / 100f;
        } catch (Throwable t) {
            s = 0f;
        }
        strength = s;
        Thread t = com.overdrive.app.daemon.DaemonThreads.thread("DashcamViewExport", com.overdrive.app.daemon.DaemonThreads.Work.HOUSEKEEPING,
                () -> run(job, plan, dir, output, strength, epoch));
        job.thread = t;
        t.start();
    }

    private static final long STORAGE_WAIT_MS = 15_000L;

    /** Waits (bounded, cancellable) for the source's storage to come back, then picks the file. */
    private static File awaitOutput(Job job, Plan plan, File dir, DashcamViewExporter.Listener stop)
            throws DashcamViewExporter.ExportException {
        long deadline = android.os.SystemClock.elapsedRealtime() + STORAGE_WAIT_MS;
        while (!dirReady(dir)) {
            String r = stop.stopReason();
            if (r != null) throw new DashcamViewExporter.ExportException(r, "Stopped: " + r);
            if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                job.error = "The SD card isn't ready — try again in a moment.";
                throw new DashcamViewExporter.ExportException("storage_not_ready", job.error);
            }
            try {
                Thread.sleep(250L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DashcamViewExporter.ExportException("cancelled", "Cancelled");
            }
        }
        try {
            File output = prepareOutput(plan, dir);
            job.filename = output.getName();
            return output;
        } catch (Refusal r) {
            job.error = r.getMessage();
            throw new DashcamViewExporter.ExportException(r.code, r.getMessage());
        }
    }

    private static void run(Job job, Plan plan, File dir, File chosen, float strength, long epoch) {
        final File[] tmpRef = {chosen != null ? tmpOf(chosen) : null};
        final Health health = new Health();
        final Runnable busyListener = () -> job.abort.abort(CameraLoadProbe.lastBusyReason());
        final long[] nextCheck = {0L, 0L};
        final String[] stop = {null};
        DashcamViewExporter.Listener listener = new DashcamViewExporter.Listener() {
            @Override
            public String stopReason() {
                if (job.cancel) return "cancelled";
                if (stop[0] != null) return stop[0];
                // Start signal from the recorder / ACC / live view: stop on the next slice.
                if (CameraLoadProbe.busyEpoch() != epoch) {
                    String r = CameraLoadProbe.lastBusyReason();
                    stop[0] = r != null ? r : "recording";
                    return stop[0];
                }
                long now = android.os.SystemClock.elapsedRealtime();
                if (now < nextCheck[0]) return null;
                nextCheck[0] = now + 250L;
                String gate = busyReason();
                if (gate != null) {
                    stop[0] = gate;
                    return gate;
                }
                if (now < nextCheck[1]) return null;
                nextCheck[1] = now + 2_000L;
                try {
                    if (tmpRef[0] != null && RemovableStorageFs.statFsAvailableBytes(dir.getAbsolutePath())
                            < MIN_FREE_WHILE_WRITING) {
                        stop[0] = "storage_full";
                    }
                } catch (Throwable ignored) {
                }
                if (stop[0] == null && health.pausedTooLong()) stop[0] = "cameras_busy";
                return stop[0];
            }

            @Override
            public boolean shouldPause() {
                boolean p = monitoring() && health.degraded();
                job.paused = p;
                return p;
            }

            @Override
            public long minFrameIntervalMs() {
                // Monitoring: 10 fps (slower than the 15 fps recordings); idle cameras: 30 fps.
                return monitoring() ? 100L : 33L;
            }

            @Override
            public void onProgress(float fraction) {
                job.progress = Math.max(0f, Math.min(0.99f, fraction));
            }
        };
        boolean ok = false;
        File output = chosen;
        try {
            if (output == null) output = awaitOutput(job, plan, dir, listener);
            File tmp = tmpOf(output);
            tmpRef[0] = tmp;
            logger.info((plan.copy ? "Grid copy export " : plan.camera != null ? "Camera " + plan.camera + " export " : "Dashcam view export ") + job.from + ".." + job.to + " (" + plan.leaders.size()
                    + " grid, " + plan.followers.size() + " windshield clips) -> " + output.getName());
            // The recorder's start signal releases the export's codecs at once on a releaser thread.
            CameraLoadProbe.setBusyListener(busyListener);
            if (CameraLoadProbe.busyEpoch() != epoch) job.abort.abort(CameraLoadProbe.lastBusyReason());
            DashcamViewExporter.Result r;
            if (plan.copy) {
                r = RangeCopyExporter.run(plan.leaders, plan.audio, tmp, listener, DashcamViewExportApi::recorderWriting);
            } else {
                if (monitoring()) health.calibrate(listener);
                int[] inUse = codecsInUse();
                r = DashcamViewExporter.run(plan.leaders, plan.followers, plan.camera, plan.audio,
                        plan.from, plan.to, strength, tmp, inUse[0], inUse[1], job.abort, listener);
            }
            finish(job, output, tmp, plan);
            ok = true;
            logger.info("Dashcam view export saved " + output.getName() + " " + r.width + "x" + r.height
                    + " frames=" + r.frames + " audio=" + r.audio);
        } catch (DashcamViewExporter.ExportException e) {
            job.code = e.code;
            if (job.error == null) job.error = failureMessage(e.code, e.getMessage());
            logger.warn("Dashcam view export failed (" + e.code + "): " + e.getMessage());
        } catch (Throwable t) {
            job.code = "failed";
            job.error = failureMessage("failed", t.getMessage());
            logger.warn("Dashcam view export failed: " + t);
        } finally {
            CameraLoadProbe.clearBusyListener(busyListener);
            job.paused = false;
            if (!ok) {
                if (tmpRef[0] != null) RemovableStorageFs.delete(tmpRef[0]);
                job.state = "cancelled".equals(job.code) ? "cancelled" : "failed";
            }
        }
    }

    private static String failureMessage(String code, String detail) {
        if ("cancelled".equals(code)) return "Export cancelled.";
        if ("recording".equals(code)) return "Stopped because the car started recording.";
        if ("acc_on".equals(code)) return "Stopped because the car was switched on.";
        if ("live_view".equals(code)) return "Stopped because the live camera view was opened.";
        if ("cameras_busy".equals(code)) return "Stopped because the cameras stayed busy for too long.";
        if ("codecs_busy".equals(code)) return gateMessage(code);
        if ("storage_full".equals(code)) return "Stopped because the storage is almost full.";
        return "Export failed" + (detail != null && !detail.isEmpty() ? ": " + detail : ".");
    }

    /** Codec instances the camera pipelines hold (plus margin for thumbnails / timeline scrubbing). */
    private static int[] codecsInUse() {
        int enc = 0;
        com.overdrive.app.surveillance.GpuSurveillancePipeline pano = CameraDaemon.getGpuPipeline();
        com.overdrive.app.camera.OemDashcamPipeline oem = CameraDaemon.getOemDashcamPipeline();
        if (pano != null && pano.isRunning()) enc++;
        if (oem != null && oem.isRunning()) enc++;
        return new int[]{enc, 2};
    }

    /**
     * Camera load while monitoring, against a baseline measured just before the export starts:
     * Stage / DrawStage frame times, encoder backpressure, CPU-engine queue pressure, AI lane rate.
     * Pauses after ~0.6 s degraded, resumes after ~2 s healthy.
     */
    static final class Health {
        private static final long EVAL_MS = 200L;
        private static final long MAX_PAUSE_MS = 10L * 60_000L;
        private long baseStageNs;
        private long baseDrawNs;
        private double baseAiRate;
        private long lastEvalMs;
        private long lastPressure = -1;
        private long aiMarkFrames;
        private long aiMarkMs;
        private double aiRate = -1;
        private int bad;
        private int good;
        private boolean paused;
        private long pausedSinceMs;

        void calibrate(DashcamViewExporter.Listener stop) {
            long[] stage = new long[30];
            long[] draw = new long[30];
            long ai0 = CameraLoadProbe.aiFrames;
            long t0 = android.os.SystemClock.elapsedRealtime();
            for (int i = 0; i < stage.length; i++) {
                if (stop.stopReason() != null) return;
                stage[i] = CameraLoadProbe.stageNs;
                draw[i] = CameraLoadProbe.drawNs;
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            long dt = Math.max(1L, android.os.SystemClock.elapsedRealtime() - t0);
            baseAiRate = (CameraLoadProbe.aiFrames - ai0) * 1000.0 / dt;
            baseStageNs = p90(stage);
            baseDrawNs = p90(draw);
            logger.info("Export load baseline: stage=" + baseStageNs / 1_000_000 + "ms draw="
                    + baseDrawNs / 1_000_000 + "ms ai=" + String.format(Locale.US, "%.1f", baseAiRate) + "/s");
        }

        private static long p90(long[] v) {
            long[] c = v.clone();
            Arrays.sort(c);
            return c[(int) (c.length * 0.9)];
        }

        private static boolean over(long now, long base) {
            if (base <= 0 || now <= 0) return false;
            return now > Math.max(base + base / 2, base + 10_000_000L);
        }

        boolean degraded() {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastEvalMs < EVAL_MS) return paused;
            lastEvalMs = now;
            boolean worse = over(CameraLoadProbe.stageNs, baseStageNs) || over(CameraLoadProbe.drawNs, baseDrawNs);
            try {
                com.overdrive.app.surveillance.GpuSurveillancePipeline pano = CameraDaemon.getGpuPipeline();
                com.overdrive.app.surveillance.GpuMosaicRecorder rec = pano != null ? pano.getRecorder() : null;
                if (rec != null) {
                    if (rec.consecutiveSlowFrames() > 0) worse = true;
                    long pressure = rec.cpuPressureTotal();
                    if (lastPressure >= 0 && pressure > lastPressure) worse = true;
                    lastPressure = pressure;
                }
            } catch (Throwable ignored) {
            }
            if (aiMarkMs == 0L || now - aiMarkMs >= 2_000L) {
                long frames = CameraLoadProbe.aiFrames;
                if (aiMarkMs != 0L) aiRate = (frames - aiMarkFrames) * 1000.0 / (now - aiMarkMs);
                aiMarkFrames = frames;
                aiMarkMs = now;
            }
            if (baseAiRate >= 2.0 && aiRate >= 0 && aiRate < baseAiRate * 0.6) worse = true;
            if (worse) {
                bad++;
                good = 0;
            } else {
                good++;
                bad = 0;
            }
            if (!paused && bad >= 3) {
                paused = true;
                pausedSinceMs = now;
                logger.info("Export paused: camera load above parked baseline");
            } else if (paused && good >= 10) {
                paused = false;
                logger.info("Export resumed");
            }
            return paused;
        }

        boolean pausedTooLong() {
            return paused && android.os.SystemClock.elapsedRealtime() - pausedSinceMs > MAX_PAUSE_MS;
        }
    }

    private static long recordingsLimitBytes(StorageManager storage) {
        try {
            return Math.max(0L, storage.getEffectiveLimitMb("recordings")) * 1024L * 1024L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static void finish(Job job, File output, File tmp, Plan plan) throws Exception {
        // The export counts toward the recordings limit; the reaper removes oldest-first by mtime, so
        // this (newest) file stays but older loop clips may go. Say so instead of surprising the user.
        try {
            StorageManager storage = StorageManager.getInstance();
            long limit = recordingsLimitBytes(storage);
            long size = RemovableStorageFs.length(tmp);
            if (limit > 0 && storage.getRecordingsSize() + size > limit * 95 / 100) job.note = "storage_nearly_full";
        } catch (Throwable ignored) {
        }
        // Same folder as the temp file (no cross-volume rename); it must still be the reachable source volume.
        File dir = output.getParentFile();
        if (dir == null || !dir.equals(tmp.getParentFile()) || !dirReady(dir)) {
            job.error = "The SD card stopped responding while saving. Try again in a moment.";
            throw new DashcamViewExporter.ExportException("storage_not_ready", job.error);
        }
        writeSidecar(output, plan.copy ? plan.leaders.get(0).file : null, plan.camera);
        if (!RemovableStorageFs.renameTo(tmp, output)) {
            deleteSidecar(output);
            throw new DashcamViewExporter.ExportException("storage", "Couldn't save the exported file.");
        }
        try {
            RecordingSpanHints.record(output.getName(), "replay", plan.from);
        } catch (Throwable ignored) {
        }
        try {
            StorageManager.getInstance().onFileSaved(output);
        } catch (Throwable t) {
            logger.warn("Export storage accounting failed: " + t.getMessage());
        }
        try {
            RecordingsIndex index = RecordingsIndex.getInstance();
            index.upsert(output);
            RecordingsIndex.RecordingRef ref = index.resolveByFilename(output.getName());
            if (ref != null) job.recordingId = ref.id;
        } catch (Throwable t) {
            logger.warn("Export index update failed: " + t.getMessage());
        }
        job.progress = 1f;
        job.state = "done";
    }

    /**
     * Dashcam view: same shape as a dashcam-layout clip's layout-only sidecar, so players use the dashcam
     * zoom regions. Grid copy ({@code gridSource}): the first source clip's lens / grid blocks, so players
     * still dewarp and zoom its tiles; none when the source has neither.
     */
    private static void writeSidecar(File mp4, File gridSource, String camera) {
        File json = sidecarOf(mp4);
        File tmp = new File(json.getAbsolutePath() + ".tmp");
        try {
            JSONObject root = new JSONObject();
            root.put("version", 3);
            if (camera != null) {
                // Not "single": the index reads that as windshield footage.
                root.put("layout", "camera");
                root.put("camera", camera);
            } else if (gridSource == null) {
                root.put("layout", "dashcam");
            } else {
                JSONObject src = readSidecar(gridSource);
                if (src == null || (!src.has("lens") && !src.has("grid"))) return;
                if (src.has("lens")) root.put("lens", src.get("lens"));
                if (src.has("grid")) root.put("grid", src.get("grid"));
            }
            try (java.io.Writer w = new java.io.OutputStreamWriter(RemovableStorageFs.openOutput(tmp),
                    StandardCharsets.UTF_8)) {
                w.write(root.toString());
            }
            if (!RemovableStorageFs.renameTo(tmp, json)) RemovableStorageFs.delete(tmp);
            else RemovableStorageFs.setReadable(json, true, false);
        } catch (Throwable t) {
            RemovableStorageFs.delete(tmp);
            logger.warn("Export sidecar write failed: " + t.getMessage());
        }
    }

    private static JSONObject readSidecar(File mp4) {
        try {
            File json = sidecarOf(mp4);
            long len = RemovableStorageFs.length(json);
            if (len <= 0 || len > 1_048_576) return null;
            return new JSONObject(new String(RemovableStorageFs.readAllBytes(json), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return null;
        }
    }

    private static void deleteSidecar(File mp4) {
        RemovableStorageFs.delete(sidecarOf(mp4));
    }

    private static File sidecarOf(File mp4) {
        String name = mp4.getName();
        return new File(mp4.getParentFile(), name.substring(0, name.length() - 4) + ".json");
    }
}
