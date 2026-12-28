package com.overdrive.app.server;

import com.overdrive.app.storage.removable.RemovableStorageFs;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.storage.RecordingDirectoryRegistry;
import com.overdrive.app.storage.StorageManager;
import com.overdrive.app.util.RecordingSizeFormatter;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Recordings API Handler - serves recording list, metadata, and video files.
 * 
 * SOTA: Uses StorageManager for dedicated Overdrive directories with size limits.
 * 
 * Endpoints:
 * - GET /api/recordings - List all recordings with optional filters
 * - GET /api/recordings/dates - Get dates with recordings (for calendar)
 * - GET /api/recordings/stats - Get storage statistics
 * - GET /video/{filename} - Stream video file
 * - GET /thumb/{filename} - Get video thumbnail (cached)
 * - DELETE /api/recordings/{filename} - Delete a recording
 */
public class RecordingsApiHandler {
    
    // Thumbnail cache directory - use parent of recordings dir
    private static String getThumbnailCacheDir() {
        String recordingsPath = StorageManager.getInstance().getRecordingsPath();
        File recordingsDir = new File(recordingsPath);
        File baseDir = recordingsDir.getParentFile();
        return new File(baseDir, "thumbs").getAbsolutePath();
    }
    
    // SOTA: Use StorageManager for paths
    private static String getRecordingsDir() {
        return StorageManager.getInstance().getRecordingsPath();
    }
    
    private static String getSentryDir() {
        return StorageManager.getInstance().getSurveillancePath();
    }
    
    // -----------------------------------------------------------------
    // Index integration
    // -----------------------------------------------------------------
    //
    // The H2-backed RecordingsIndex (server/RecordingsIndex.java) is the
    // single source of truth for the listing endpoints. The legacy
    // RECORDING_CACHE + in-memory inverted index that lived here was
    // replaced because it (a) couldn't survive cross-UID reads, (b)
    // didn't persist across daemon restarts, and (c) repeated the full
    // dir-walk + sidecar-parse on every cold start.
    //
    // Public stubs below preserve the call shape used by callers
    // outside this class (HardwareEventRecorderGpu, RecordingScanner.kt,
    // CameraDaemon's hourly maintenance) so no caller had to be touched
    // when the impl flipped to indexed SQL.

    /**
     * Drop a cache entry for the given mp4 absolute path. Callers outside
     * this class (loop rotation in HardwareEventRecorderGpu, the Kotlin
     * RecordingScanner, manual SD-card maintenance) call this when they
     * delete an .mp4 so the API doesn't return a phantom entry.
     *
     * <p>Now delegates to {@link RecordingsIndex#removeByPath(String)} — the
     * old per-(path|type) parse cache no longer exists.
     */
    public static void invalidateRecordingCache(String absMp4Path) {
        if (absMp4Path == null) return;
        try {
            RecordingsIndex.getInstance().removeByPath(absMp4Path);
        } catch (Throwable ignored) {}
    }

    /**
     * Pre-populate the index without serving a request. Called from the
     * daemon's post-startup background thread so the first user-visible
     * /api/recordings call doesn't pay the full directory-walk cost
     * inline. The index's own {@link RecordingsIndex#warmupAsync()} is
     * idempotent.
     */
    public static void warmupCache() {
        try {
            RecordingsIndex.getInstance().warmupAsync();
        } catch (Throwable t) {
            CameraDaemon.log("RecordingsApiHandler warmup kick failed: " + t.getMessage());
        }
    }

    /**
     * Periodic prune. Reconciles the index against the filesystem so
     * SD-card mounts/unmounts, out-of-band rsync edits, and dropped
     * FileObserver events on FUSE all converge eventually. Cheap when
     * already in sync.
     */
    public static void pruneRecordingCache() {
        try {
            RecordingsIndex.getInstance().requestReconcile("periodic-prune");
        } catch (Throwable t) {
            CameraDaemon.log("RecordingsApiHandler reconcile request failed: " + t.getMessage());
        }
    }
    
    
    /**
     * Handle recordings API requests.
     * @return true if handled, false if not a recordings endpoint
     */
    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        return handleWithRange(method, path, body, null, null, out);
    }

    /** Handle recordings routes, including video Range and If-None-Match headers. */
    public static boolean handleWithRange(String method, String path, String body,
                                          String rangeHeader, String ifNoneMatchHeader,
                                          OutputStream out) throws Exception {
        if (path.startsWith(DashcamViewExportApi.PREFIX)) {
            return DashcamViewExportApi.handle(method, path, body, out);
        }
        // Every delete route asks while the step-up lock is on; the car screen never does.
        boolean delete = method.equals("DELETE") || (method.equals("POST")
                && (path.equals("/api/recordings/batch-delete") || path.equals("/api/recordings/delete-events")));
        if (delete && !StepUpGate.requireBundle("storage", Messages.get("stepup.delete_recordings"), out)) return true;
        // List recordings (with optional query params)
        if ((path.equals("/api/recordings") || path.startsWith("/api/recordings?")) && method.equals("GET")) {
            Map<String, String> params = queryParams(path);
            listRecordings(out, params, parseIntParam(params.get("page"), 1), pageSize(params));
            return true;
        }

        // Playback navigation is anchored to a stable row id, never a moving
        // LIMIT/OFFSET page boundary. Insertions at the front cannot cause
        // Previous/Next to skip or replay a clip across a page transition.
        if ((path.equals("/api/recordings/adjacent")
                || path.startsWith("/api/recordings/adjacent?")) && method.equals("GET")) {
            Map<String, String> params = queryParams(path);
            String fromId = params.get("fromId");
            String step = params.get("step");
            boolean resume = "1".equals(params.get("resume"));
            if ((resume ? fromId != null : !validRecordingId(fromId))
                    || !("-1".equals(step) || "1".equals(step))) {
                HttpResponse.sendError(out, 400,
                        Messages.get("errors.invalid_request_with_detail", "fromId / step"));
                return true;
            }
            if (sendIndexUnavailable(out, "recordings")) return true;
            RecordingsIndex idx = RecordingsIndex.getInstance();
            // During the cold-boot window the HTTP listener may be live
            // before H2 has even opened; that is not a genuine end-of-list.
            // Same warmup gate as the list, with an additional cold-boot availability check.
            if (!idx.isAvailable() || isWarming(idx.warmupState())) {
                JSONObject warming = new JSONObject();
                warming.put("success", false);
                warming.put("warming", true);
                HttpResponse.sendJson(out, warming.toString());
                return true;
            }
            RecordingsIndex.Filter filter = buildFilter(params, true);
            String group = applyGroup(params, filter, idx.eventGroupsAvailable());
            Set<String> skippedPrefixes = new HashSet<>();
            for (String prefix : new String[] {"dvr_p", "dvr_", "event_", "cam_"}) {
                if ("1".equals(params.get("skip_" + prefix))) skippedPrefixes.add(prefix);
            }
            int seek = Integer.parseInt(step);
            boolean unwatchedOnly = "1".equals(params.get("unwatchedOnly"));
            RecordingsIndex.AdjacentResult found = idx.queryPlaylistRecording(filter, fromId,
                    seek, resume, unwatchedOnly, skippedPrefixes);
            if ("event".equals(group) && found.status == RecordingsIndex.AdjacentResult.Status.FOUND
                    && !eventsAttached(java.util.Collections.singletonList(found.recording))) {
                // Same rule as the list: a grouped reply always carries partners.
                filter.groupEvents = false;
                group = "video";
                found = idx.queryPlaylistRecording(filter, fromId, seek, resume, unwatchedOnly,
                        skippedPrefixes);
            }
            JSONObject response = new JSONObject();
            response.put("success", found.status == RecordingsIndex.AdjacentResult.Status.FOUND
                    || found.status == RecordingsIndex.AdjacentResult.Status.END);
            response.put("status", found.status.name().toLowerCase(java.util.Locale.US));
            response.put("recording", found.recording == null ? JSONObject.NULL : found.recording);
            if (found.status == RecordingsIndex.AdjacentResult.Status.MISSING_ANCHOR) {
                HttpResponse.sendJson(out, 404, response.toString());
            } else if (found.status == RecordingsIndex.AdjacentResult.Status.ERROR) {
                response.put("indexUnavailable", !idx.isAvailable());
                HttpResponse.sendJson(out, 503, response.toString());
            } else {
                if (found.recording != null && params.containsKey("pageSize")) {
                    int size = pageSize(params);
                    int position = idx.positionOfRecording(filter, found.recording);
                    // Failure to determine the page is not a successful seek.
                    if (position < 0) {
                        response.put("success", false);
                        response.put("status", "error");
                        HttpResponse.sendJson(out, 503, response.toString());
                        return true;
                    }
                    response.put("page", position / size + 1);
                }
                if (group != null) response.put("group", group);   // not on 404/503 replies
                HttpResponse.sendJson(out, response.toString());
            }
            return true;
        }

        // Distinct places list (top-N by count) — drives the dynamic
        // Place chip row in events.html. Scoped by the SAME filter
        // context as /api/recordings (minus the place filter itself),
        // so e.g. switching to the Sentry tab refreshes the chip set
        // to "places where sentry events happened" instead of every
        // place across every type.
        if ((path.equals("/api/recordings/places") || path.startsWith("/api/recordings/places?"))
                && method.equals("GET")) {
            listPlaces(out, queryParams(path));
            return true;
        }

        // Get dates with recordings
        if (path.equals("/api/recordings/dates") && method.equals("GET")) {
            getDatesWithRecordings(out);
            return true;
        }
        
        // Get storage stats
        if ((path.equals("/api/recordings/stats") || path.startsWith("/api/recordings/stats?")) && method.equals("GET")) {
            getStorageStats(out, "1".equals(queryParams(path).get("volumes")));
            return true;
        }
        
        // Exact identity routes must be checked before legacy filename prefixes.
        if (path.startsWith("/thumb/id/")) {
            String recordingId = stripQuery(path.substring("/thumb/id/".length()));
            serveThumbnailById(out, recordingId);
            return true;
        }

        if (path.startsWith("/video/id/")) {
            String recordingId = stripQuery(path.substring("/video/id/".length()));
            boolean playback = "1".equals(queryParams(path).get("playback"));
            streamVideoById(out, recordingId, rangeHeader, ifNoneMatchHeader, playback);
            return true;
        }

        // Playback acknowledgement for a stable recording id and its exact
        // file fingerprint. Must precede the generic id DELETE route.
        if (path.startsWith("/api/recordings/id/")
                && path.endsWith("/watched") && method.equals("POST")) {
            String recordingId = path.substring("/api/recordings/id/".length(),
                    path.length() - "/watched".length());
            markRecordingWatched(out, recordingId, body);
            return true;
        }

        if (path.startsWith("/api/recordings/id/") && method.equals("DELETE")) {
            String recordingId = stripQuery(path.substring("/api/recordings/id/".length()));
            deleteRecordingById(out, recordingId);
            return true;
        }

        if (path.startsWith("/api/events/id/") && method.equals("GET")) {
            String recordingId = stripQuery(path.substring("/api/events/id/".length()));
            serveEventTimelineById(out, recordingId);
            return true;
        }

        // Serve legacy filename thumbnail
        if (path.startsWith("/thumb/")) {
            String filename = mediaFilename(path, "/thumb/");
            serveThumbnail(out, filename, mediaRequestedPath(path));
            return true;
        }
        
        // Stream video file
        if (path.startsWith("/video/")) {
            String filename = mediaFilename(path, "/video/");
            streamVideo(out, filename, mediaRequestedPath(path), rangeHeader, ifNoneMatchHeader);
            return true;
        }
        
        // Batch delete recordings
        if (path.equals("/api/recordings/batch-delete") && method.equals("POST")) {
            batchDeleteRecordings(out, body);
            return true;
        }

        // Events mode: each event's own file, then the dashcam clips it owns
        if (path.equals("/api/recordings/delete-events") && method.equals("POST")) {
            deleteEvents(out, body);
            return true;
        }

        // In-flight recording probe — used by events.js to show a pinned
        // "Recording in progress" placeholder when the user taps a fresh
        // notification before the .mp4.tmp has been finalized to .mp4.
        if (path.startsWith("/api/recordings/inflight/") && method.equals("GET")) {
            String filename = path.substring("/api/recordings/inflight/".length());
            serveInflightStatus(out, filename);
            return true;
        }

        // Delete recording
        if (path.startsWith("/api/recordings/") && method.equals("DELETE")) {
            String filename = mediaFilename(path, "/api/recordings/");
            deleteRecording(out, filename, mediaRequestedPath(path));
            return true;
        }
        
        // SOTA: Get event timeline for a recording (JSON sidecar)
        if (path.startsWith("/api/events/") && method.equals("GET")) {
            String filename = mediaFilename(path, "/api/events/");
            serveEventTimeline(out, filename, mediaRequestedPath(path));
            return true;
        }
        
        return false;
    }
    
    /** Persist watched state on the daemon so WebView and remote clients agree. */
    private static void markRecordingWatched(OutputStream out, String recordingId,
                                              String body) throws Exception {
        if (!validRecordingId(recordingId)) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_invalid_filename"));
            return;
        }
        JSONObject request;
        try {
            request = new JSONObject(body == null ? "" : body);
            if (!request.has("sizeBytes") || !request.has("mp4Mtime")) {
                throw new IllegalArgumentException("Missing recording fingerprint");
            }
        } catch (Exception invalid) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_body_required"));
            return;
        }
        long size = request.optLong("sizeBytes", -1);
        long mtime = request.optLong("mp4Mtime", -1);
        if (size < 0 || mtime < 0) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_body_required"));
            return;
        }
        RecordingsIndex index = RecordingsIndex.getInstance();
        if (!index.isAvailable()) {
            HttpResponse.sendError(out, 503, Messages.get("errors.recordings_index_unavailable"));
            return;
        }
        if (!index.markWatched(recordingId, size, mtime)) {
            HttpResponse.sendError(out, 404, Messages.get("errors.recordings_not_found"));
            return;
        }
        HttpResponse.sendJson(out, "{\"success\":true}");
    }

    private static int parseIntParam(String value, int defaultValue) {
        if (value == null || value.isEmpty()) return defaultValue;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static String mediaFilename(String requestPath, String prefix) {
        return stripQuery(requestPath.substring(prefix.length()));
    }

    private static Map<String, String> queryParams(String path) {
        int queryStart = path.indexOf('?');
        return parseQuery(queryStart < 0 ? "" : path.substring(queryStart + 1));
    }

    // Native bulk fetches use up to 200 rows; list and playlist positions share this limit.
    static int pageSize(Map<String, String> params) {
        return Math.max(1, Math.min(parseIntParam(params.get("pageSize"), 12), 200));
    }

    private static boolean isWarming(RecordingsIndex.WarmupSnapshot snap) {
        return !snap.complete && snap.total > 0;
    }

    private static String mediaRequestedPath(String requestPath) {
        int queryStart = requestPath.indexOf('?');
        if (queryStart < 0 || queryStart + 1 >= requestPath.length()) return null;
        return parseQuery(requestPath.substring(queryStart + 1)).get("path");
    }
    
    private static String stripQuery(String value) {
        int query = value.indexOf('?');
        return query >= 0 ? value.substring(0, query) : value;
    }

    private static boolean validRecordingId(String recordingId) {
        return recordingId != null && recordingId.matches("[0-9a-f]{32}");
    }
    
    // One decoder, with a bounded total of running and queued cache misses.
    private static final int MAX_PENDING_THUMBNAILS = 17;
    private static final ThumbnailWorkQueue thumbQueue = new ThumbnailWorkQueue(MAX_PENDING_THUMBNAILS,
            new java.util.concurrent.ThreadPoolExecutor(0, 1, 30L,
                    java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(MAX_PENDING_THUMBNAILS)));
    
    /**
     * Serve a cached thumbnail for a video file.
     * Returns placeholder immediately if not cached, generates in background.
     */
    private static void serveThumbnail(
            OutputStream out,
            String filename,
            String requestedPath) throws Exception {
        // Security: prevent path traversal
        if (filename.contains("..") || filename.contains("/")) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_invalid_filename"));
            return;
        }

        // Direct sidecar JPEG hits — heroes ("event_xxx.jpg") or per-actor
        // ("thumb_event_xxx_a17_9300.jpg") written by ThumbnailBuffer next to
        // the MP4. Looking these up here means events.js can use a single URL
        // shape (/thumb/<filename>) for both video-frame and AI thumbnails.
        if (filename.toLowerCase(Locale.US).endsWith(".jpg")) {
            File jpegFile = requestedPath == null
                    ? findSiblingJpeg(filename)
                    : findRequestedMediaFile(filename, requestedPath, false);
            if (jpegFile != null && RemovableStorageFs.exists(jpegFile) && RemovableStorageFs.length(jpegFile) > 0) {
                HttpResponse.sendImage(out, jpegFile, "image/jpeg");
                return;
            }
            HttpResponse.sendError(out, 404, Messages.get("errors.recordings_thumbnail_not_found_with_filename", filename));
            return;
        }

        // Check cache first
        File cacheDir = new File(getThumbnailCacheDir());
        if (!RemovableStorageFs.exists(cacheDir)) {
            RemovableStorageFs.mkdirs(cacheDir);
        }

        String thumbName = filename.replace(".mp4", ".jpg");
        String cacheKey = requestedPath == null
                ? filename
                : Integer.toHexString(requestedPath.hashCode()) + "_" + filename;
        String cachedThumbName = requestedPath == null
                ? thumbName
                : Integer.toHexString(requestedPath.hashCode()) + "_" + thumbName;
        File thumbFile = new File(cacheDir, cachedThumbName);

        // Find the source before resolving a hero so a path-qualified request
        // remains on the exact volume represented by the index row.
        File videoFile = findVideoFile(filename, requestedPath, true);
        if (videoFile == null) {
            HttpResponse.sendError(out, 404, Messages.get("errors.recordings_video_not_found_with_filename", filename));
            return;
        }

        // A thumbnail rendered from a recording that is still being written
        // (<name>.mp4.tmp) is provisional: the hero JPEG and the cached frame
        // can both change once the clip is finalized. Tell every cache (the
        // browser's and any CDN in front of a tunnel) not to keep it.
        String thumbCacheControl = isInFlightSource(videoFile)
                ? HttpResponse.NO_STORE
                : HttpResponse.IMAGE_CACHE_CONTROL;

        // SOTA: if a v3 hero JPEG exists alongside the MP4, prefer it.
        // It's the peak-severity moment captured during the recording rather
        // than a generic frame at +1s. Backwards-compat: legacy clips without
        // a hero file fall through to the cache + MediaMetadataRetriever path.
        File exactHero = new File(videoFile.getParentFile(), thumbName);
        File heroSibling = RemovableStorageFs.exists(exactHero) && RemovableStorageFs.canRead(exactHero) && RemovableStorageFs.length(exactHero) > 0
                ? exactHero
                : (requestedPath == null ? findSiblingJpeg(thumbName) : null);
        if (heroSibling != null && RemovableStorageFs.exists(heroSibling) && RemovableStorageFs.length(heroSibling) > 0) {
            HttpResponse.sendImage(out, heroSibling, "image/jpeg", thumbCacheControl);
            return;
        }

        // If cached thumbnail exists and is valid, serve it immediately
        if (RemovableStorageFs.exists(thumbFile) && RemovableStorageFs.length(thumbFile) > 0) {
            HttpResponse.sendImage(out, thumbFile, "image/jpeg", thumbCacheControl);
            return;
        }

        queueThumbnail(cacheKey, videoFile, thumbFile);

        // Return 202 Accepted with retry hint - client should retry
        sendThumbnailGenerating(out);
    }

    private static void serveThumbnailById(OutputStream out, String recordingId) throws Exception {
        if (!validRecordingId(recordingId)) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_invalid_filename"));
            return;
        }
        RecordingsIndex.RecordingRef ref =
                RecordingsIndex.getInstance().resolveById(recordingId);
        if (ref == null) {
            HttpResponse.sendError(out, 404,
                Messages.get("errors.recordings_thumbnail_not_found_with_filename", recordingId));
            return;
        }
        File videoFile = ref.file();
        if (!indexPathAllowed(videoFile)) {
            HttpResponse.sendError(out, 404,
                Messages.get("errors.recordings_thumbnail_not_found_with_filename", recordingId));
            return;
        }
        if (!RemovableStorageFs.isFile(videoFile) || !RemovableStorageFs.canRead(videoFile)) {
            HttpResponse.sendError(out, 410, Messages.get("errors.recordings_file_no_longer_accessible"));
            return;
        }
        if (ref.heroThumbnail != null && !ref.heroThumbnail.isEmpty()) {
            File hero = findRequestedMediaFile(
                    ref.heroThumbnail,
                    new File(videoFile.getParentFile(), ref.heroThumbnail).getAbsolutePath(),
                    false);
            if (hero != null) {
                HttpResponse.sendImage(out, hero, "image/jpeg");
                return;
            }
        }
        File cacheDir = new File(getThumbnailCacheDir());
        if (!RemovableStorageFs.exists(cacheDir)) RemovableStorageFs.mkdirs(cacheDir);
        File thumbFile = new File(cacheDir, recordingId + ".jpg");
        if (RemovableStorageFs.isFile(thumbFile) && RemovableStorageFs.length(thumbFile) > 0) {
            HttpResponse.sendImage(out, thumbFile, "image/jpeg");
            return;
        }
        queueThumbnail(recordingId, videoFile, thumbFile);
        sendThumbnailGenerating(out);
    }

    // ── lv2-sentry: the same stills for core itself (the OverDrive Launcher's Sentry card) ──────────────────────────
    // No route: core hands them to the launcher over its rails, as read-only descriptors.

    /** The Recordings page's thumbnail cache, where it keeps the frames it makes. */
    public static File thumbnailCacheDir() {
        return new File(getThumbnailCacheDir());
    }

    /**
     * The hero JPEG of recording {@code recordingId}, as {@code /thumb/id} serves it: the frame its detection fired on,
     * beside the clip. Null when it has none, or when the id is not an available indexed recording under the managed
     * roots. One index lookup: never on a UI or encoder thread.
     */
    public static File heroStillById(String recordingId) {
        RecordingsIndex.RecordingRef ref = managedRecording(recordingId);
        if (ref == null || ref.heroThumbnail == null || ref.heroThumbnail.isEmpty()) return null;
        return findRequestedMediaFile(ref.heroThumbnail,
                new File(ref.file().getParentFile(), ref.heroThumbnail).getAbsolutePath(), false);
    }

    /**
     * The frame of recording {@code recordingId} that the Recordings page caches ({@code thumbs/<id>.jpg}). With
     * {@code make}, a missing one is made now by the page's own generator, on its one decoder queue at background
     * priority, waiting at most {@code waitMs}. That decodes video: only a low-priority thread may ask, and never while
     * a recording is being written. Null when there is none (yet).
     */
    public static File frameStillById(String recordingId, boolean make, long waitMs) {
        if (!validRecordingId(recordingId)) return null;
        File thumbFile = new File(getThumbnailCacheDir(), recordingId + ".jpg");
        if (RemovableStorageFs.isFile(thumbFile) && RemovableStorageFs.length(thumbFile) > 0) return thumbFile;
        if (!make) return null;
        RecordingsIndex.RecordingRef ref = managedRecording(recordingId);
        if (ref == null) return null;
        File videoFile = ref.file();
        if (!RemovableStorageFs.isFile(videoFile) || !RemovableStorageFs.canRead(videoFile)) return null;
        File cacheDir = thumbFile.getParentFile();
        if (!RemovableStorageFs.exists(cacheDir)) RemovableStorageFs.mkdirs(cacheDir);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        // The /thumb/id key: a frame the page is making already is not made twice.
        boolean queued = thumbQueue.submit(recordingId, () -> {
            try {
                com.overdrive.app.daemon.DaemonThreads.during(com.overdrive.app.daemon.DaemonThreads.Work.HOUSEKEEPING, () -> {
                    writeThumbnail(videoFile, thumbFile);
                    return null;
                });
            } finally {
                done.countDown();
            }
        });
        if (!queued) return null;
        try {
            done.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return RemovableStorageFs.isFile(thumbFile) && RemovableStorageFs.length(thumbFile) > 0 ? thumbFile : null;
    }

    /** The index row of {@code recordingId} when it is available and under the managed roots. */
    private static RecordingsIndex.RecordingRef managedRecording(String recordingId) {
        if (!validRecordingId(recordingId)) return null;
        RecordingsIndex index = RecordingsIndex.getInstance();
        if (!index.isAvailable()) return null;
        RecordingsIndex.RecordingRef ref = index.resolveById(recordingId);
        return ref != null && indexPathAllowed(ref.file()) ? ref : null;
    }

    private static void queueThumbnail(String key, File videoFile, File thumbFile) {
        // A saturated queue leaves the key unreserved: the next 202 retry can try again.
        thumbQueue.submit(key, () -> writeThumbnail(videoFile, thumbFile));
    }

    /** The decoder queue's job: makes {@code thumbFile} from {@code videoFile}, unless an earlier job did. */
    private static void writeThumbnail(File videoFile, File thumbFile) {
        try {
            // A previous request may have populated the cache before this job ran.
            if (RemovableStorageFs.isFile(thumbFile) && RemovableStorageFs.length(thumbFile) > 0) {
                return;
            }
            byte[] data = generateThumbnail(videoFile);
            if (data != null) {
                try (FileOutputStream output = RemovableStorageFs.openOutput(thumbFile)) {
                    output.write(data);
                }
            }
        } catch (Exception failure) {
            CameraDaemon.log("Thumbnail generation failed: " + failure.getMessage());
        }
    }

    /** True when the thumbnail source is a recording still being written. */
    static boolean isInFlightSource(File videoFile) {
        return videoFile != null && videoFile.getName().endsWith(".tmp");
    }

    /**
     * 202 placeholder while the thumbnail is generated in the background.
     * {@code no-store}: a 202 for a URL that will shortly return the real
     * image must never be kept by the browser or a CDN.
     */
    static void sendThumbnailGenerating(OutputStream out) throws Exception {
        String headers = "HTTP/1.1 202 Accepted\r\n"
                + "Content-Type: application/json\r\n"
                + "Cache-Control: " + HttpResponse.NO_STORE + "\r\n"
                + "Retry-After: 1\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes());
        out.write("{\"status\":\"generating\"}".getBytes());
        out.flush();
    }
    
    /**
     * Generate a thumbnail from a video file using MediaMetadataRetriever.
     * Extracts a thumbnail-sized frame at 1 second, falling back to the first frame.
     */
    private static byte[] generateThumbnail(File videoFile) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        Bitmap scaled = null;
        // The daemon has no Application: the String overload NPEs, and on Android 12+ so does the
        // FileDescriptor one, so those cases go through a MediaDataSource.
        try (FileInputStream fis = RemovableStorageFs.openInput(videoFile)) {
            if (RemovableStorageFs.needsMediaDataSource(videoFile)) RemovableStorageFs.setDataSource(retriever, videoFile);
            else retriever.setDataSource(fis.getFD());

            scaled = VideoStillFrame.extract(retriever, 1000000,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180);
            if (scaled == null) {
                scaled = VideoStillFrame.extract(retriever, 0,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180);
            }
            // Raw (player-dewarped) clips get the same lens correction as playback.
            if (scaled != null) {
                scaled = com.overdrive.app.surveillance.LensTag.dewarpFrameForClip(scaled, videoFile);
            }
            if (scaled == null) return null;

            // A failed compression must not be cached as a successful thumbnail.
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 75, baos)) {
                CameraDaemon.log("Thumbnail generation failed: JPEG compression returned false");
                return null;
            }
            return baos.toByteArray();
        } catch (Exception e) {
            CameraDaemon.log("Thumbnail generation failed: " + e.getMessage());
            return null;
        } finally {
            if (scaled != null && !scaled.isRecycled()) {
                scaled.recycle();
            }
            try {
                retriever.release();
            } catch (Exception e) {}
        }
    }

    /**
     * Reports whether a given filename is currently being written by the
     * encoder as {@code <filename>.tmp}. Used by the events page to display
     * a pinned "Recording in progress" placeholder when the user taps a
     * notification before the post-record window finalizes the file.
     *
     * <p>Response shape:
     * <pre>{ "inflight": true, "filename": "...", "sizeBytes": 1234567 }</pre>
     * or
     * <pre>{ "inflight": false, "filename": "..." }</pre>
     *
     * <p>{@code inflight=false} can mean either "the file finished and was
     * renamed" (success) or "no such recording exists" — the caller already
     * reloads the recordings list when the probe flips, so the success and
     * not-found branches converge in the UI.
     */
    private static void serveInflightStatus(OutputStream out, String filename) throws Exception {
        // Security: prevent path traversal
        if (filename == null || filename.isEmpty()
                || filename.contains("..") || filename.contains("/")) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_invalid_filename"));
            return;
        }
        File tmp = findInflightTmp(filename);
        org.json.JSONObject json = new org.json.JSONObject();
        try {
            json.put("filename", filename);
            json.put("inflight", tmp != null);
            if (tmp != null) {
                json.put("sizeBytes", RemovableStorageFs.length(tmp));
            }
        } catch (Exception ignored) {}
        HttpResponse.sendJson(out, json.toString());
    }

    /**
     * Locate {@code <filename>.tmp} across all recording storage roots.
     * Returns null when no in-flight write is happening.
     */
    private static File findInflightTmp(String filename) {
        return findMediaByName(StorageManager.getInstance(), filename + ".tmp");
    }

    /** Search the active-first directory lists in the legacy media priority order. */
    private static File findMediaByName(StorageManager sm, String filename) {
        File file = findInDirectories(sm.getAllRecordingsDirs(), filename, true);
        if (file != null) return file;
        file = findInDirectories(sm.getAllSurveillanceDirs(), filename, true);
        if (file != null) return file;
        return findInDirectories(sm.getAllProximityDirs(), filename, true);
    }

    /** Media needs readable, nonempty content; legacy JSON lookup checks existence only. */
    static File findInDirectories(List<File> directories, String filename,
                                  boolean requireReadableContent) {
        // Callers must pass an already-validated base name; this helper does not validate it.
        for (File dir : directories) {
            File file = new File(dir, filename);
            if (!RemovableStorageFs.exists(file)) continue;
            if (requireReadableContent && (!RemovableStorageFs.canRead(file)
                    || RemovableStorageFs.length(file) <= 0)) continue;
            return file;
        }
        return null;
    }

    /**
     * Find a video file across all storage locations.
     * Uses StorageManager to get all possible directories without hardcoding paths.
     */
    private static File findVideoFile(String filename) {
        return findVideoFile(filename, null, false);
    }

    /**
     * @param allowInFlightTmp when true, fall through to {@code <filename>.tmp}
     *        for files still being written by HardwareEventRecorderGpu. Useful
     *        for thumbnail generation (MediaMetadataRetriever reads frames
     *        without needing the moov atom). NOT safe for video streaming —
     *        a .tmp lacks the moov atom and the {@code <video>} element will
     *        fail to load it. Streaming MUST use the default false.
     */
    private static File findVideoFile(
            String filename,
            String requestedPath,
            boolean allowInFlightTmp) {
        if (requestedPath != null && !requestedPath.isEmpty()) {
            return findRequestedMediaFile(filename, requestedPath, allowInFlightTmp);
        }
        StorageManager sm = StorageManager.getInstance();

        File file = findMediaByName(sm, filename);
        if (file != null) return file;

        // In-flight fallback (thumbnails only): a notification fires the moment
        // startRecording() returns, but the file on disk is still
        // <name>.mp4.tmp until closeEventRecording() finishes (10-15s
        // post-record). Without this fallback, a tap within that window
        // fetches /thumb/<name> and gets 404, so the push notification banner
        // shows no hero image. We DON'T enable this for video streaming
        // because a .tmp lacks the moov atom.
        if (allowInFlightTmp) {
            return findMediaByName(sm, filename + ".tmp");
        }

        return null;
    }

    private static File findRequestedMediaFile(
            String filename,
            String requestedPath,
            boolean allowInFlightTmp) {
        if (filename == null || filename.isEmpty()
                || filename.contains("..") || filename.contains("/")) {
            return null;
        }
        try {
            File requested = new File(requestedPath).getCanonicalFile();
            if (!requested.getName().equals(filename) || !isAllowedRecordingPath(requested)) {
                return null;
            }
            if (RemovableStorageFs.exists(requested) && RemovableStorageFs.canRead(requested) && RemovableStorageFs.length(requested) > 0) {
                return requested;
            }
            if (allowInFlightTmp) {
                File inFlight = new File(requestedPath + ".tmp").getCanonicalFile();
                if (isAllowedRecordingPath(inFlight)
                        && RemovableStorageFs.exists(inFlight) && RemovableStorageFs.canRead(inFlight) && RemovableStorageFs.length(inFlight) > 0) {
                    return inFlight;
                }
            }
        } catch (Exception ignored) {
            // Invalid or inaccessible path.
        }
        return null;
    }

    private static boolean isAllowedRecordingPath(File candidate) throws Exception {
        String candidatePath = candidate.getCanonicalPath();
        StorageManager sm = StorageManager.getInstance();
        List<File> roots = new ArrayList<>();
        roots.addAll(sm.getAllRecordingsDirs());
        roots.addAll(sm.getAllSurveillanceDirs());
        roots.addAll(sm.getAllProximityDirs());
        roots.add(new File(RecordingDirectoryRegistry.LEGACY_BASE));
        roots.add(new File(RecordingDirectoryRegistry.LEGACY_SENTRY));
        List<String> rootPaths = new ArrayList<>();
        for (File root : roots) {
            if (root == null) continue;
            rootPaths.add(root.getCanonicalPath());
        }
        return com.overdrive.app.storage.ManagedPathValidator
                .isUnderAnyRoot(candidatePath, rootPaths);
    }

    /**
     * Managed-root gate for INDEX-RESOLVED paths (audit finding, HIGH). The
     * ID-based routes (stream / download / delete / thumb / timeline) take
     * {@code abs_path} straight from the H2 row, while the filename routes
     * validate through {@link #isAllowedRecordingPath}. Rows normally only
     * ever point inside managed roots (upsert sources are the managed-dir
     * walkers), but the DB is NOT the authority on where the daemon may read
     * or delete — a corrupt/stale row, or a future upsert bug, must not
     * become an arbitrary-file read/delete with daemon privileges. Refuses
     * on any canonicalization failure (can't prove containment → deny).
     *
     * <p>Also requires a {@code .mp4} name (audit): every recordings row is
     * an .mp4 anchor by construction (all filename patterns end .mp4), so a
     * contained-but-non-mp4 abs_path — another clip's .json sidecar, a
     * directory — is corrupt by definition and must not be streamable or
     * deletable through the ID routes. Pure name check, no I/O; existence /
     * regular-file checks stay in the routes so stream/thumb keep their
     * 404-vs-410 distinction (lazy-delete UI depends on 410).
     */
    static boolean indexPathAllowed(File file) {
        if (file == null) return false;
        if (!file.getName().endsWith(".mp4")) return false;
        try {
            return isAllowedRecordingPath(file);
        } catch (Exception e) {
            return false;
        }
    }
    
    /**
     * Locate a JPEG sibling next to a recording. Used to serve hero / per-actor
     * thumbnails that ThumbnailBuffer writes alongside the MP4. Same security
     * + directory-search rules as findVideoFile.
     */
    private static File findSiblingJpeg(String jpegName) {
        if (jpegName == null || jpegName.isEmpty()) return null;
        if (jpegName.contains("..") || jpegName.contains("/")) return null;
        return findMediaByName(StorageManager.getInstance(), jpegName);
    }

    private static Set<String> splitCsvLower(String csv) {
        return splitCsv(csv, false);
    }

    private static Set<String> splitCsvUpper(String csv) {
        return splitCsv(csv, true);
    }

    private static Set<String> splitCsv(String csv, boolean uppercase) {
        if (csv == null || csv.isEmpty()) return java.util.Collections.emptySet();
        Set<String> out = new HashSet<>();
        for (String s : csv.split(",")) {
            String t = s.trim();
            t = uppercase ? t.toUpperCase(Locale.US) : t.toLowerCase(Locale.US);
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> params = new HashMap<>();
        if (query == null || query.isEmpty()) return params;

        for (String param : query.split("&")) {
            String[] kv = param.split("=", 2);
            if (kv.length == 2) {
                // URL-decode both halves so values with spaces or
                // unicode (e.g. place="Petaling Jaya" → "Petaling%20Jaya"
                // or "Cheras" → "Cheras") survive the round-trip.
                //
                // Important: java.net.URLDecoder.decode honours form-
                // urlencoded semantics where `+` decodes to space. Our
                // web client uses encodeURIComponent which emits `%20`
                // for spaces and passes literal `+` through unchanged.
                // Pre-escape `+` to `%2B` BEFORE decoding so a real-world
                // place name like "Marina Bay+" keeps its plus sign
                // instead of becoming "Marina Bay " (trailing space).
                // Pre-feature filters (class/severity/proximity) used a
                // fixed vocab without `+`; place names are user / OSM
                // strings and may contain it.
                //
                // Decode failure falls back to the raw value so a
                // malformed param can't break the request.
                String key = kv[0];
                String val = kv[1];
                try {
                    key = java.net.URLDecoder.decode(key.replace("+", "%2B"), "UTF-8");
                    val = java.net.URLDecoder.decode(val.replace("+", "%2B"), "UTF-8");
                } catch (Exception ignored) {}
                params.put(key, val);
            }
        }
        return params;
    }
    
    /** List recordings through the index, with warmup progress and pagination. */
    private static void listRecordings(OutputStream out, Map<String, String> params,
                                       int page, int pageSize) throws Exception {
        RecordingsIndex idx = RecordingsIndex.getInstance();

        // Index down (H2 closed the store and it could not be re-opened).
        // This MUST NOT be reported as an empty library: the clips are on
        // disk and an empty 200 response made events.html render "no
        // recordings" for hours while recordings kept being written. Report
        // the failure so clients show an error + retry instead.
        if (sendIndexUnavailable(out, "recordings", page, pageSize)) return;

        RecordingsIndex.WarmupSnapshot snap = idx.warmupState();
        if (isWarming(snap)) {
            // Warmup in flight — return progress so the UI shows the
            // skeleton. Empty recordings array preserves the response
            // shape; clients treat it as "no data yet, retry."
            JSONObject warming = new JSONObject();
            warming.put("success", true);
            warming.put("warming", true);
            JSONObject prog = new JSONObject();
            prog.put("done", snap.done);
            prog.put("total", snap.total);
            warming.put("progress", prog);
            warming.put("recordings", new JSONArray());
            warming.put("totalCount", 0);
            warming.put("totalPages", 1);
            warming.put("page", page);
            warming.put("pageSize", pageSize);
            HttpResponse.sendJson(out, warming.toString());
            return;
        }

        RecordingsIndex.Filter f = buildFilter(params, true);
        String group = applyGroup(params, f, idx.eventGroupsAvailable());

        int totalCount = idx.queryCount(f);
        int totalPages = (int) Math.ceil((double) totalCount / pageSize);
        if (totalPages == 0) totalPages = 1;
        page = Math.max(1, Math.min(page, totalPages));

        int offset = (page - 1) * pageSize;
        List<JSONObject> rows = idx.queryRecordings(f, pageSize, offset);
        if ("event".equals(group) && !eventsAttached(rows)) {
            // Partners could not be attached (logged by the index): serve Videos so hidden clips
            // never vanish. The Videos count is never lower, so the page stays in range.
            f.groupEvents = false;
            group = "video";
            totalCount = idx.queryCount(f);
            totalPages = Math.max(1, (int) Math.ceil((double) totalCount / pageSize));
            rows = idx.queryRecordings(f, pageSize, offset);
        }
        if ("event".equals(group)) {
            // Outside the index monitor: openSegments() stats the writers' .tmp files, so mark
            // calls it only when a row needs it.
            com.overdrive.app.server.timeline.PairPending.mark(rows,
                    com.overdrive.app.server.timeline.RecordingSpanHints::openSegments,
                    System.currentTimeMillis());
        }

        // Only raw, unfiltered first-page requests may trigger repair-on-read.
        // The non-empty drift check compares only scannable roots, not offline volumes.
        boolean unfiltered = isUnfilteredRequest(params);
        boolean reconcileKicked = false;
        if (totalCount == 0 && page == 1
                && unfiltered && hasAnyMp4OnDisk()) {
            reconcileKicked = kickBackgroundReconcile(idx);
        } else if (page == 1 && unfiltered) {
            maybeCheckIndexDriftAsync(idx);
        }

        JSONObject response = new JSONObject();
        response.put("success", true);
        // A reconciling reply has no rows to read in a mode, so clients keep their last one.
        if (group != null && !reconcileKicked) {
            response.put("group", group);
            putDashcamHint(response, idx);
        }
        response.put("recordings", new JSONArray(rows));
        response.put("totalCount", totalCount);
        response.put("totalPages", totalPages);
        response.put("page", page);
        response.put("pageSize", pageSize);
        // Hint to the client that the index is being rebuilt RIGHT NOW
        // (storage hot-plug, fresh boot, type-switch). Clients that see
        // this should retry the same request after ~1.5s — by then the
        // reconcile thread has likely populated the missing rows. The
        // existing `warming` flag covers the cold-boot case; this covers
        // the runtime "index drifted vs disk" case.
        if (reconcileKicked) {
            response.put("reconciling", true);
            response.put("retryAfterMs", 1500);
        }
        HttpResponse.sendJson(out, response.toString());
    }

    // Use raw values, not normalized filters: even an invalid nonblank filter
    // must suppress repair-on-read. Pagination and playback flags are not filters.
    static boolean isUnfilteredRequest(Map<String, String> params) {
        for (String key : new String[] {"type", "date", "class", "severity", "proximity",
                "place", "placeContains", "country", "storage", "parkingSessionId",
                "camera", "minConfidence"}) {
            if (!isEmptyFilterValue(params.get(key))) return false;
        }
        return true;
    }

    /** True when a raw query-string filter value is absent or blank. */
    private static boolean isEmptyFilterValue(String value) {
        return value == null || value.trim().isEmpty();
    }

    /**
     * Parking Intelligence narrowing: exact session id, CSV quadrant names,
     * and a 0..1 minimum confidence. Invalid numbers are ignored (no narrowing)
     * rather than 400'd so an older client can't break the list.
     */
    static void applyParkingExtras(RecordingsIndex.Filter f, String parkingSessionId,
                                   String cameras, String minConfidence) {
        if (f == null) return;
        if (!isEmptyFilterValue(parkingSessionId)) {
            String sid = parkingSessionId.trim();
            // Session ids are daemon-generated ("park_yyyyMMdd_HHmmss"); reject
            // anything that isn't a plain token so the value can't be abused.
            if (sid.matches("[A-Za-z0-9_\\-]{1,64}")) f.parkingSessionId = sid;
        }
        if (!isEmptyFilterValue(cameras)) {
            java.util.Set<String> set = new java.util.HashSet<>();
            for (String c : cameras.split(",")) {
                String t = c.trim().toLowerCase(Locale.US);
                if (t.equals("front") || t.equals("right") || t.equals("rear") || t.equals("left")) {
                    set.add(t);
                }
            }
            if (!set.isEmpty()) f.cameras = set;
        }
        if (!isEmptyFilterValue(minConfidence)) {
            try {
                double v = Double.parseDouble(minConfidence.trim());
                if (v > 0.0 && v <= 1.0) f.minConfidence = v;
            } catch (NumberFormatException ignored) {
                // no narrowing
            }
        }
    }

    /** List and playlist share all filters; place chips exclude exact place and parking extras. */
    static RecordingsIndex.Filter buildFilter(Map<String, String> params, boolean includeExactPlaceAndParking) {
        String typeFilter = params.get("type");
        String dateFilter = params.get("date");
        String placeFilter = includeExactPlaceAndParking ? params.get("place") : null;
        String placeContainsFilter = params.get("placeContains");
        String countryFilter = params.get("country");
        RecordingsIndex.Filter f = new RecordingsIndex.Filter();
        // Multi-type CSV is the native-fragment path (Dashcam segment
        // wants NORMAL + OEM_DASHCAM + PROXIMITY together). Single-type
        // (web events.html) stays as-is and auto-folds oemDashcam under
        // "normal" via RecordingsIndex.buildWhere.
        if (typeFilter != null && typeFilter.indexOf(',') >= 0) {
            f.types = splitCsvLower(typeFilter);
            // Caller might have meant "normal+anything" — keep auto-fold
            // by also adding oemDashcam when normal is present.
            if (f.types.contains("normal")) f.types.add("oemdashcam"); // intentional lowercase
            // Re-canonicalize: server stored types are camel-case
            // ("oemDashcam"). Map our lowercase tokens back.
            java.util.Set<String> canon = new java.util.HashSet<>();
            for (String t : f.types) {
                switch (t) {
                    case "oemdashcam":
                    case "oem_dashcam": canon.add("oemDashcam"); break;
                    default: canon.add(t); // Preserve all other tokens, including unknown types.
                }
            }
            f.types = canon;
        } else {
            f.type = (typeFilter != null && !typeFilter.isEmpty()) ? typeFilter : null;
        }
        f.date = (dateFilter != null && !dateFilter.isEmpty()) ? dateFilter : null;
        f.classes = splitCsvLower(params.get("class"));
        f.severities = splitCsvUpper(params.get("severity"));
        f.proximities = splitCsvUpper(params.get("proximity"));
        f.place = (placeFilter != null && !placeFilter.isEmpty())
                ? placeFilter.toLowerCase(Locale.US) : null;
        f.placeContains = (placeContainsFilter != null && !placeContainsFilter.isEmpty())
                ? placeContainsFilter.toLowerCase(Locale.US) : null;
        f.country = (countryFilter != null && !countryFilter.isEmpty())
                ? countryFilter.toLowerCase(Locale.US) : null;
        // Storage-volume filter: comma-separated INTERNAL / SD_CARD / USB,
        // upper-cased to match the stored column tokens. Empty/missing = all
        // volumes (the index already spans internal + SD + USB).
        f.storages = splitCsvUpper(params.get("storage"));
        if (includeExactPlaceAndParking) {
            applyParkingExtras(f, params.get("parkingSessionId"),
                    params.get("camera"), params.get("minConfidence"));
            f.groupEvents = "event".equals(params.get("group"));
        }
        return f;
    }

    /** The group echo: null without a group parameter, else the mode the index will apply. */
    static String applyGroup(Map<String, String> params, RecordingsIndex.Filter f,
                             boolean available) {
        if (!params.containsKey("group")) return null;
        if (!available) f.groupEvents = false;
        return f.groupEvents ? "event" : "video";
    }

    /** attachEvents is all or nothing, so the first row tells whether partners were attached. */
    static boolean eventsAttached(List<JSONObject> rows) {
        return rows.isEmpty() || rows.get(0).has("partners");
    }

    /** For the Events toggle; omitted when the probe fails, so clients keep their last value. */
    private static void putDashcamHint(JSONObject response, RecordingsIndex idx) throws Exception {
        Boolean dashcam = idx.hasDashcamClips();
        if (dashcam != null) response.put("hasDashcamClips", dashcam.booleanValue());
    }

    /**
     * Cheap probe — used to decide whether an empty index merits a
     * reconcile kick. Returns at the first .mp4 found across any
     * recording dir; doesn't exhaustively walk.
     */
    private static boolean hasAnyMp4OnDisk() {
        StorageManager sm = StorageManager.getInstance();
        for (File dir : sm.getAllRecordingsDirs()) {
            if (dirHasMp4(dir)) return true;
        }
        for (File dir : sm.getAllSurveillanceDirs()) {
            if (dirHasMp4(dir)) return true;
        }
        for (File dir : sm.getAllProximityDirs()) {
            if (dirHasMp4(dir)) return true;
        }
        return false;
    }

    private static boolean dirHasMp4(File dir) {
        if (dir == null) return false;
        // Use StorageManager.listMp4Files for the FUSE shell-fallback —
        // SD-card listFiles() returns null under daemon UID 2000 even when
        // the dir is full. Without this, repair-on-read would never trigger
        // on the volume the user actually configured.
        File[] files = StorageManager.getInstance().listMp4Files(dir);
        return files != null && files.length > 0;
    }

    /**
     * @return true only when the coalesced repair request was accepted.
     */
    private static boolean kickBackgroundReconcile(RecordingsIndex idx) {
        return idx.requestReconcile("api-repair-on-read");
    }

    // ==================== Read-drift check (non-empty index) ====================
    // (audit: non-empty repair-on-read). The empty-index gate above can't see
    // an index that has SOME rows but is missing most of the disk (dropped
    // FileObserver events on a FUSE mount that never unmounted — so no mount
    // transition, no notification, and the hourly reconcile is the only
    // healer). This check compares an authoritative disk count against the
    // index count under the same roots, in the background, at most once per
    // cooldown window, and kicks a coalesced reconcile on mismatch.
    //
    // Safety properties:
    //  - AUTHORITATIVE ONLY: any present-but-incompletely-listed directory
    //    aborts the whole check (a partial listing undercounts and would
    //    fire spurious reconciles). Missing dirs = offline volume, excluded
    //    from BOTH sides of the comparison.
    //  - CONVERGENT: every mismatch source is repaired by the reconcile it
    //    triggers (missing rows upserted, stale rows pruned under
    //    authoritative roots, NULL abs_path repaired by upsert), so the
    //    comparison can't re-fire forever on the same state.
    //  - BOUNDED: one shell-ls walk per cooldown window, on a daemon thread,
    //    never on the request path. Equal-counts-different-files drift is
    //    accepted as undetectable here; the periodic reconcile covers it.

    private static final long DRIFT_CHECK_INTERVAL_MS = 5 * 60_000L;
    private static volatile long lastDriftCheckAtMs = 0;
    private static final Object driftCheckGate = new Object();

    /** Cooldown-gated fire-and-forget wrapper around {@link #checkIndexDrift}. */
    private static void maybeCheckIndexDriftAsync(RecordingsIndex idx) {
        long now = System.currentTimeMillis();
        synchronized (driftCheckGate) {
            if (now - lastDriftCheckAtMs < DRIFT_CHECK_INTERVAL_MS) return;
            lastDriftCheckAtMs = now;
        }
        try {
            Thread t = new Thread(() -> checkIndexDrift(idx), "IndexDriftCheck");
            t.setDaemon(true);
            t.start();
        } catch (Throwable ignored) {
            // Thread spawn failure — next window retries.
        }
    }

    private static void checkIndexDrift(RecordingsIndex idx) {
        try {
            StorageManager sm = StorageManager.getInstance();
            java.util.List<java.io.File> dirs = new java.util.ArrayList<>();
            dirs.addAll(sm.getAllRecordingsDirs());
            dirs.addAll(sm.getAllSurveillanceDirs());
            dirs.addAll(sm.getAllProximityDirs());

            java.util.Set<String> diskIds = new java.util.HashSet<>();
            java.util.List<String> roots = new java.util.ArrayList<>();
            for (java.io.File dir : dirs) {
                // Missing dir → offline volume (or never-created category
                // dir): excluded from both sides of the comparison.
                if (dir == null || !RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) continue;
                StorageManager.DirListing listing = sm.listMp4FilesChecked(dir);
                if (!listing.complete) {
                    // Present but unlistable/partial — comparison would be
                    // built on a non-authoritative count. Abort entirely.
                    return;
                }
                if (!roots.contains(dir.getAbsolutePath())) {
                    roots.add(dir.getAbsolutePath());
                }
                for (java.io.File f : listing.files) {
                    // Mirror reconcile's eligibility (isFile + size>0) so the
                    // two sides count the same volume-aware population.
                    if (RemovableStorageFs.isFile(f) && RemovableStorageFs.length(f) > 0
                            && !StorageManager.hasPublishedSurveillanceMarker(f)) {
                        diskIds.add(RecordingIdentity.fromFile(f).recordingId);
                    }
                }
            }
            if (roots.isEmpty()) return;

            int indexCount = idx.countRowsUnderRoots(roots);
            if (indexCount < 0) return;  // index unavailable — skip, don't compare against 0

            if (diskIds.size() != indexCount) {
                idx.requestReconcile("read-drift (disk=" + diskIds.size()
                        + ", indexed=" + indexCount + ")");
            }
        } catch (Throwable t) {
            // Best-effort background check — never let it surface to a request.
        }
    }

    /**
     * Distinct places across the filtered set. Same filter inputs as
     * {@link #listRecordings} except the place filter itself — chips
     * are derived from "places that are reachable under the current
     * type/date/class/severity/proximity context," NOT from the
     * already-narrowed-by-place subset (that would always return only
     * the active chip).
     *
     * <p>Returns top {@link #PLACES_LIMIT} entries by count, alpha
     * tiebreak, with bucketed display label = canonical mixed-case
     * picked from the most recent clip in each bucket.
     */
    private static void listPlaces(OutputStream out, Map<String, String> params) throws Exception {
        if (sendIndexUnavailable(out, "places")) return;
        RecordingsIndex.Filter f = buildFilter(params, false);
        List<RecordingsIndex.PlaceBucket> buckets =
                RecordingsIndex.getInstance().queryPlaces(f, PLACES_LIMIT);

        JSONArray places = new JSONArray();
        for (RecordingsIndex.PlaceBucket b : buckets) {
            JSONObject row = new JSONObject();
            row.put("key", b.label.toLowerCase(Locale.US)); // matches /api/recordings?place=
            row.put("label", b.label);
            row.put("count", b.count);
            places.put(row);
        }

        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("places", places);
        response.put("totalDistinct", places.length());
        HttpResponse.sendJson(out, response.toString());
    }

    /** Cap mirrored across native + web. */
    private static final int PLACES_LIMIT = 8;

    /**
     * Emit a 503 {@code indexUnavailable} response when the recordings index
     * is down, and report whether the caller should stop.
     *
     * <p>Every index-backed endpoint must go through this. When H2 closes the
     * store underneath the daemon, the query methods return empty
     * lists/zeroed aggregates — indistinguishable from a genuinely empty
     * library. Reporting that as {@code success:true} is what made the field
     * failure invisible: events.html rendered "no recordings" and the native
     * header rendered "0 clips" while the clips sat on disk, and the native
     * client's direct-FS fallback (which triggers on a null payload) was
     * skipped because the payload looked valid.
     *
     * @return true when the error response was sent and the caller must return.
     */
    private static boolean sendIndexUnavailable(OutputStream out, String surface)
            throws Exception {
        return sendIndexUnavailable(out, surface, 1, 0);
    }

    private static boolean sendIndexUnavailable(OutputStream out, String surface,
                                                int page, int pageSize) throws Exception {
        // Tri-state check (see RecordingsIndex.isUnavailableForClients):
        // reports true only when an empty answer would be a lie — the index
        // was up and died, or init() permanently failed. A cold boot (HTTP
        // server accepts requests before the index init thread runs) falls
        // through to the normal warming / repair-on-read response, because
        // 503-ing there would blank the storage card, calendar and place chips
        // on the first page load after every boot.
        if (!RecordingsIndex.getInstance().isUnavailableForClients()) return false;
        JSONObject err = new JSONObject();
        err.put("success", false);
        err.put("indexUnavailable", true);
        err.put("error", Messages.get("errors.recordings_index_unavailable"));
        err.put("retryAfterMs", 5000);
        // Preserve each surface's collection key so a client that reads only
        // the payload field degrades to "empty" rather than throwing on a
        // missing key. success=false is the authoritative signal.
        if ("places".equals(surface)) {
            err.put("places", new JSONArray());
            err.put("totalDistinct", 0);
        } else if ("dates".equals(surface)) {
            err.put("dates", new JSONArray());
        } else if ("recordings".equals(surface)) {
            err.put("recordings", new JSONArray());
            err.put("totalCount", 0);
            err.put("totalPages", 1);
            err.put("page", page);
            err.put("pageSize", pageSize);
        }
        HttpResponse.sendJson(out, 503, err.toString());
        return true;
    }

    
    


    
    /**
     * Get dates that have recordings (for calendar highlighting).
     */
    private static void getDatesWithRecordings(OutputStream out) throws Exception {
        // Indexed GROUP BY ymd — single SQL pass. Replaces the prior
        // multi-dir walk that re-stat'd every file across active +
        // mirror + legacy paths.
        if (sendIndexUnavailable(out, "dates")) return;
        List<RecordingsIndex.DateBucket> buckets =
                RecordingsIndex.getInstance().queryDates();

        JSONArray datesArray = new JSONArray();
        for (RecordingsIndex.DateBucket b : buckets) {
            JSONObject dateObj = new JSONObject();
            dateObj.put("date", b.date);
            dateObj.put("count", b.count);
            dateObj.put("hasSentry", b.hasSentry);
            datesArray.put(dateObj);
        }

        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("dates", datesArray);
        HttpResponse.sendJson(out, response.toString());
    }
    
    
    /**
     * Storage stats backed by the RecordingsIndex aggregate query.
     * Replaces the prior multi-dir + multi-mirror walk that stat()'d every
     * file across SD/USB/internal mirrors via FUSE — cost dropped from
     * O(N files × dirs) FUSE round-trips to a single SQL aggregate.
     *
     * <p>Wire format is a strict superset of the legacy response: every
     * field that existed before is still emitted with the same name and
     * units, so events.js / recording.js / surveillance.js storage cards
     * keep working unchanged. The cleanups added are net-new fields
     * (totalBytes alias, structured per-type sub-objects).
     */
    private static void getStorageStats(OutputStream out, boolean volumes) throws Exception {
        // Index down: emitting all-zero counters here would be reported as
        // authoritative ("0 clips, 0 B") by both the web storage card and the
        // native header — and the native client's direct-FS fallback ladder
        // only engages when fetchStats() returns null. Fail loudly instead.
        if (sendIndexUnavailable(out, "stats")) return;
        StorageManager storage = StorageManager.getInstance();
        RecordingsIndex.Stats s = RecordingsIndex.getInstance().queryStats();

        // Available space from the active recordings volume.
        File activeRecDir = storage.getRecordingsDir();
        long availableSpace = activeRecDir != null && RemovableStorageFs.exists(activeRecDir)
                ? RemovableStorageFs.getFreeSpace(activeRecDir) : 0;
        long totalSpace = activeRecDir != null && RemovableStorageFs.exists(activeRecDir)
                ? RemovableStorageFs.getTotalSpace(activeRecDir) : 0;

        JSONObject response = new JSONObject();
        response.put("success", true);

        // Legacy flat fields — preserved verbatim for client compat.
        response.put("normalCount", s.normalCount);
        response.put("normalSize", s.normalBytes);
        response.put("normalSizeFormatted", RecordingSizeFormatter.format(s.normalBytes, Locale.US));
        response.put("sentryCount", s.sentryCount);
        response.put("sentrySize", s.sentryBytes);
        response.put("sentrySizeFormatted", RecordingSizeFormatter.format(s.sentryBytes, Locale.US));
        response.put("proximityCount", s.proximityCount);
        response.put("proximitySize", s.proximityBytes);
        response.put("proximitySizeFormatted", RecordingSizeFormatter.format(s.proximityBytes, Locale.US));
        response.put("replayCount", s.replayCount);
        response.put("replaySize", s.replayBytes);
        response.put("replaySizeFormatted", RecordingSizeFormatter.format(s.replayBytes, Locale.US));
        response.put("totalCount", s.totalCount());
        response.put("totalSize", s.totalBytes());
        response.put("totalSizeFormatted", RecordingSizeFormatter.format(s.totalBytes(), Locale.US));
        response.put("availableSpace", availableSpace);
        response.put("availableSpaceFormatted", RecordingSizeFormatter.format(availableSpace, Locale.US));
        response.put("totalSpace", totalSpace);
        response.put("totalSpaceFormatted", RecordingSizeFormatter.format(totalSpace, Locale.US));
        response.put("normalTodayCount", s.normalToday);
        response.put("sentryTodayCount", s.sentryToday);
        response.put("proximityTodayCount", s.proximityToday);
        response.put("replayTodayCount", s.replayToday);
        response.put("totalTodayCount", s.totalToday());

        // Storage limits.
        long recLimitMb = storage.getRecordingsLimitMb();
        long surLimitMb = storage.getSurveillanceLimitMb();
        response.put("recordingsLimitMb", recLimitMb);
        response.put("surveillanceLimitMb", surLimitMb);
        response.put("recordingsLimitBytes", recLimitMb * 1024L * 1024L);
        response.put("surveillanceLimitBytes", surLimitMb * 1024L * 1024L);
        // Replays AND proximity events live under the same 'recordings' category as
        // cam_*/dvr_* (StorageManager auxiliary prefixes), so all three count toward
        // the recordings limit here. Omitting proximity understated the bar while the
        // reaper measured it — the card read "in cap" as dashcam clips were deleted.
        response.put("recordingsUsagePercent",
                recLimitMb > 0 ? Math.round(
                        (s.normalBytes + s.replayBytes + s.proximityBytes) * 100.0
                        / (recLimitMb * 1024L * 1024L)) : 0);
        response.put("surveillanceUsagePercent",
                surLimitMb > 0 ? Math.round(s.sentryBytes * 100.0 / (surLimitMb * 1024L * 1024L)) : 0);
        response.put("recordingsPath", getRecordingsDir());
        response.put("surveillancePath", getSentryDir());

        // Modernized per-type sub-objects — same data, cleaner shape for
        // future clients. Existing clients ignore these.
        JSONObject byType = new JSONObject();
        byType.put("normal", typeBlock(s.normalCount, s.normalBytes, s.normalToday));
        byType.put("sentry", typeBlock(s.sentryCount, s.sentryBytes, s.sentryToday));
        byType.put("proximity", typeBlock(s.proximityCount, s.proximityBytes, s.proximityToday));
        byType.put("replay", typeBlock(s.replayCount, s.replayBytes, s.replayToday));
        response.put("byType", byType);
        Map<String, Map<String, Long>> byVolume = volumes ? RecordingsIndex.getInstance().queryVolumeBytes() : null;
        if (byVolume != null) response.put("byVolume", new JSONObject(byVolume));

        // Index health surface — clients can detect a still-warming index.
        RecordingsIndex.WarmupSnapshot snap = RecordingsIndex.getInstance().warmupState();
        if (isWarming(snap)) {
            JSONObject warm = new JSONObject();
            warm.put("warming", true);
            warm.put("done", snap.done);
            warm.put("total", snap.total);
            response.put("indexState", warm);
        } else {
            // A half-built index would answer false: absent while warming means unknown.
            putDashcamHint(response, RecordingsIndex.getInstance());
        }
        // Field diagnostics: nonzero means H2 closed the store under the
        // daemon at least once and it was re-opened. Cheap to surface and it
        // is the signal that would have made the original "recordings missing
        // from events.html" report diagnosable without a full log pull.
        int reconnects = RecordingsIndex.getInstance().reconnectCount();
        if (reconnects > 0) response.put("indexReconnects", reconnects);

        HttpResponse.sendJson(out, response.toString());
    }

    private static JSONObject typeBlock(long count, long bytes, long today) throws Exception {
        JSONObject o = new JSONObject();
        o.put("count", count);
        o.put("bytes", bytes);
        o.put("bytesFormatted", RecordingSizeFormatter.format(bytes, Locale.US));
        o.put("todayCount", today);
        return o;
    }
    
    
    /**
     * Stream video file with optional Range support and ETag-based caching.
     *
     * Finalized event recordings are immutable (the daemon writes to
     * <name>.mp4.tmp and atomically renames once the file is closed), so we
     * emit a strong ETag derived from length+mtime and a 24h max-age so the
     * WebView's HTTP cache can serve repeat playback locally instead of
     * re-streaming from the daemon. Cache headers are added in
     * HttpResponse.sendVideo / sendVideoRange.
     */
    private static void streamVideo(
            OutputStream out,
            String filename,
            String requestedPath,
            String rangeHeader,
            String ifNoneMatchHeader) throws Exception {
        // Security: prevent path traversal
        if (filename.contains("..") || filename.contains("/")) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_invalid_filename"));
            return;
        }

        // Use shared findVideoFile which checks ALL storage locations
        File file = findVideoFile(filename, requestedPath, false);

        if (file == null) {
            HttpResponse.sendError(out, 404, Messages.get("errors.recordings_not_found_with_filename", filename));
            return;
        }

        streamVideoFile(out, file, rangeHeader, ifNoneMatchHeader, false);
    }

    private static void streamVideoById(OutputStream out, String recordingId,
                                        String rangeHeader, String ifNoneMatchHeader, boolean playback) throws Exception {
        if (!validRecordingId(recordingId)) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_invalid_filename"));
            return;
        }
        RecordingsIndex.RecordingRef ref =
                RecordingsIndex.getInstance().resolveById(recordingId);
        if (ref == null) {
            HttpResponse.sendError(out, 404, Messages.get("errors.recordings_not_found"));
            return;
        }
        File file = ref.file();
        if (!indexPathAllowed(file)) {
            HttpResponse.sendError(out, 404, Messages.get("errors.recordings_not_found"));
            return;
        }
        if (!RemovableStorageFs.isFile(file) || !RemovableStorageFs.canRead(file)) {
            HttpResponse.sendError(out, 410, Messages.get("errors.recordings_file_no_longer_accessible"));
            return;
        }
        streamVideoFile(out, file, rangeHeader, ifNoneMatchHeader, playback);
    }

    private static void streamVideoFile(OutputStream out, File file, String rangeHeader,
                                        String ifNoneMatchHeader, boolean playback) throws Exception {
        // A byte range cached for playback must never be reused for an original download.
        long length = RemovableStorageFs.length(file);
        String etag = "\"" + (playback ? "play1-" : "") + length + "-" + RemovableStorageFs.lastModified(file) + "\"";
        if (ifNoneMatchHeader != null && etagMatches(ifNoneMatchHeader, etag)) {
            HttpResponse.sendNotModified(out, etag);
            return;
        }

        try {
            long[] range = HttpResponse.parseSingleByteRange(rangeHeader, length);
            if (playback) {
                HttpResponse.sendPlayback(out, file, length, range, etag);
            } else if (range != null) {
                HttpResponse.sendVideoRange(out, file, range[0], range[1], etag);
            } else {
                HttpResponse.sendVideo(out, file, etag);
            }
        } catch (IndexOutOfBoundsException e) {
            HttpResponse.sendRangeNotSatisfiable(
                    out,
                    RemovableStorageFs.length(file),
                    Messages.get("errors.recordings_range_not_satisfiable"));
        } catch (IllegalArgumentException e) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_invalid_range_header"));
        } catch (java.io.FileNotFoundException e) {
            // File disappeared between check and read (SD card unmount)
            HttpResponse.sendError(out, 410, Messages.get("errors.recordings_file_no_longer_accessible"));
        }
    }

    /**
     * Check whether the client's If-None-Match header matches our ETag.
     * Tolerates the wildcard form, weak prefix ("W/"), and comma-separated
     * lists per RFC 7232 §3.2.
     */
    private static boolean etagMatches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || etag == null) return false;
        if ("*".equals(ifNoneMatch.trim())) return true;
        for (String token : ifNoneMatch.split(",")) {
            String t = token.trim();
            if (t.startsWith("W/")) t = t.substring(2);
            if (t.equals(etag)) return true;
        }
        return false;
    }

    /**
     * Delete a recording.
     */
    private static void deleteRecording(
            OutputStream out,
            String filename,
            String requestedPath) throws Exception {
        // Security: prevent path traversal
        if (filename.contains("..") || filename.contains("/")) {
            HttpResponse.sendJsonError(out, Messages.get("errors.recordings_invalid_filename"));
            return;
        }
        
        // Use shared findVideoFile which checks ALL storage locations
        File file = findVideoFile(filename, requestedPath, false);
        
        if (file == null) {
            HttpResponse.sendJsonError(out, Messages.get("errors.recordings_not_found"));
            return;
        }
        
        deleteResolvedRecording(out, file, filename);
    }

    private static void deleteRecordingById(OutputStream out, String recordingId) throws Exception {
        if (!validRecordingId(recordingId)) {
            HttpResponse.sendJsonError(out, Messages.get("errors.recordings_invalid_filename"));
            return;
        }
        RecordingsIndex.RecordingRef ref =
            RecordingsIndex.getInstance().resolveById(recordingId);
        if (ref == null) {
            HttpResponse.sendJsonError(out, Messages.get("errors.recordings_not_found"));
            return;
        }
        File file = ref.file();
        if (!indexPathAllowed(file)) {
            HttpResponse.sendJsonError(out, Messages.get("errors.recordings_not_found"));
            return;
        }
        // Regular-file check before the unlink (audit): a corrupt row whose
        // contained path is a DIRECTORY named *.mp4 must not be deletable.
        if (RemovableStorageFs.exists(file) && !RemovableStorageFs.isFile(file)) {
            HttpResponse.sendJsonError(out, Messages.get("errors.recordings_not_found"));
            return;
        }
        deleteResolvedRecording(out, file, ref.filename);
    }

    /** Both single-delete routes reach this only after their own path checks. */
    private static void deleteResolvedRecording(OutputStream out, File file, String filename)
            throws Exception {
        try { com.overdrive.app.server.timeline.TimelineLedger.noteDeleting(file, "user"); } catch (Throwable ignored) { }
        boolean deleted = RemovableStorageFs.delete(file);
        if (deleted) {
            deleteSidecars(file, filename, null);
        }
        JSONObject response = new JSONObject();
        response.put("success", deleted);
        if (!deleted) response.put("error", Messages.get("errors.recordings_delete_failed"));
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * Sweep the .mp4's sidecar files: JSON event timeline, cached thumb,
     * v3 hero JPEG, per-actor thumbs ({@code thumb_<base>_a*.jpg}).
     *
     * Mirrors RecordingScanner.deleteRecording on the Android side — without
     * this sweep, web-UI deletes leak hero/per-actor JPEGs into the storage
     * directory until disk fills (the loop-rotation cleanup also doesn't see
     * them because it only iterates .mp4 files).
     */
    /**
     * Public wrapper so the surveillance engine (different package) can delete an
     * event's sidecars when discarding a confirmed-empty false-positive recording.
     * Also removes the {@code .srt} subtitle sibling, which the private
     * {@link #deleteSidecars} historically did not cover.
     */
    public static void deleteEventSidecars(File mp4File, String filename) {
        if (mp4File == null || filename == null) return;
        // deleteSidecars covers .json/.srt/.jpg/per-actor thumbs AND ends by
        // invalidating the storage size/count cache. The separate .srt block that
        // used to live here was redundant (deleteSidecars deletes the same path)
        // and, once the invalidation moved into deleteSidecars, it also ran too
        // late to be counted — so it is gone rather than reordered.
        deleteSidecars(mp4File, filename, null);
    }

    /** {@code actorThumbs}: each folder's per-actor thumbs, listed once per request; null lists for this clip only. */
    private static void deleteSidecars(File mp4File, String filename, Map<String, File[]> actorThumbs) {
        // This helper is the single index-removal owner. It delegates to
        // RecordingsIndex.removeByPath(), so a second explicit remove here
        // would repeat the synchronized DELETE and advance the tombstone
        // sequence twice for every file deletion.
        invalidateRecordingCache(mp4File.getAbsolutePath());

        // SECURITY (audit): derive every sidecar name from the VALIDATED
        // file's own name, NEVER from the caller-supplied string. ID routes
        // pass ref.filename straight from the DB row — a separate column from
        // the abs_path the managed-root gate checked — so a malformed row
        // ("../../x.mp4") would traverse out of sidecarDir during deletion.
        // File.getName() cannot contain separators, so names built from it
        // cannot escape. The parameter is retained only for caller-side
        // logging compatibility and is deliberately unused for path building.
        String name = mp4File.getName();

        // Sidecar stem: strip a TRAILING ".mp4" only.
        //
        // These three used filename.replace(".mp4", "<ext>"), which is wrong in two
        // ways and silently leaked sidecars: replace() rewrites EVERY occurrence,
        // so "event_a.mp4_2.mp4" produced "event_a.json_2.json" instead of
        // "event_a.mp4_2.json"; and for a name without a trailing ".mp4" it
        // returned the name unchanged, so the code stat'ed the video path itself
        // and never touched the real sidecar. SrtWriter/LocationSidecarWriter build
        // these names by stripping at the LAST dot, so this now matches the writers.
        String stem = name.endsWith(".mp4")
                ? name.substring(0, name.length() - ".mp4".length())
                : name;
        File sidecarDir = mp4File.getParentFile();

        // JSON event timeline
        File jsonFile = new File(sidecarDir, stem + ".json");
        if (RemovableStorageFs.exists(jsonFile)) RemovableStorageFs.delete(jsonFile);

        // SRT subtitle sidecar (parity — future callers shouldn't re-hit the gap).
        File srtFile = new File(sidecarDir, stem + ".srt");
        if (RemovableStorageFs.exists(srtFile)) RemovableStorageFs.delete(srtFile);

        // Cached thumbnail
        File thumbFile = new File(getThumbnailCacheDir(), stem + ".jpg");
        if (RemovableStorageFs.exists(thumbFile)) RemovableStorageFs.delete(thumbFile);
        String recordingId = RecordingIdentity.fromPath(mp4File.getAbsolutePath()).recordingId;
        File idThumbFile = new File(getThumbnailCacheDir(), recordingId + ".jpg");
        if (RemovableStorageFs.exists(idThumbFile)) RemovableStorageFs.delete(idThumbFile);
        // lv2-sentry: the OverDrive Launcher's Sentry card copy of its hero goes with it
        File cardStill = com.overdrive.app.rails.widgets.SentryStills.cardFile(
            new File(getThumbnailCacheDir()), recordingId);
        if (cardStill != null && RemovableStorageFs.exists(cardStill)) RemovableStorageFs.delete(cardStill);

        // v3 hero JPEG sibling: <base>.jpg next to the mp4.
        //
        // This used to `return` when the parent wasn't readable, which skipped the
        // cache invalidation at the tail — even though the .mp4/.json/.srt are
        // already deleted by this point, so their bytes stayed in the reported
        // size. The bail is reachable in practice: it is exactly the FUSE-mounted
        // SD/USB case under daemon UID 2000 that the per-actor lister below exists
        // to work around. Scoped as an if-block so the tail always runs.
        File parent = mp4File.getParentFile();
        if (parent != null && RemovableStorageFs.canRead(parent)) {
            String base = name.endsWith(".mp4")
                    ? name.substring(0, name.length() - 4)
                    : name;
            File heroSibling = new File(parent, base + ".jpg");
            if (RemovableStorageFs.exists(heroSibling)) RemovableStorageFs.delete(heroSibling);

            // Per-actor thumbs: thumb_<base>_a<id>(_<rel>).jpg
            // Anchor with "_a" so a sibling segment named "<base>_2.mp4" with
            // its own thumbs at "thumb_<base>_2_a*.jpg" is NOT swept when we
            // delete <base>.mp4 — the underscore-after-_2_ is followed by 'a'
            // for actor thumbs, but "_2_" itself is followed by an actor digit
            // that the original prefix-only check would catch incorrectly.
            final String perActorPrefix = "thumb_" + base + "_a";
            // Route through StorageManager's FUSE-aware lister so SD-card +
            // USB cleanup doesn't silently leak per-actor thumbs when
            // listFiles() returns null on those FUSE mounts.
            File[] perActor = actorThumbs == null
                    ? StorageManager.getInstance().listFilesWithFallback(parent, perActorPrefix, ".jpg")
                    : actorThumbs.computeIfAbsent(parent.getPath(), folder -> StorageManager.getInstance()
                            .listFilesWithFallback(parent, "thumb_", ".jpg"));
            for (File f : perActor) if (f.getName().startsWith(perActorPrefix)) RemovableStorageFs.delete(f);
        }

        // The mp4 + every sidecar counted toward the category's reported size is
        // now gone. The storage card's size/count cache is served
        // stale-while-revalidate, so without this the freed space isn't reflected
        // until the TTL lapses — a user who just deleted clips would still see
        // the old usage. Common tail of both deleteRecording and
        // batchDeleteRecordings, so one call covers both. Category is derived
        // from the filename prefix (event_* = surveillance, proximity_* =
        // proximity, cam*/dvr_/replay_ = recordings); null would clear all
        // categories, which is also correct but does more work than needed.
        try {
            StorageManager.getInstance()
                    .invalidateCategorySizeCache(categoryForFilename(filename));
        } catch (Throwable ignored) {
            // Never let cache bookkeeping fail a delete that already succeeded.
        }
    }

    /** Map a recording filename to the StorageManager category whose reported
     *  size/count includes it. Returns null (= all categories) when unknown, so
     *  an unrecognised name errs toward a correct-but-broader invalidation. */
    private static String categoryForFilename(String filename) {
        if (filename == null) return null;
        if (filename.startsWith("event_")) return "surveillance";
        if (filename.startsWith("proximity_")) return "proximity";
        if (filename.startsWith("cam") || filename.startsWith("dvr_")
                || filename.startsWith("replay_")) return "recordings";
        return null;
    }
    
    /**
     * Batch delete multiple recordings at once.
     * Accepts JSON body: { "filenames": ["file1.mp4", "file2.mp4", ...] }
     * Returns: { "success": true, "deleted": N, "failed": N, "errors": [...] }
     */
    private static void batchDeleteRecordings(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        
        if (body == null || body.isEmpty()) {
            response.put("success", false);
            response.put("error", Messages.get("errors.recordings_body_required"));
            HttpResponse.sendJson(out, response.toString());
            return;
        }
        
        try {
            JSONObject request = new JSONObject(body);
                JSONArray ids = request.optJSONArray("ids");
                JSONArray filenames = request.optJSONArray("filenames");
            
                if ((ids == null || ids.length() == 0)
                    && (filenames == null || filenames.length() == 0)) {
                response.put("success", false);
                response.put("error", Messages.get("errors.recordings_no_filenames"));
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            
            // Limit batch size to prevent abuse
            int maxBatch = 100;
            int idCount = ids != null ? ids.length() : 0;
            int filenameCount = filenames != null ? filenames.length() : 0;
            int batchSize = idCount + filenameCount;
            if (batchSize > maxBatch) {
                response.put("success", false);
                response.put("error", Messages.get("errors.recordings_max_batch_with_count", maxBatch));
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            
            int deleted = 0;
            int failed = 0;
            JSONArray errors = new JSONArray();
            Map<String, File[]> actorThumbs = new HashMap<>();
            
            for (int i = 0; i < batchSize; i++) {
                String recordingId = i < idCount ? ids.getString(i) : null;
                String filename = recordingId == null ? filenames.getString(i - idCount) : null;
                
                // Security: prevent path traversal
                if ((recordingId != null && !validRecordingId(recordingId))
                        || (filename != null && (filename.contains("..") || filename.contains("/")))) {
                    failed++;
                    errors.put((recordingId != null ? recordingId : filename) + ": invalid identity");
                    continue;
                }
                
                RecordingsIndex.RecordingRef ref = recordingId != null
                        ? RecordingsIndex.getInstance().resolveById(recordingId) : null;
                File file = recordingId != null
                    ? (ref != null ? ref.file() : null)
                    : findVideoFile(filename);
                // Index-resolved path must pass the managed-root gate before a
                // delete (same rule as deleteRecordingById). Filename branch is
                // safe by construction: findVideoFile builds File(dir, name)
                // from managed dirs with a traversal-checked name.
                if (file != null && ref != null
                        && (!indexPathAllowed(file) || (RemovableStorageFs.exists(file) && !RemovableStorageFs.isFile(file)))) {
                    file = null;  // treated as not-found below
                }
                String resolvedFilename = ref != null ? ref.filename : filename;
                if (file == null) {
                    failed++;
                    errors.put((recordingId != null ? recordingId : filename) + ": not found");
                    continue;
                }
                
                try { com.overdrive.app.server.timeline.TimelineLedger.noteDeleting(file, "user"); } catch (Throwable ignored) { }
                boolean success = RemovableStorageFs.delete(file);
                if (success) {
                    deleted++;
                    deleteSidecars(file, resolvedFilename, actorThumbs);
                } else {
                    failed++;
                    errors.put((recordingId != null ? recordingId : filename) + ": delete failed");
                }
            }
            
            response.put("success", true);
            response.put("deleted", deleted);
            response.put("failed", failed);
            if (errors.length() > 0) {
                response.put("errors", errors);
            }
            
        } catch (Exception e) {
            response.put("success", false);
            response.put("error", Messages.get("errors.invalid_request_with_detail", e.getMessage()));
        }
        
        HttpResponse.sendJson(out, response.toString());
    }
    
    /**
     * POST /api/recordings/delete-events {"ids": [...], "partnerIds": [...]}: ids are Events-mode
     * rows, at most 100. Without partnerIds every partner an event owns goes; with it, only the
     * listed ones (and their other copies), and the other owned partners are reported as keptIds.
     */
    private static void deleteEvents(OutputStream out, String body) throws Exception {
        JSONObject request = null;
        try {
            if (body != null && !body.isEmpty()) request = new JSONObject(body);
        } catch (Exception ignored) {
            // answered as invalid_body below
        }
        if (request == null) {
            sendRequestError(out, "invalid_body", Messages.get("errors.recordings_body_required"));
            return;
        }
        JSONArray idArray = request.optJSONArray("ids");
        if (idArray == null || idArray.length() == 0) {
            sendRequestError(out, "no_ids", Messages.get("errors.recordings_no_filenames"));
            return;
        }
        Set<String> ids = distinctIds(idArray);
        JSONArray partnerArray = request.optJSONArray("partnerIds");
        Set<String> partnerIds = partnerArray != null && partnerArray.length() <= 1000
                ? distinctIds(partnerArray) : null;
        if (ids == null || (request.has("partnerIds") && partnerIds == null)) {
            sendRequestError(out, "invalid_id",
                    Messages.get("errors.invalid_request_with_detail", "ids"));
            return;
        }
        if (ids.size() > 100) {   // the cap counts events, not files
            HttpResponse.sendJson(out, new JSONObject().put("success", false)
                    .put("error", Messages.get("errors.recordings_max_batch_with_count", 100))
                    .put("code", "max_batch").put("max", 100).toString());
            return;
        }
        if (sendIndexUnavailable(out, "delete-events")) return;
        RecordingsIndex idx = RecordingsIndex.getInstance();
        // Adjacent's gate: during a cold boot or a rebuild, a row not indexed yet is not "gone".
        if (!idx.isAvailable() || isWarming(idx.warmupState())) {
            HttpResponse.sendJson(out, new JSONObject().put("success", false)
                    .put("warming", true).put("code", "warming").toString());
            return;
        }
        if (!idx.eventGroupsAvailable()) {
            sendRequestError(out, "events_unsupported",
                    Messages.get("errors.invalid_request_with_detail", "events"));
            return;
        }
        Map<String, File[]> actorThumbs = new HashMap<>();
        JSONObject reply = runDeleteEvents(new ArrayList<>(ids), partnerIds, idx::eventFiles,
                ref -> deleteIndexedFile(ref, actorThumbs));
        JSONArray results = reply.getJSONArray("results");
        for (int i = 0; i < results.length(); i++) {
            if ("unavailable".equals(results.getJSONObject(i).optString("error"))) {
                reply.put("indexUnavailable", !idx.isAvailable());
                break;
            }
        }
        HttpResponse.sendJson(out, reply.toString());
    }

    // batch-delete's request-error style (HTTP 200, success:false), plus a stable code.
    private static void sendRequestError(OutputStream out, String code, String error)
            throws Exception {
        HttpResponse.sendJson(out, new JSONObject().put("success", false).put("error", error)
                .put("code", code).toString());
    }

    // In order and without duplicates; null when an entry is not a row id.
    private static Set<String> distinctIds(JSONArray array) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < array.length(); i++) {
            Object id = array.opt(i);
            if (!(id instanceof String) || !validRecordingId((String) id)) return null;
            out.add((String) id);
        }
        return out;
    }

    /**
     * delete-events, per id in request order. Each event is resolved immediately before its own
     * file is deleted (that delete drops its pairs, and ownership can move during a long
     * request); its partners go only after it. A null resolve means the index could not answer:
     * that event and the rest are left untouched. partnerIds null means every owned partner.
     */
    static JSONObject runDeleteEvents(List<String> ids, Set<String> partnerIds,
                                      Function<String, RecordingsIndex.EventFiles> resolve,
                                      Function<RecordingsIndex.RecordingRef, String> delete)
            throws Exception {
        Set<String> deletedIds = new HashSet<>();
        int deleted = 0, partial = 0, gone = 0, failed = 0;
        boolean unavailable = false;
        JSONArray results = new JSONArray();
        Set<String> selected = new LinkedHashSet<>(ids);
        for (String id : selected) {
            JSONObject result = new JSONObject().put("id", id);
            results.put(result);
            if (deletedIds.contains(id)) {   // went earlier in this request, as a partner
                result.put("status", "deleted");
                deleted++;
                continue;
            }
            RecordingsIndex.EventFiles files = unavailable ? null : resolve.apply(id);
            if (files != null && files.row == null) {   // already gone: a retry is safe
                result.put("status", "gone");
                gone++;
                continue;
            }
            String error = files == null ? "unavailable"
                    : !files.rowAvailable ? "offline" : delete.apply(files.row);
            if (error != null) {   // no partner is touched
                if (files == null) unavailable = true;
                result.put("status", "failed").put("error", error);
                failed++;
                continue;
            }
            deletedIds.add(id);
            // A listed partner takes its other owned copies (same file name) with it.
            Set<String> names = new HashSet<>();
            for (RecordingsIndex.RecordingRef partner : files.partners) {
                if (partnerIds == null || partnerIds.contains(partner.id)) {
                    names.add(partner.filename);
                }
            }
            JSONArray done = new JSONArray().put(id);
            JSONArray notDone = new JSONArray();
            JSONArray kept = new JSONArray();
            for (RecordingsIndex.RecordingRef partner : files.partners) {
                if (!names.contains(partner.filename)) {
                    // A selected row (paired after the list was drawn) is handled by its own entry.
                    if (!selected.contains(partner.id)) kept.put(partner.id);
                } else if (delete.apply(partner) == null) {
                    deletedIds.add(partner.id);
                    done.put(partner.id);
                } else {
                    notDone.put(partner.id);
                }
            }
            deleted++;
            result.put("status", notDone.length() > 0 ? "partial" : "deleted");
            result.put("deletedIds", done);
            if (notDone.length() > 0) {
                partial++;
                result.put("failedIds", notDone);
            }
            if (kept.length() > 0) result.put("keptIds", kept);
        }
        return new JSONObject().put("success", true).put("deleted", deleted)
                .put("partial", partial).put("gone", gone).put("failed", failed)
                .put("results", results);
    }

    /** deleteRecordingById's gate and tail: null when the file went, else delete_failed. */
    private static String deleteIndexedFile(RecordingsIndex.RecordingRef ref, Map<String, File[]> actorThumbs) {
        File file = ref.file();
        if (!indexPathAllowed(file)
                || (RemovableStorageFs.exists(file) && !RemovableStorageFs.isFile(file))) {
            return "delete_failed";
        }
        try { com.overdrive.app.server.timeline.TimelineLedger.noteDeleting(file, "user"); } catch (Throwable ignored) { }
        if (!RemovableStorageFs.delete(file)) return "delete_failed";
        deleteSidecars(file, ref.filename, actorThumbs);   // drops the index row, then its pairs
        return null;
    }

    /**
     * SOTA: Serve event timeline JSON for a recording.
     * Returns the JSON sidecar if it exists, or an empty events array for backward compatibility.
     */
    private static void serveEventTimeline(
            OutputStream out,
            String filename,
            String requestedPath) throws Exception {
        // Security: prevent path traversal
        if (filename.contains("..") || filename.contains("/")) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_invalid_filename"));
            return;
        }
        
        // Replace only the trailing extension. Segmented/custom names may
        // legitimately contain ".mp4" earlier in the stem.
        String jsonFilename = filename.endsWith(".mp4")
            ? filename.substring(0, filename.length() - ".mp4".length()) + ".json"
            : filename + ".json";
        
        // Search for the JSON sidecar in all storage locations
        File videoFile = requestedPath == null
                ? null
                : findRequestedMediaFile(filename, requestedPath, false);
        File exactJson = videoFile == null
                ? null
                : new File(videoFile.getParentFile(), jsonFilename);
        File jsonFile = exactJson != null && RemovableStorageFs.exists(exactJson)
                ? exactJson
                : (requestedPath == null ? findJsonSidecar(jsonFilename) : null);
        
        serveTimelineFile(out, jsonFile);
    }

    private static void serveEventTimelineById(OutputStream out, String recordingId) throws Exception {
        if (!validRecordingId(recordingId)) {
            HttpResponse.sendError(out, 400, Messages.get("errors.recordings_invalid_filename"));
            return;
        }
        RecordingsIndex.RecordingRef ref =
                RecordingsIndex.getInstance().resolveById(recordingId);
        if (ref == null) {
            HttpResponse.sendError(out, 404, Messages.get("errors.recordings_not_found"));
            return;
        }
        // Managed-root gate on the index-resolved anchor: the sidecar path is
        // derived from ref.file()'s parent, so an out-of-root abs_path would
        // read an arbitrary daemon-accessible .json. Empty timeline mirrors
        // the not-found behavior of the file-based route.
        if (!indexPathAllowed(ref.file())) {
            sendEmptyTimeline(out);
            return;
        }
        // Stem from the VALIDATED path's own name, not ref.filename — the DB
        // filename column is unvalidated and separator-bearing values would
        // traverse out of the (validated) parent. getName() cannot contain
        // separators. (Same rule as deleteSidecars.)
        String name = ref.file().getName();
        String stem = name.endsWith(".mp4")
                ? name.substring(0, name.length() - ".mp4".length()) : name;
        File jsonFile = new File(ref.file().getParentFile(), stem + ".json");
        serveTimelineFile(out, jsonFile);
    }

    private static void serveTimelineFile(OutputStream out, File jsonFile) throws Exception {
        if (jsonFile != null && RemovableStorageFs.exists(jsonFile)) {
            try (java.io.BufferedReader reader =
                         new java.io.BufferedReader(new java.io.InputStreamReader(RemovableStorageFs.openInput(jsonFile), java.nio.charset.StandardCharsets.UTF_8))) {
                StringBuilder json = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) json.append(line);
                HttpResponse.sendJson(out, json.toString());
                return;
            } catch (Exception ignored) {
                // Fall through to the backward-compatible empty timeline.
            }
        }
        sendEmptyTimeline(out);
    }
    
    /**
     * Send an empty timeline response (backward compatibility for videos without sidecars).
     */
    private static void sendEmptyTimeline(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        response.put("version", 1);
        response.put("events", new JSONArray());
        response.put("durationMs", 0);
        HttpResponse.sendJson(out, response.toString());
    }
    
    /**
     * Find a JSON sidecar file across all storage locations.
     * Uses StorageManager to get all possible directories without hardcoding paths.
     */
    private static File findJsonSidecar(String jsonFilename) {
        StorageManager sm = StorageManager.getInstance();

        // Legacy sidecars prefer surveillance before regular recordings.
        File file = findInDirectories(sm.getAllSurveillanceDirs(), jsonFilename, false);
        if (file != null) return file;
        file = findInDirectories(sm.getAllRecordingsDirs(), jsonFilename, false);
        if (file != null) return file;
        return findInDirectories(sm.getAllProximityDirs(), jsonFilename, false);
    }
}
