package com.overdrive.app.mcp.tools;

import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.daemon.DaemonThreads;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpToolResult;
import com.overdrive.app.safekeep.util.Thermal;
import com.overdrive.app.server.RecordingsApiHandler;
import com.overdrive.app.server.RecordingsIndex;
import com.overdrive.app.server.VideoStillFrame;
import com.overdrive.app.storage.ManagedPathValidator;
import com.overdrive.app.storage.RecordingDirectoryRegistry;
import com.overdrive.app.storage.StorageManager;
import com.overdrive.app.storage.removable.RemovableStorageFs;
import com.overdrive.app.surveillance.GpuSurveillancePipeline;
import com.overdrive.app.surveillance.LensTag;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;

/**
 * Stills from recorded events: the event's own still for {@code get_event_snapshot}, and a frame of the latest
 * event clip when a car can't take a live picture. Files are found only through the recordings index and must sit
 * under the recording roots; video is decoded at most once at a time, at background priority, never while a
 * recording is being written or the head unit is hot (the rules the launcher's Sentry stills follow).
 */
final class CameraClips {

    /** Recording types that are events: Sentry and Proximity Guard clips (list_sentry_events' kinds). */
    static final Set<String> EVENT_TYPES =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList("sentry", "proximity")));

    // A hero cut from the clip is a full-resolution q92 frame (it is decoded down, never kept whole).
    private static final long MAX_STILL_BYTES = 8L << 20;
    private static final long MAX_SIDECAR_BYTES = 1L << 20;
    private static final float HOT_C = 80f;
    private static final int LATEST_CLIPS = 5;
    private static final int RETRY_RECORDING_SEC = 60;
    private static final int RETRY_DECODING_SEC = 5;
    private static final Semaphore DECODE = new Semaphore(1);

    /** An indexed event: id, recording type, start time and file. */
    static final class Event {
        final String id;
        final String type;
        final long timeMs;
        final File file;

        Event(String id, String type, long timeMs, File file) {
            this.id = id;
            this.type = type;
            this.timeMs = timeMs;
            this.file = file;
        }
    }

    private static final Event NOT_FOUND = new Event("", "", 0L, null);

    private CameraClips() {}

    // ── get_event_snapshot ───────────────────────────────────────────────────────────────────────────────────

    static McpToolResult eventSnapshot(String id) {
        String audit = "event " + id;
        RecordingsIndex index = RecordingsIndex.getInstance();
        Event e = index.isAvailable() ? byId(index, id) : null;
        if (e == null) {
            return CameraTools.refuse(McpErrors.CAR_UNAVAILABLE,
                    "The car's recordings list isn't ready. Try again in a minute.", audit + ": index unavailable");
        }
        if (e == NOT_FOUND || !EVENT_TYPES.contains(e.type)) {
            return CameraTools.refuse(McpErrors.NOT_FOUND,
                    "No Sentry event with that id is on the car (it may have been deleted). "
                            + "list_sentry_events shows the current ones.",
                    audit + ": not found");
        }
        ZoneId zone = ZoneId.systemDefault();
        // The event's own still (its detection frame, or the motion moment cut from the clip).
        byte[] hero = CameraImages.fit(readStill(RecordingsApiHandler.heroStillById(e.id)));
        if (hero != null) {
            return CameraTools.eventResult(e.id, e.timeMs, e.type, CameraTools.FRAME_DETECTION, hero, zone);
        }

        if (!managed(e.file) || !RemovableStorageFs.isFile(e.file) || !RemovableStorageFs.canRead(e.file)) {
            return CameraTools.refuse(McpErrors.NOT_FOUND, "That event's video is no longer on the car.",
                    audit + ": video gone");
        }
        if (!decodeAllowed()) {
            // The Recordings page's own small frame, when it has made one already.
            byte[] cached = CameraImages.fit(readStill(RecordingsApiHandler.frameStillById(e.id, false, 0L)));
            if (cached != null) {
                return CameraTools.eventResult(e.id, e.timeMs, e.type, CameraTools.FRAME_CLIP, cached, zone);
            }
            return CameraTools.busy(RETRY_RECORDING_SEC,
                    "The car is recording or running hot, and this event's still has to be cut from its video, "
                            + "which waits until then. Try again in a minute.",
                    false, audit + ": waiting for recording to stop");
        }
        if (!DECODE.tryAcquire()) return decoderBusy(audit);
        Still still;
        try {
            still = clipStill(e.file, -1);
        } finally {
            DECODE.release();
        }
        if (still == null) {
            return CameraTools.refuse(McpErrors.FAILED, "That event's video couldn't be read.", audit + ": unreadable");
        }
        // time stays the event's own time; the still is a frame of that event's clip.
        return CameraTools.eventResult(e.id, e.timeMs, e.type, CameraTools.FRAME_CLIP, still.jpeg, zone);
    }

    // ── get_camera_snapshot when no live picture is possible ───────────────────────────────────────────────

    /**
     * A frame of the latest Sentry clip, labelled as such. {@code setupUnsupported}: this car's camera setup can't
     * give live pictures at all; otherwise the camera service isn't running (yet).
     */
    static McpToolResult clipSnapshot(String camera, boolean setupUnsupported) {
        String audit = CameraTools.label(camera) + ": event clip";
        String why = setupUnsupported
                ? "Live camera pictures aren't available with this car's camera setup"
                : "OverDrive's camera service isn't running right now";
        boolean single = !CameraViews.ALL.equals(camera);
        RecordingsIndex index = RecordingsIndex.getInstance();
        List<Event> events = index.isAvailable() ? latest(index) : null;
        if (events == null) {
            return CameraTools.refuse(McpErrors.CAR_UNAVAILABLE,
                    why + ", and the recordings list isn't ready. Try again in a minute.",
                    audit + ", index unavailable");
        }
        for (Event e : events) {
            if (!managed(e.file) || !RemovableStorageFs.isFile(e.file) || !RemovableStorageFs.canRead(e.file)) {
                continue;
            }
            // Only a clip whose sidecar names its four-camera grid is cropped or called "all".
            JSONObject side = sidecar(e.file);
            JSONArray grid = gridTiles(e.file, side);
            if (grid == null) continue;
            int quadrant = single ? CameraViews.gridQuadrant(camera, grid) : -1;
            if (single && quadrant < 0) continue;
            if (!decodeAllowed()) {
                return CameraTools.busy(RETRY_RECORDING_SEC,
                        why + ", and the latest event clip can be read once the car stops recording or cools "
                                + "down. Try again in a minute.",
                        false, audit + ", waiting for recording to stop");
            }
            if (!DECODE.tryAcquire()) return decoderBusy(audit);
            Still still;
            try {
                still = clipStill(e.file, quadrant);
            } finally {
                DECODE.release();
            }
            if (still == null) continue;
            // The file is stamped at the trigger; the clip starts its pre-roll earlier (first segment only,
            // named in the sidecar). capturedAt is that start plus the decoded frame's own time.
            long clipStartMs = CameraImageFit.clipStartMs(e.timeMs,
                    side != null ? side.optLong("preRecordMs", 0L) : 0L);
            return CameraTools.clipResult(camera, CameraImageFit.clipFrameTimeMs(clipStartMs, still.frameUs),
                    System.currentTimeMillis(), still.jpeg, e.id, single ? null : tilesOf(grid),
                    ZoneId.systemDefault());
        }
        return CameraTools.refuse(setupUnsupported ? McpErrors.NOT_SUPPORTED : McpErrors.CAR_UNAVAILABLE,
                why + ", and no recent Sentry clip with all four cameras is on the car to take a frame from.",
                audit + ", none usable");
    }

    // ── index and files ──────────────────────────────────────────────────────────────────────────────────────

    /** The available row of {@code id}; {@link #NOT_FOUND} when there is none; null when the query failed. */
    private static Event byId(RecordingsIndex index, String id) {
        return index.timelineSql("agent event lookup", null, c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT recording_id, type, ts_ms, abs_path FROM recordings"
                            + " WHERE recording_id = ? AND is_available = TRUE LIMIT 1")) {
                ps.setString(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return NOT_FOUND;
                    return new Event(rs.getString(1), rs.getString(2), rs.getLong(3), new File(rs.getString(4)));
                }
            }
        });
    }

    /** The newest event rows, newest first. */
    private static List<Event> latest(RecordingsIndex index) {
        RecordingsIndex.Filter filter = new RecordingsIndex.Filter();
        filter.types = new HashSet<>(EVENT_TYPES);
        List<JSONObject> rows = index.queryRecordings(filter, LATEST_CLIPS, 0);
        List<Event> out = new ArrayList<>();
        if (rows == null) return out;
        for (JSONObject row : rows) {
            String id = row.optString("id", "");
            String path = row.optString("path", "");
            if (id.isEmpty() || path.isEmpty() || !row.optBoolean("available", true)) continue;
            out.add(new Event(id, row.optString("type", ""), row.optLong("timestamp", 0L), new File(path)));
        }
        return out;
    }

    /** As the Recordings page's index-path gate: an .mp4 strictly inside a recording root. */
    private static boolean managed(File mp4) {
        if (mp4 == null || !mp4.getName().endsWith(".mp4")) return false;
        try {
            String path = mp4.getCanonicalPath();
            StorageManager sm = StorageManager.getInstance();
            List<File> roots = new ArrayList<>();
            roots.addAll(sm.getAllRecordingsDirs());
            roots.addAll(sm.getAllSurveillanceDirs());
            roots.addAll(sm.getAllProximityDirs());
            roots.add(new File(RecordingDirectoryRegistry.LEGACY_BASE));
            roots.add(new File(RecordingDirectoryRegistry.LEGACY_SENTRY));
            List<String> canonical = new ArrayList<>();
            for (File root : roots) {
                if (root != null) canonical.add(root.getCanonicalPath());
            }
            return ManagedPathValidator.isUnderAnyRoot(path, canonical);
        } catch (Exception e) {
            return false;
        }
    }

    /** The sidecar's four-camera grid tiles (top-left, top-right, bottom-left, bottom-right), or null. */
    /** The clip's sidecar ({@code <name>.json} beside it), or null when absent, too big or unreadable. */
    private static JSONObject sidecar(File mp4) {
        try {
            String name = mp4.getName();
            File json = new File(mp4.getParentFile(), name.substring(0, name.length() - 4) + ".json");
            if (!RemovableStorageFs.isFile(json)) return null;
            long size = RemovableStorageFs.length(json);
            if (size <= 0L || size > MAX_SIDECAR_BYTES) return null;
            return new JSONObject(new String(RemovableStorageFs.readAllBytes(json), StandardCharsets.UTF_8));
        } catch (Exception unreadable) {
            return null;
        }
    }

    /** The four-camera grid tiles (top-left, top-right, bottom-left, bottom-right) the clip was recorded with. */
    private static JSONArray gridTiles(File mp4, JSONObject sidecar) {
        JSONObject grid = LensTag.gridForFile(mp4);
        if (grid == null && sidecar != null) grid = sidecar.optJSONObject(LensTag.GRID);
        JSONArray tiles = grid != null ? grid.optJSONArray("tiles") : null;
        return CameraViews.isFourCameraGrid(tiles) ? tiles : null;
    }

    private static String[] tilesOf(JSONArray grid) {
        String[] out = new String[grid.length()];
        for (int i = 0; i < out.length; i++) out[i] = grid.optString(i, "");
        return out;
    }

    /** A JPEG still made by the recordings code, or null when absent, empty or not one of ours by size. */
    private static byte[] readStill(File f) {
        if (f == null || !RemovableStorageFs.isFile(f)) return null;
        long size = RemovableStorageFs.length(f);
        if (size <= 0L || size > MAX_STILL_BYTES) return null;
        try {
            return RemovableStorageFs.readAllBytes(f);
        } catch (Exception unreadable) {
            return null;
        }
    }

    /** No recording is being written (unknown counts as writing) and the SoC isn't hot. */
    private static boolean decodeAllowed() {
        try {
            GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
            if (pipeline != null && pipeline.isEncoderWriting()) return false;
        } catch (Throwable unknown) {
            return false;
        }
        float c = Thermal.readCelsius();
        return Float.isNaN(c) || c < HOT_C;
    }

    /** A still cut from a clip and where in the clip it was cut. */
    private static final class Still {
        final byte[] jpeg;
        final long frameUs;

        Still(byte[] jpeg, long frameUs) {
            this.jpeg = jpeg;
            this.frameUs = frameUs;
        }
    }

    /** A decoded clip frame and its presentation time after the clip's first frame. */
    private static final class Frame {
        final Bitmap bitmap;
        final long frameUs;

        Frame(Bitmap bitmap, long frameUs) {
            this.bitmap = bitmap;
            this.frameUs = frameUs;
        }
    }

    /** JPEG of the clip's middle frame (one quadrant when {@code quadrant >= 0}), at background priority. */
    private static Still clipStill(File mp4, int quadrant) {
        try {
            return DaemonThreads.during(DaemonThreads.Work.HOUSEKEEPING, () -> {
                Frame frame = clipFrame(mp4);
                if (frame == null) return null;
                try {
                    byte[] jpeg = quadrant >= 0
                            ? CameraImages.encodeQuadrant(frame.bitmap, quadrant)
                            : CameraImages.encodeFitted(frame.bitmap);
                    return jpeg != null ? new Still(jpeg, frame.frameUs) : null;
                } finally {
                    frame.bitmap.recycle();
                }
            });
        } catch (Throwable decodeFailure) {
            CameraDaemon.log("agent camera still: clip frame failed: " + decodeFailure.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * The clip's middle frame (an event clip starts with a quiet pre-roll), decoded at most
     * {@link CameraImageFit#MAX_WIDTH} wide and lens-corrected like the Recordings page's stills, with its own
     * presentation time: the key frame nearest the middle, whose time the extractor reads (a "closest sync"
     * decode alone can land a GOP away), else the exact middle frame.
     */
    private static Frame clipFrame(File mp4) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        // The daemon has no Application: some files need a MediaDataSource rather than a descriptor.
        try (FileInputStream in = RemovableStorageFs.openInput(mp4)) {
            if (RemovableStorageFs.needsMediaDataSource(mp4)) RemovableStorageFs.setDataSource(retriever, mp4);
            else retriever.setDataSource(in.getFD());
            int width = Math.min(CameraImageFit.MAX_WIDTH, metadataInt(retriever,
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, CameraImageFit.MAX_WIDTH));
            long wantUs = CameraImageFit.clipFrameUs(
                    metadataInt(retriever, MediaMetadataRetriever.METADATA_KEY_DURATION, 0));
            long[] sync = syncFrameUs(mp4, wantUs);
            Bitmap frame;
            long frameUs;
            if (sync != null) {
                frame = VideoStillFrame.extract(retriever, sync[0],
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, 0);
                frameUs = sync[0] - sync[1];
            } else {
                frame = VideoStillFrame.extract(retriever, wantUs, MediaMetadataRetriever.OPTION_CLOSEST, width, 0);
                frameUs = wantUs;
            }
            if (frame == null) {
                frameUs = 0L;
                frame = VideoStillFrame.extract(retriever, 0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, 0);
            }
            if (frame == null) return null;
            Bitmap corrected = LensTag.dewarpFrameForClip(frame, mp4);
            return corrected != null ? new Frame(corrected, frameUs) : null;
        } catch (Exception e) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // Released either way.
            }
        }
    }

    /**
     * {@code {pts of the key frame nearest wantUs, pts of the first frame}} of the clip's video track, in µs, or
     * null when the file can't be read that way.
     */
    private static long[] syncFrameUs(File mp4, long wantUs) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            RemovableStorageFs.setDataSource(extractor, mp4);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("video/")) continue;
                extractor.selectTrack(i);
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                long first = extractor.getSampleTime();
                extractor.seekTo(wantUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                long sync = extractor.getSampleTime();
                return first >= 0L && sync >= first ? new long[] {sync, first} : null;
            }
            return null;
        } catch (Exception unreadable) {
            return null;
        } finally {
            extractor.release();
        }
    }

    private static int metadataInt(MediaMetadataRetriever retriever, int key, int fallback) {
        try {
            int v = Integer.parseInt(retriever.extractMetadata(key));
            return v > 0 ? v : fallback;
        } catch (RuntimeException unknown) {
            return fallback;
        }
    }

    private static McpToolResult decoderBusy(String audit) {
        return CameraTools.busy(RETRY_DECODING_SEC,
                "Another event still is being made. Try again in " + RETRY_DECODING_SEC + " seconds.",
                false, audit + ", decoder busy");
    }
}
