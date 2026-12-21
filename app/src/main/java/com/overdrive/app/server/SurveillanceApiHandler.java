package com.overdrive.app.server;

import com.overdrive.app.byd.assist.D50fDmsOffApplier;
import com.overdrive.app.byd.assist.DiLink5AssistOffGate;
import com.overdrive.app.byd.assist.DiLink5AssistOffGate.Control;
import com.overdrive.app.byd.assist.DiLink5AssistOffProfile;
import com.overdrive.app.byd.assist.ParkedAssistOff;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.config.VehicleModelSelection;
import com.overdrive.app.storage.removable.RemovableStorageFs;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.surveillance.GpuSurveillancePipeline;
import com.overdrive.app.surveillance.SurveillanceConfig;
import com.overdrive.app.surveillance.SurveillanceConfigManager;
import com.overdrive.app.surveillance.SurveillanceEngineGpu;
import com.overdrive.app.surveillance.MotionPipelineV2;
import com.overdrive.app.surveillance.MotionGridGeometry;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Surveillance API Handler - manages surveillance configuration and status.
 * 
 * SOTA: Distance slider (1-5) controls minObjectSize for AI detection range.
 * SOTA: Sensitivity slider (1-5) controls requiredBlocks for motion detection.
 * Block size is LOCKED at 32 - never changes.
 */
public class SurveillanceApiHandler {
    
    private static final String UNIFIED_CONFIG_FILE = com.overdrive.app.util.ScratchRoot.path("overdrive_config.json");

    /** Reject the entire patch if the dialog was opened for a different profile or capability. */
    static Map<String, Object> startupPatch(JSONObject request, String scope, boolean dedicated,
            boolean d50f, EnumSet<Control> parked) {
        String active = dedicated ? "sealion7" : d50f ? "d50f" : "parked";
        if (!active.equals(scope) || request.length() == 0) return null;
        Map<String, Object> values = new LinkedHashMap<>();
        for (Control control : DiLink5AssistOffGate.Control.values()) {
            if (!request.has(control.key())) continue;
            Object value = request.opt(control.key());
            if (!(value instanceof Boolean)) return null;
            String key = control.configKey();
            if (!dedicated && !d50f) {
                if (!parked.contains(control)) return null;
                key = ParkedAssistOff.key(control);
            } else if (!dedicated && control != Control.SLW && control != Control.DMS) {
                return null;
            }
            values.put(key, value);
        }
        Object driving = request.opt(DiLink5AssistOffProfile.JSON_WHILE_DRIVING);
        if (dedicated && driving instanceof Boolean) {
            values.put(DiLink5AssistOffProfile.KEY_WHILE_DRIVING, driving);
        }
        Object dmsMode = request.opt(DiLink5AssistOffProfile.JSON_DMS_MODE);
        if (dedicated && DiLink5AssistOffProfile.isDmsMode(dmsMode)) {
            values.put(DiLink5AssistOffProfile.KEY_DMS_MODE, dmsMode);
        }
        return values.size() == request.length() ? values : null;
    }

    /** Turns Sentry off or decides when it stays off: asks like /disable. Sensitivity saves don't. */
    static boolean mayTurnSentryOff(JSONObject data) {
        // A schedule that is switched off leaves Sentry always on.
        boolean scheduleOff = Boolean.FALSE.equals(data.opt("scheduleEnabled"));
        // Turning the safe-zone skip on, or editing its zones, also stops
        // keep-alive and DiLink 5 Sentry in those zones. Ask the same step-up
        // as switching di5ParkedKeepAlive off.
        boolean safeZoneSkipChange = data.optBoolean("di5ParkedKeepAliveSkipSafeZones", false)
                || data.has("di5ParkedKeepAliveSafeZoneIds");
        return turnsOff(data, "surveillanceEnabled") || turnsOff(data, "di5ParkedKeepAlive")
                || safeZoneSkipChange
                || turnsOff(data, "byd100fParkedSentry")
                || (!scheduleOff && (data.has("scheduleEnabled") || data.has("scheduleRules")))
                || "onOnly".equals(data.optString("operatingMode", ""));
    }

    /** The low-battery cutoff (%) handleConfigPost stores from this body, or -1 when it sets none. */
    static int requestedLowSocCutoff(JSONObject data) {
        if (!data.has("lowSocCutoffPercent")) return -1;
        int pct = data.optInt("lowSocCutoffPercent", 10);
        return Math.max(0, Math.min(30, pct));
    }

    /** A higher cutoff stops Sentry sooner on a low battery (0 = never). */
    static boolean raisesLowSocCutoff(JSONObject data, int currentPercent) {
        int next = requestedLowSocCutoff(data);
        return next >= 0 && next > currentPercent;
    }

    /** The stored cutoff; 0 when unreadable, so any cutoff in the request counts as a raise. */
    private static int currentLowSocCutoff() {
        try {
            JSONObject power = com.overdrive.app.config.UnifiedConfigManager.loadConfig().optJSONObject("power");
            return power != null ? power.optInt("lowSocCutoffPercent", 10) : 10;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** The step-up text a /api/surveillance/config body asks with, or null when it doesn't ask. */
    static String configStepUpKey(JSONObject data, int currentCutoff) {
        if (mayTurnSentryOff(data)) return "stepup.turn_off_sentry";
        return raisesLowSocCutoff(data, currentCutoff) ? "stepup.stop_sentry_sooner" : null;
    }

    private static String configStepUpText(JSONObject data) {
        return configStepUpKey(data, currentLowSocCutoff());
    }

    /** A /api/surveillance/config body that turns Sentry off or makes it stop sooner. */
    static boolean configMayStopSentry(JSONObject data) {
        return configStepUpText(data) != null;
    }

    private static boolean turnsOff(JSONObject data, String key) {
        return data.has(key) && !data.optBoolean(key, false);
    }

    // A body that doesn't parse is refused by handleConfigPost.
    private static JSONObject parseOrEmpty(String body) {
        try {
            return new JSONObject(body);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * Handle surveillance API requests.
     * @return true if handled
     */
    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        // Strip query parameters for path matching
        String cleanPath = path.contains("?") ? path.substring(0, path.indexOf("?")) : path;
        
        if (cleanPath.equals("/api/surveillance/config") && method.equals("GET")) {
            sendConfig(out);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/config") && method.equals("POST")) {
            String ask = configStepUpText(parseOrEmpty(body));
            if (ask != null && !StepUpGate.requireBundle("config", Messages.get(ask), out)) return true;
            handleConfigPost(out, body);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/impact/status") && method.equals("POST")) {
            try {
                JSONObject report = new JSONObject(body == null ? "{}" : body);
                com.overdrive.app.surveillance.impact.ParkedImpactController.onSensorStatus(
                        report.optString("state", ""), report.optLong("samples", 0L),
                        report.optString("sensor", ""), report.optString("path", ""),
                        report.optDouble("rateHz", 0.0));
            } catch (Exception e) {
                HttpResponse.sendJsonError(out, "Invalid JSON");
                return true;
            }
            HttpResponse.sendJsonSuccess(out);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/impact/status") && method.equals("GET")) {
            JSONObject result = new JSONObject();
            result.put("success", true);
            result.put("status", com.overdrive.app.surveillance.impact.ParkedImpactController.getSensorStatus());
            HttpResponse.sendJson(out, result.toString());
            return true;
        }
        // POST /api/surveillance/impact — one confirmed hit from the app-side impact watch.
        if (cleanPath.equals("/api/surveillance/impact") && method.equals("POST")) {
            double peak = Double.NaN;
            try {
                peak = new JSONObject(body == null ? "{}" : body).optDouble("peak", Double.NaN);
            } catch (Exception ignored) {}
            JSONObject resp = new JSONObject();
            if (Double.isNaN(peak) || peak <= 0 || peak > 200) {
                resp.put("success", false);
                resp.put("error", "peak must be a positive number of m/s²");
            } else {
                resp.put("success", true);
                resp.put("accepted", com.overdrive.app.surveillance.impact.ParkedImpactController.onImpact(peak));
            }
            HttpResponse.sendJson(out, resp.toString());
            return true;
        }
        if (cleanPath.equals("/api/surveillance/status")) {
            sendStatus(out);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/enable")) {
            handleEnable(out);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/disable")) {
            if (!StepUpGate.requireBundle("config", Messages.get("stepup.turn_off_sentry"), out)) return true;
            handleDisable(out);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/heatmap")) {
            sendHeatmap(out);
            return true;
        }
        if (cleanPath.startsWith("/api/surveillance/snapshot/")) {
            try {
                int quadrant = Integer.parseInt(cleanPath.substring("/api/surveillance/snapshot/".length()));
                sendQuadrantSnapshot(out, quadrant);
            } catch (NumberFormatException e) {
                HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_invalid_quadrant_id"));
            }
            return true;
        }
        if (cleanPath.equals("/api/surveillance/filterlog")) {
            sendFilterLog(out);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/camera-preview")) {
            sendCameraPreview(path, out);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/prepare-restart") && method.equals("POST")) {
            // Keeps Sentry off until a restart; its callers (updater, app, Telegram bot) are local.
            if (!StepUpGate.loopbackOnly(out)) return true;
            handlePrepareRestart(out, body);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/abort-restart") && method.equals("POST")) {
            // Companion to prepare-restart: if the dialog's SIGKILL fails
            // and the daemon survives, this lets the client unstick the
            // camera-start and preview latches without needing a manual
            // daemon restart.
            // Nothing to resume on the trip side: prepare-restart only
            // flushed telemetry and left the trip open and sampling.
            CameraDaemon.abortCameraRestartPreparation();
            shutdownInProgress = false;
            CameraDaemon.log("abort-restart: shutdown latch cleared");
            HttpResponse.sendJsonSuccess(out);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/screen-deterrent/image") && method.equals("POST")) {
            handleScreenDeterrentImageUpload(out, body);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/screen-deterrent/image") && method.equals("GET")) {
            handleScreenDeterrentImageGet(out);
            return true;
        }
        if (cleanPath.equals("/api/surveillance/screen-deterrent/test") && method.equals("POST")) {
            try {
                String error = com.overdrive.app.surveillance.ScreenDeterrent
                        .getInstance().previewNow();
                if (error == null) HttpResponse.sendJsonSuccess(out);
                else HttpResponse.sendJsonError(out, error);
            } catch (Exception e) {
                HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_deterrent_trigger_failed_with_detail", String.valueOf(e.getMessage())));
            }
            return true;
        }
        return false;
    }

    /**
     * Only files inside this directory + with this filename prefix can be
     * served or deleted by the deterrent endpoints. Without this lock, an
     * attacker who could touch UCM (world-writable JSON) could redirect
     * screenDeterrentImagePath at /etc/* and have the web server stream or
     * delete arbitrary readable files.
     */
    private static final String SCREEN_DETERRENT_DIR =
            com.overdrive.app.surveillance.ScreenDeterrentAsset.DIRECTORY;
    private static final String SCREEN_DETERRENT_PREFIX =
            com.overdrive.app.surveillance.ScreenDeterrentAsset.PREFIX;
    private static final int SCREEN_DETERRENT_MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    // 10 MB base64-encodes below HttpServer's 16 MB generic request cap.
    private static final int SCREEN_DETERRENT_MAX_VIDEO_BYTES = 10 * 1024 * 1024;
    private static final long SCREEN_DETERRENT_MAX_VIDEO_MS = 10_500L;
    private static final int SCREEN_DETERRENT_MAX_VIDEO_DIM = 1920;
    private static final int SCREEN_DETERRENT_MAX_VIDEO_MINOR_DIM = 1080;
    // 1080-line H.264/HEVC commonly stores 1088 coded rows plus a crop.
    private static final int SCREEN_DETERRENT_MAX_VIDEO_CODED_MINOR_DIM = 1088;
    private static final int SCREEN_DETERRENT_MAX_GIF_DIM = 4096;
    private static final long SCREEN_DETERRENT_MAX_GIF_PIXELS = 1920L * 1920L;
    private static final Object SCREEN_DETERRENT_ASSET_LOCK = new Object();

    // ponytail: one worker bounds a wedged MediaExtractor JNI call; restart the
    // daemon if that worker hangs rather than leaking one thread per upload.
    private static final java.util.concurrent.ThreadPoolExecutor
            SCREEN_DETERRENT_VIDEO_VALIDATOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(1),
                    r -> {
                        Thread t = new Thread(r, "DeterrentVideoValidate");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    /** Returns the normalized on-disk extension from magic bytes only. */
    static String deterrentAssetExtension(byte[] data) {
        if (com.overdrive.app.surveillance.ScreenDeterrentVideo.isMp4(data)) {
            return "mp4";
        }
        if (data == null) return null;
        if (data.length >= 8
                && (data[0] & 0xff) == 0x89
                && data[1] == 'P' && data[2] == 'N' && data[3] == 'G'
                && data[4] == 13 && data[5] == 10
                && data[6] == 26 && data[7] == 10) {
            return "png";
        }
        if (data.length >= 3
                && (data[0] & 0xff) == 0xff
                && (data[1] & 0xff) == 0xd8
                && (data[2] & 0xff) == 0xff) {
            return "jpg";
        }
        if (data.length >= 6
                && data[0] == 'G' && data[1] == 'I' && data[2] == 'F'
                && data[3] == '8'
                && (data[4] == '7' || data[4] == '9')
                && data[5] == 'a') {
            return "gif";
        }
        if (data.length >= 12
                && data[0] == 'R' && data[1] == 'I'
                && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E'
                && data[10] == 'B' && data[11] == 'P') {
            return "webp";
        }
        return null;
    }

    private static boolean isAllowedDeterrentPath(String path) {
        return com.overdrive.app.surveillance.ScreenDeterrentAsset
                .isAllowedPath(path);
    }

    private static void handleScreenDeterrentImageGet(OutputStream out) throws Exception {
        java.io.FileInputStream input;
        long length;
        String contentType;
        synchronized (SCREEN_DETERRENT_ASSET_LOCK) {
            String path = com.overdrive.app.config.UnifiedConfigManager.getSurveillance()
                    .optString("screenDeterrentImagePath", "");
            if (path.isEmpty()) {
                HttpResponse.sendError(out, 404, "No deterrent asset set");
                return;
            }
            if (!isAllowedDeterrentPath(path)) {
                HttpResponse.sendError(out, 403, "Forbidden");
                return;
            }
            java.io.File file = new java.io.File(path).getCanonicalFile();
            if (!RemovableStorageFs.isFile(file) || RemovableStorageFs.length(file) == 0) {
                HttpResponse.sendError(out, 404, "Deterrent asset missing");
                return;
            }

            String lower = file.getName().toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(".gif")) contentType = "image/gif";
            else if (lower.endsWith(".mp4")) contentType = "video/mp4";
            else if (lower.endsWith(".webp")) contentType = "image/webp";
            else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) contentType = "image/jpeg";
            else contentType = "image/png";
            try {
                input = RemovableStorageFs.openInput(file);
                length = RemovableStorageFs.length(file);
            } catch (java.io.IOException missing) {
                HttpResponse.sendError(out, 404, "Deterrent asset missing");
                return;
            }
        }

        String headers = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Connection: close\r\n\r\n";
        try (java.io.FileInputStream stream = input) {
            out.write(headers.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                out.write(buffer, 0, count);
            }
        }
        out.flush();
    }

    /**
     * Accept a base64-encoded image / GIF / MP4 for the screen deterrent. JSON body:
     *   { "filename": "warning.gif", "dataBase64": "<base64>" }
     *
     * Persists below /data/local/tmp/.overdrive/screen_deterrent_asset.*
     * world-readable so the daemon UID 2000 can decode it. Updates
     * surveillance.screenDeterrentImagePath in unified config on success.
     */
    private static void handleScreenDeterrentImageUpload(OutputStream out, String body) throws Exception {
        if (body == null || body.isEmpty()) {
            HttpResponse.sendJsonError(out, "Empty request body");
            return;
        }

        JSONObject req;
        try {
            req = new JSONObject(body);
        } catch (Exception e) {
            HttpResponse.sendJsonError(out, "Invalid JSON");
            return;
        }

        String dataB64 = req.optString("dataBase64", "");
        if (dataB64.isEmpty()) {
            HttpResponse.sendJsonError(out, "Missing dataBase64");
            return;
        }

        // Strip optional "data:image/png;base64," prefix the browser may include.
        int comma = dataB64.indexOf(',');
        if (dataB64.startsWith("data:") && comma > 0) {
            dataB64 = dataB64.substring(comma + 1);
        }

        byte[] data;
        try {
            data = android.util.Base64.decode(dataB64, android.util.Base64.DEFAULT);
        } catch (Exception e) {
            HttpResponse.sendJsonError(out, "Invalid base64");
            return;
        }

        // Reject 0-byte uploads — they'd pass the path-restriction checks
        // later but produce a "current asset" preview that's broken.
        if (data.length == 0) {
            HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_deterrent_empty_file"));
            return;
        }
        String ext = deterrentAssetExtension(data);
        if (ext == null) {
            HttpResponse.sendJsonError(out,
                    Messages.get("errors.surveillance_deterrent_unsupported_file"));
            return;
        }
        boolean isVideo = "mp4".equals(ext);
        int maxBytes = isVideo
                ? SCREEN_DETERRENT_MAX_VIDEO_BYTES
                : SCREEN_DETERRENT_MAX_IMAGE_BYTES;
        if (data.length > maxBytes) {
            HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_deterrent_file_too_large", String.valueOf(maxBytes / (1024 * 1024))));
            return;
        }

        persistScreenDeterrentAsset(out, data, ext, isVideo);
    }

    private static void persistScreenDeterrentAsset(
            OutputStream out, byte[] data, String ext, boolean isVideo) throws Exception {
        synchronized (SCREEN_DETERRENT_ASSET_LOCK) {
            java.io.File dir = new java.io.File(SCREEN_DETERRENT_DIR);
            if (!RemovableStorageFs.isDirectory(dir) && !RemovableStorageFs.mkdirs(dir)) {
                HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_deterrent_dir_failed"));
                return;
            }
            try {
                RemovableStorageFs.setReadable(dir, true, false);
                RemovableStorageFs.setExecutable(dir, true, false);
            } catch (Exception ignored) {}

            java.io.File tmpFile = null;
            java.io.File outFile = null;
            boolean configCommitted = false;
            try {
                // Unique staging and final names prevent concurrent requests,
                // crashed uploads, and same-extension replacement from sharing
                // an inode. The configured old asset remains untouched until
                // the new file is durable and UCM accepts the new path.
                tmpFile = java.io.File.createTempFile(
                        SCREEN_DETERRENT_PREFIX + "upload.", ".tmp", dir);
                try (java.io.FileOutputStream fos =
                             RemovableStorageFs.openOutput(tmpFile, false)) {
                    fos.write(data);
                    fos.getFD().sync();
                }
                try { RemovableStorageFs.setReadable(tmpFile, true, false); } catch (Exception ignored) {}

                String reject = isVideo
                        ? validateDeterrentVideo(tmpFile)
                        : validateDeterrentImage(tmpFile, "gif".equals(ext));
                if (reject != null) {
                    HttpResponse.sendJsonError(out, reject);
                    return;
                }

                outFile = new java.io.File(
                        dir,
                        SCREEN_DETERRENT_PREFIX
                                + java.util.UUID.randomUUID() + "." + ext);
                try {
                    java.nio.file.Files.move(
                            tmpFile.toPath(), outFile.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                    java.nio.file.Files.move(
                            tmpFile.toPath(), outFile.toPath());
                }
                tmpFile = null;
                try { RemovableStorageFs.setReadable(outFile, true, false); } catch (Exception ignored) {}

                boolean persisted =
                        com.overdrive.app.config.UnifiedConfigManager.updateValues(
                                "surveillance",
                                java.util.Collections.singletonMap(
                                        "screenDeterrentImagePath",
                                        outFile.getAbsolutePath()));
                if (!persisted) {
                    try { RemovableStorageFs.delete(outFile); } catch (Exception ignored) {}
                    HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_deterrent_save_failed"));
                    return;
                }
                configCommitted = true;

                deleteDeterrentAssetsExcept(dir, outFile);
                CameraDaemon.log("Screen deterrent asset uploaded: "
                        + outFile.getAbsolutePath() + " (" + data.length + " bytes)");

                JSONObject resp = new JSONObject();
                resp.put("success", true);
                resp.put("path", outFile.getAbsolutePath());
                resp.put("size", data.length);
                resp.put("assetType", isVideo ? "video" : "image");
                HttpResponse.sendJson(out, resp.toString());
            } catch (Throwable t) {
                if (!configCommitted && outFile != null) {
                    try { RemovableStorageFs.delete(outFile); } catch (Exception ignored) {}
                }
                if (configCommitted) {
                    CameraDaemon.log("Screen deterrent asset committed but response failed: "
                            + t.getMessage());
                } else {
                    HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_deterrent_write_failed_with_detail", String.valueOf(t.getMessage())));
                }
            } finally {
                if (tmpFile != null) {
                    try { RemovableStorageFs.delete(tmpFile); } catch (Exception ignored) {}
                }
            }
        }
    }

    private static void deleteDeterrentAssetsExcept(
            java.io.File dir, java.io.File keep) {
        java.io.File[] files = RemovableStorageFs.listFiles(dir);
        if (files == null) return;
        String keepPath = keep == null ? "" : keep.getAbsolutePath();
        for (java.io.File file : files) {
            String name = file.getName();
            if (!name.startsWith(SCREEN_DETERRENT_PREFIX)
                    || file.getAbsolutePath().equals(keepPath)) {
                continue;
            }
            boolean staging = name.endsWith(".tmp");
            if (!staging && !isAllowedDeterrentPath(file.getAbsolutePath())) continue;
            try { RemovableStorageFs.delete(file); } catch (Exception ignored) {}
        }
    }

    private static String validateDeterrentVideo(java.io.File file) {
        if (SCREEN_DETERRENT_VIDEO_VALIDATOR.getActiveCount() > 0
                || !SCREEN_DETERRENT_VIDEO_VALIDATOR.getQueue().isEmpty()) {
            return Messages.get("errors.surveillance_deterrent_video_busy");
        }

        java.util.concurrent.FutureTask<String> task =
                new java.util.concurrent.FutureTask<>(
                        () -> validateDeterrentVideoNow(file));
        try {
            SCREEN_DETERRENT_VIDEO_VALIDATOR.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            return Messages.get("errors.surveillance_deterrent_video_busy");
        }

        try {
            return task.get(8, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            task.cancel(true);
            SCREEN_DETERRENT_VIDEO_VALIDATOR.remove(task);
            CameraDaemon.log("Deterrent video validation timed out — rejecting "
                    + file.getName());
            return Messages.get("errors.surveillance_deterrent_video_timeout");
        } catch (InterruptedException interrupted) {
            task.cancel(true);
            SCREEN_DETERRENT_VIDEO_VALIDATOR.remove(task);
            Thread.currentThread().interrupt();
            return Messages.get("errors.surveillance_deterrent_video_interrupted");
        } catch (java.util.concurrent.ExecutionException failed) {
            return Messages.get("errors.surveillance_deterrent_video_invalid");
        }
    }

    private static String validateDeterrentImage(
            java.io.File file, boolean animatedGif) {
        try {
            android.graphics.BitmapFactory.Options bounds =
                    new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(
                    file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return Messages.get("errors.surveillance_deterrent_image_decode");
            }
            if (animatedGif
                    && (bounds.outWidth > SCREEN_DETERRENT_MAX_GIF_DIM
                        || bounds.outHeight > SCREEN_DETERRENT_MAX_GIF_DIM
                        || (long) bounds.outWidth * bounds.outHeight
                            > SCREEN_DETERRENT_MAX_GIF_PIXELS)) {
                return Messages.get("errors.surveillance_deterrent_gif_too_large");
            }
            return null;
        } catch (Throwable invalid) {
            return Messages.get("errors.surveillance_deterrent_image_decode");
        }
    }

    private static String validateDeterrentVideoNow(java.io.File file) {
        if (!com.overdrive.app.surveillance.ScreenDeterrentVideo
                .isMp4File(file.getAbsolutePath())) {
            return Messages.get("errors.surveillance_deterrent_not_mp4");
        }
        com.overdrive.app.surveillance.ScreenDeterrentVideo.Probe probe =
                com.overdrive.app.surveillance.ScreenDeterrentVideo.probe(
                        file.getAbsolutePath());
        if (probe == null) return Messages.get("errors.surveillance_deterrent_no_video_track");
        if (probe.durationUs <= 0) return Messages.get("errors.surveillance_deterrent_no_duration");

        long durationMs = probe.durationUs / 1000L;
        if (durationMs > SCREEN_DETERRENT_MAX_VIDEO_MS) {
            return Messages.get("errors.surveillance_deterrent_video_too_long", String.valueOf(durationMs / 1000L));
        }
        if (probe.width <= 0 || probe.height <= 0
                || probe.visibleWidth <= 0 || probe.visibleHeight <= 0) {
            return Messages.get("errors.surveillance_deterrent_no_resolution");
        }
        int codedMajor = Math.max(probe.width, probe.height);
        int codedMinor = Math.min(probe.width, probe.height);
        int visibleMajor = Math.max(probe.visibleWidth, probe.visibleHeight);
        int visibleMinor = Math.min(probe.visibleWidth, probe.visibleHeight);
        if (codedMajor > SCREEN_DETERRENT_MAX_VIDEO_DIM
                || codedMinor > SCREEN_DETERRENT_MAX_VIDEO_CODED_MINOR_DIM
                || visibleMajor > SCREEN_DETERRENT_MAX_VIDEO_DIM
                || visibleMinor > SCREEN_DETERRENT_MAX_VIDEO_MINOR_DIM) {
            return Messages.get("errors.surveillance_deterrent_video_too_large", String.valueOf(probe.width), String.valueOf(probe.height));
        }
        if (com.overdrive.app.surveillance.ScreenDeterrentVideo
                .decoderForFormat(probe.format) == null) {
            return Messages.get("errors.surveillance_deterrent_codec_unsupported", String.valueOf(probe.mime));
        }
        return null;
    }
    
    private static void sendConfig(OutputStream out) throws Exception {
        GpuSurveillancePipeline gpuPipeline = CameraDaemon.getGpuPipeline();
        
        JSONObject response = new JSONObject();
        response.put("success", true);
        
        JSONObject config = new JSONObject();
        config.put("roiGridVersion", MotionGridGeometry.NATIVE_ABI_VERSION);
        config.put("motionGrid", motionGridJson(MotionGridGeometry.GRID_ROWS));
        for (int q = 0; q < 4; q++) {
            config.put("roiGridVersion_Q" + q, 1);
        }
        
        SurveillanceConfig sentryConfig = null;
        SurveillanceEngineGpu sentry = null;
        
        if (gpuPipeline != null && gpuPipeline.getSentry() != null) {
            sentry = gpuPipeline.getSentry();
            sentryConfig = sentry.getConfig();
        }
        
        if (sentryConfig == null) {
            try {
                SurveillanceConfigManager configManager = new SurveillanceConfigManager();
                if (configManager.configExists()) {
                    sentryConfig = configManager.loadConfig();
                }
            } catch (Exception e) {
                CameraDaemon.log("Failed to load config: " + e.getMessage());
            }
        }
        
        // Read persisted preference (not runtime state) for the UI toggle
        config.put("enabled", com.overdrive.app.config.UnifiedConfigManager.isSurveillanceEnabled());
        
        if (sentryConfig != null) {
            config.put("sadThreshold", sentry != null ? sentry.getSadThreshold() : 0.05f);
            config.put("preRecordSeconds", sentryConfig.getPreRecordSeconds());
            config.put("postRecordSeconds", sentryConfig.getPostRecordSeconds());
            // The fallback uses the full-height 80-cell per-quadrant grid;
            // legacy 70-cell roiBlocks_Q* arrays are explicitly migrated.
            config.put("totalBlocks", sentry != null ? sentry.getTotalBlocks()
                    : com.overdrive.app.surveillance.MotionPipelineV2.TOTAL_BLOCKS);
            config.put("flashImmunity", sentryConfig.getFlashImmunity());
            config.put("aiEnabled", true);
            config.put("aiConfidence", sentryConfig.getAiConfidence());
            config.put("minObjectSize", sentryConfig.getMinObjectSize());
            config.put("detectPerson", sentryConfig.isDetectPerson());
            config.put("detectCar", sentryConfig.isDetectCar());
            config.put("detectBike", sentryConfig.isDetectBike());
            config.put("detectAnimal", sentryConfig.isDetectAnimal());

            // SOTA: Distance preset and block settings
            config.put("distancePreset", sentryConfig.getDistancePreset().name());
            config.put("blockSize", sentryConfig.getBlockSize());
            config.put("maxDistanceM", sentryConfig.getMaxDistanceM());
            config.put("nightMode", sentryConfig.isNightMode());
            config.put("shadowThreshold", sentryConfig.getShadowThreshold());
            config.put("densityThreshold", sentryConfig.getDensityThreshold());
            config.put("alarmBlockThreshold", sentryConfig.getAlarmBlockThreshold());
            
            config.put("sensitivity", SurveillanceConfigSliders.sensitivityLevel(sentryConfig.getRequiredBlocks()));
            config.put("distance", SurveillanceConfigSliders.distanceLevel(sentryConfig.getMinObjectSize()));
        } else {
            config.put("sadThreshold", 0.05f);
            config.put("sensitivity", 3);  // Default slider value
            config.put("distance", 3);     // Default slider value
            config.put("totalBlocks",
                    com.overdrive.app.surveillance.MotionPipelineV2.TOTAL_BLOCKS);
            config.put("flashImmunity", 2);
            config.put("aiEnabled", true);
            config.put("aiConfidence", 0.4f);
            config.put("minObjectSize", 0.12f);
            config.put("detectPerson", true);
            config.put("detectCar", true);
            config.put("detectBike", true);
            config.put("detectAnimal", false);
            config.put("preRecordSeconds", 5);
            config.put("postRecordSeconds", 10);
        }
        
        // Load recording settings from unified config. The new tier
        // (recordingQuality: ECONOMY/STANDARD/HIGH/PREMIUM/MAX) replaces
        // the legacy recordingBitrate string. Surveillance UI consumes
        // recordingQuality; recordingBitrate is no longer surfaced.
        try {
            JSONObject recording = com.overdrive.app.config.UnifiedConfigManager.getRecording();
            config.put("recordingQuality", recording.optString("recordingQuality",
                recording.optString("quality", "STANDARD")));
            config.put("recordingCodec", recording.optString("codec", "H264"));
        } catch (Exception e) {
            config.put("recordingQuality", "STANDARD");
            config.put("recordingCodec", "H264");
        }
        
        try {
            java.io.File unifiedFile = new java.io.File(UNIFIED_CONFIG_FILE);
            config.put("lastModified", RemovableStorageFs.exists(unifiedFile) ? RemovableStorageFs.lastModified(unifiedFile) : System.currentTimeMillis());
        } catch (Exception e) {
            config.put("lastModified", System.currentTimeMillis());
        }
        
        // SOTA: Safe Location status
        com.overdrive.app.surveillance.SafeLocationManager safeMgr =
            com.overdrive.app.surveillance.SafeLocationManager.getInstance();
        config.put("safeZoneSuppressed", CameraDaemon.isSafeZoneSuppressed());
        config.put("inSafeZone", safeMgr.isInSafeZone());
        config.put("safeZoneName", safeMgr.getCurrentZoneName());
        
        // SOTA: Deterrent action setting. forceReload because the daemon
        // process (byd_cam_daemon) writes screenDeterrentImagePath via the
        // upload endpoint; without forceReload the in-memory UCM cache here
        // can be stale until the next file mtime tick is observed.
        // Single forceReload — read every section we need off the SAME fresh
        // snapshot. (Calling forceReload again below for "power" would re-parse
        // the file and leave survConfig pointing at the earlier snapshot.)
        JSONObject ucmRoot = com.overdrive.app.config.UnifiedConfigManager.forceReload();
        JSONObject survConfig = ucmRoot.optJSONObject("surveillance");
        if (survConfig == null) survConfig = new JSONObject();
        config.put("deterrentAction", survConfig.optString("deterrentAction", "silent"));
        config.put("deterrentCooldownSeconds", survConfig.optInt("deterrentCooldownSeconds", 60));
        config.put("deterrentTrigger", survConfig.optString("deterrentTrigger", "any"));
        config.put("deterrentZone", survConfig.optString("deterrentZone", "follow"));
        config.put("deterrentScheduleEnabled", survConfig.optBoolean("deterrentScheduleEnabled", false));
        config.put("deterrentScheduleStartMin", survConfig.optInt("deterrentScheduleStartMin", 1200));
        config.put("deterrentScheduleEndMin", survConfig.optInt("deterrentScheduleEndMin", 360));
        config.put("impactDetection", survConfig.optBoolean("impactDetection", false));
        config.put("impactSensitivity", survConfig.optString("impactSensitivity", "medium"));
        config.put("impactDeterrentAction", survConfig.optString("impactDeterrentAction", "silent"));
        config.put("screenDeterrentEnabled", survConfig.optBoolean("screenDeterrentEnabled", false));
        config.put("screenDeterrentDurationSeconds", survConfig.optInt("screenDeterrentDurationSeconds", 8));
        config.put("screenDeterrentTrigger", survConfig.optString("screenDeterrentTrigger", "any"));
        config.put("screenDeterrentZone", survConfig.optString("screenDeterrentZone", "follow"));
        config.put("screenDeterrentMaxSessionSeconds", survConfig.optInt("screenDeterrentMaxSessionSeconds", 0));
        config.put("screenDeterrentCooldownSeconds", survConfig.optInt("screenDeterrentCooldownSeconds", 0));
        config.put("screenDeterrentMessage", survConfig.optString("screenDeterrentMessage", ""));
        // ACC-OFF mode: "smart" (motion + YOLO) | "continuous" (plain rolling).
        // Branched at SurveillanceEngineGpu.enable(). Default smart.
        config.put("accOffMode", survConfig.optString("accOffMode", "smart"));
        // Arm mode: "lock" (arm on door-lock, disarm on unlock, 60s fallback when
        // lock state unreadable) | "power" (arm immediately on ACC-off, disarm on
        // ACC-on). Branched in CameraDaemon's ACC-off dispatch. Default lock.
        config.put("armMode", survConfig.optString("armMode", "lock"));
        // Operating mode: "onAndOff" (full behaviour incl. post-OFF keep-awake +
        // surveillance) | "onOnly" (let the head unit sleep after the car is off;
        // only-while-ON features run). Default onAndOff. Read by every post-OFF gate.
        config.put("operatingMode", survConfig.optString("operatingMode", "onAndOff"));
        // True once the user has EXPLICITLY set the operating mode (onboarding or
        // Settings). Lets the onboarding daemon-ready flush distinguish an untouched
        // default from a deliberate choice, so a stale pending value never clobbers a
        // later Settings change. Default false = never set by a user yet.
        config.put("operatingModeSetByUser", survConfig.optBoolean("operatingModeSetByUser", false));
        // Parked keep-awake preference. Legacy platforms control the USB/data
        // power path; DiLink 5 can only request Android CPU/network wakefulness.
        config.put("keepUsbPowerOnAccOff", survConfig.optBoolean("keepUsbPowerOnAccOff", true));
        if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
            config.put("keepUsbPowerControl", "android_wake_only");
        }
        // Parked cellular keep-alive. Default FALSE (opt-in) — see the daemon's
        // keep-alive loop; only needed where the data module sleeps after ACC OFF.
        config.put("mobileDataKeepAlive", survConfig.optBoolean("mobileDataKeepAlive", false));
        config.put("bluetoothKeepAlive", com.overdrive.app.config.UnifiedConfigManager
                .isBluetoothKeepAliveEnabled());
        // Experimental DiLink 5 cloud heartbeat. Keep capability/readiness
        // separate so the UI can hide it on other generations and explain why
        // it is disabled when a BYD account has not been verified.
        boolean di5CloudKeepAlivePollerEnabled =
                com.overdrive.app.config.UnifiedConfigManager
                        .isDi5CloudKeepAlivePollerEnabled();
        boolean di5CloudKeepAliveConfigured =
                survConfig.optBoolean("di5CloudKeepAlive", false);
        boolean di5CloudKeepAliveSupported =
                di5CloudKeepAlivePollerEnabled
                        && com.overdrive.app.camera.dilink5.DiLink5Platform
                                .isSelected();
        com.overdrive.app.byd.cloud.BydCloudConfig bydCloudConfig =
                com.overdrive.app.byd.cloud.BydCloudConfig.fromUnifiedConfig();
        config.put("di5CloudKeepAlive",
                di5CloudKeepAlivePollerEnabled
                        && di5CloudKeepAliveConfigured);
        config.put("di5CloudKeepAliveConfigured",
                di5CloudKeepAliveConfigured);
        config.put("di5CloudKeepAlivePollerEnabled",
                di5CloudKeepAlivePollerEnabled);
        config.put("di5CloudKeepAliveSupported",
                di5CloudKeepAliveSupported);
        config.put("di5CloudKeepAliveCloudReady",
                bydCloudConfig.isVerified());
        // DiLink 5 parked keep-alive (Experimental). Only the master switch is
        // surfaced; the lever keys (MCU hold, camera heartbeat, AP hold, cutoff)
        // are config-only diagnostics and deliberately never reach the UI.
        // Deliberately NO capability flag: DiLink 5 head units exist with and
        // without the QCarCam camera stack, so the row must not follow the
        // camera-mode selection (unlike di5CloudKeepAlive above). The toggle is
        // the user's own platform declaration.
        config.put("di5ParkedKeepAlive",
                survConfig.optBoolean("di5ParkedKeepAlive", false));
        com.overdrive.app.power.Di5ParkedKeepAliveSettings di5KeepAliveSettings =
                com.overdrive.app.power.Di5ParkedKeepAliveSettings
                        .fromSurveillance(survConfig, false);
        config.put("di5ParkedKeepAliveSkipSafeZones",
                di5KeepAliveSettings.skipSafeZonesInConfig);
        config.put("di5ParkedKeepAliveSafeZoneIds",
                di5KeepAliveSettings.safeZoneIdsJson());
        // BYD100F (#1911): parked Surveillance opens the camera only with this experimental
        // opt-in (default off). The row is shown only where the gate applies.
        config.put("byd100fParkedSentrySupported",
                com.overdrive.app.camera.DiLink100Platform.isByd100f());
        config.put("byd100fParkedSentry", survConfig.optBoolean(
                com.overdrive.app.camera.Byd100fParkedSentryGate.KEY_OPT_IN, false));
        // Shared rows use separate preferences for parked-only startup requests.
        org.json.JSONObject vehicleConfig =
                com.overdrive.app.config.UnifiedConfigManager.getVehicle();
        org.json.JSONObject assistOffJson = com.overdrive.app.byd.assist.DiLink5AssistOffProfile
                .fromVehicle(vehicleConfig).toJson();
        assistOffJson.put(com.overdrive.app.byd.assist.DiLink5AssistOffProfile.JSON_WHILE_DRIVING,
                com.overdrive.app.byd.assist.DiLink5AssistOffProfile
                        .whileDrivingFromVehicle(vehicleConfig));
        assistOffJson.put(DiLink5AssistOffProfile.JSON_DMS_MODE,
                DiLink5AssistOffProfile.dmsModeFromVehicle(vehicleConfig));
        boolean di5 = DiLink5Platform.isSelected();
        String model = vehicleConfig.optString("modelId");
        String source = vehicleConfig.optString("modelSource");
        config.put("assistOffAvailable", DiLink5AssistOffGate.modelConfirmedForProfile(di5, model, source));
        config.put("assistOffDmsAvailable", D50fDmsOffApplier.available());
        config.put("assistOffConfirmModel", di5 && !D50fDmsOffApplier.available()
                && !VehicleModelSelection.SOURCE_USER.equals(VehicleModelSelection.normalizeSource(source, model)));
        JSONObject parkedControls = new JSONObject();
        for (Control control : ParkedAssistOff.supported(vehicleConfig)) {
            parkedControls.put(control.key(), true);
        }
        // Keep the selected parked preferences visible even if the SDK is temporarily unavailable.
        if (!config.optBoolean("assistOffAvailable") && !config.optBoolean("assistOffDmsAvailable")) {
            for (Control control : new Control[]{Control.SLW, Control.LDA, Control.CPD}) {
                assistOffJson.put(control.key(), Boolean.TRUE.equals(vehicleConfig.opt(ParkedAssistOff.key(control))));
            }
        }
        config.put("assistOffParked", parkedControls);
        config.put("assistOffSlwOnly", parkedControls.length() == 1 && parkedControls.has("slw"));
        config.put("assistOff", assistOffJson);
        // HV-battery SoC surveillance cutoff (%). Lives in the "power" section
        // (the key SocCutoffMonitor reads), NOT "surveillance" — surface it on
        // the surveillance config so the General-tab slider can hydrate. 0=Off.
        // Default 10 matches SocCutoffMonitor.DEFAULT_CUTOFF_PERCENT.
        org.json.JSONObject powerConfig = ucmRoot.optJSONObject("power");
        config.put("lowSocCutoffPercent",
                powerConfig != null ? powerConfig.optInt("lowSocCutoffPercent", 10) : 10);
        // Verify the file actually exists before claiming hasImage=true.
        // Without this check, a stale UCM pointer (file deleted out-of-band)
        // makes the UI show a broken preview spinner forever.
        String imgPath = survConfig.optString("screenDeterrentImagePath", "");
        boolean hasImage = false;
        if (isAllowedDeterrentPath(imgPath)) {
            try {
                java.io.File f = new java.io.File(imgPath).getCanonicalFile();
                hasImage = RemovableStorageFs.isFile(f) && RemovableStorageFs.length(f) > 0;
                if (hasImage) imgPath = f.getAbsolutePath();
            } catch (Exception ignored) {}
        }
        if (!hasImage) imgPath = "";
        config.put("screenDeterrentImagePath", imgPath);
        config.put("screenDeterrentHasImage", hasImage);
        config.put("screenDeterrentAssetType",
                hasImage && imgPath.toLowerCase(java.util.Locale.ROOT).endsWith(".mp4")
                        ? "video" : (hasImage ? "image" : ""));
        
        // SOTA: BYD Cloud connection status
        JSONObject bydCloud = com.overdrive.app.config.UnifiedConfigManager.getBydCloud();
        config.put("bydCloudEnabled", bydCloud.optBoolean("enabled", false));
        config.put("bydCloudUsername", bydCloud.optString("username", ""));
        config.put("bydCloudVin", bydCloud.optString("vin", ""));
        
        // V2 Pipeline settings
        if (sentryConfig != null) {
            config.put("environmentPreset", sentryConfig.getEnvironmentPreset());
            config.put("sensitivityLevel", sentryConfig.getSensitivityLevel());
            config.put("detectionZone", sentryConfig.getDetectionZone());
            config.put("loiteringTime", sentryConfig.getLoiteringTimeSeconds());
            config.put("approachTrigger", sentryConfig.getApproachTriggerSeconds());
            config.put("criticalDwell", sentryConfig.getCriticalDwellSeconds());
            boolean[] cameras = sentryConfig.getCameraEnabled();
            config.put("cameraFront", cameras[0]);
            config.put("cameraRight", cameras[1]);
            config.put("cameraRear", cameras[2]);
            config.put("cameraLeft", cameras[3]);
            config.put("motionHeatmap", sentryConfig.isMotionHeatmapEnabled());
            config.put("filterDebugLog", sentryConfig.isFilterDebugLogEnabled());
            config.put("discardEmptyBrightMotionEvents", sentryConfig.isDiscardEmptyBrightMotionEvents());
            config.put("discardEmptyMotionAtNight", sentryConfig.isDiscardEmptyMotionAtNight());
            config.put("motionSalienceEnabled", sentryConfig.isMotionSalienceEnabled());
            config.put("postParkVigilanceEnabled", sentryConfig.isPostParkVigilanceEnabled());
            config.put("telegramSendStartPing", sentryConfig.isTelegramSendStartPing());
            // Per-tier filter now lives in the telegram unified-config section
            // (see UnifiedTelegramConfig.K_TIER_*). Wire format on
            // /api/surveillance/config keeps the legacy key names so the web
            // UI doesn't need to know the storage moved.
            config.put("telegramNotices",
                    com.overdrive.app.telegram.config.UnifiedTelegramConfig.isTierNotices());
            config.put("telegramAlerts",
                    com.overdrive.app.telegram.config.UnifiedTelegramConfig.isTierAlerts());
            config.put("telegramCritical",
                    com.overdrive.app.telegram.config.UnifiedTelegramConfig.isTierCritical());
            config.put("shadowFilter", sentryConfig.getShadowFilterMode());

            // Per-quadrant overrides (sensitivity / detection zone). Each
            // entry is omitted when no override is set (= inherit global).
            org.json.JSONObject overrides = new org.json.JSONObject();
            String[] qKeysOv = {"Q0", "Q1", "Q2", "Q3"};
            for (int q = 0; q < 4; q++) {
                Integer sens = sentryConfig.getQuadrantSensitivityOverride(q);
                String zone = sentryConfig.getQuadrantDetectionZoneOverride(q);
                if (sens != null || zone != null) {
                    org.json.JSONObject perQ = new org.json.JSONObject();
                    if (sens != null) perQ.put("sensitivityLevel", sens.intValue());
                    if (zone != null) perQ.put("detectionZone", zone);
                    overrides.put(qKeysOv[q], perQ);
                }
            }
            config.put("quadrantOverrides", overrides);

            // ROI polygons and enabled flags
            org.json.JSONObject roiObj = new org.json.JSONObject();
            String[] qKeys = {"Q0", "Q1", "Q2", "Q3"};
            for (int q = 0; q < 4; q++) {
                // Always include polygon if it exists (even when disabled)
                float[][] poly = sentryConfig.getRoiPolygon(q);
                if (poly != null && poly.length >= 3) {
                    org.json.JSONArray polyArr = new org.json.JSONArray();
                    for (float[] vertex : poly) {
                        org.json.JSONObject pt = new org.json.JSONObject();
                        pt.put("x", vertex[0]);
                        pt.put("y", vertex[1]);
                        polyArr.put(pt);
                    }
                    roiObj.put(qKeys[q], polyArr);
                }
                // Per-quadrant block mask and enabled flag from unified config (source of truth)
                try {
                    org.json.JSONObject survCfg = com.overdrive.app.config.UnifiedConfigManager.getSurveillance();
                    String gridVersionKey = "roiGridVersion_" + qKeys[q];
                    config.put(gridVersionKey, survCfg.optInt(gridVersionKey, 1));
                    org.json.JSONArray blocks = survCfg.optJSONArray("roiBlocks_" + qKeys[q]);
                    byte[] migrated = MotionPipelineV2.roiMaskFromJson(blocks);
                    if (migrated != null) {
                        JSONArray effectiveBlocks = MotionPipelineV2.roiMaskToJson(migrated);
                        config.put("roiBlocks_" + qKeys[q], effectiveBlocks);
                    }
                    // Read enabled flag from persisted config, not in-memory sentryConfig
                    if (survCfg.has("roiEnabled_" + qKeys[q])) {
                        config.put("roiEnabled_" + qKeys[q], survCfg.optBoolean("roiEnabled_" + qKeys[q], false));
                    } else {
                        config.put("roiEnabled_" + qKeys[q], sentryConfig.isRoiEnabled(q));
                    }
                } catch (Exception ignored) {
                    config.put("roiEnabled_" + qKeys[q], sentryConfig.isRoiEnabled(q));
                }
            }
            config.put("roiPolygons", roiObj);
            
            // Schedule — read from persisted config file (source of truth)
            try {
                org.json.JSONObject survCfg = com.overdrive.app.config.UnifiedConfigManager.getSurveillance();
                config.put("scheduleEnabled", survCfg.optBoolean("scheduleEnabled", false));
                org.json.JSONArray persistedRules = survCfg.optJSONArray("scheduleRules");
                if (persistedRules != null) {
                    config.put("scheduleRules", persistedRules);
                } else {
                    config.put("scheduleRules", new org.json.JSONArray());
                }
            } catch (Exception e) {
                // Fallback to in-memory if file read fails
                config.put("scheduleEnabled", sentryConfig.getSchedule().isEnabled());
                org.json.JSONArray schedRules = new org.json.JSONArray();
                for (com.overdrive.app.surveillance.SurveillanceSchedule.Rule rule : sentryConfig.getSchedule().getRules()) {
                    schedRules.put(rule.toJson());
                }
                config.put("scheduleRules", schedRules);
            }
            
            // Camera ID info
            try {
                org.json.JSONObject camCfg = com.overdrive.app.config.UnifiedConfigManager
                    .loadConfig().optJSONObject("camera");
                boolean passiveApaMode = false;
                if (camCfg != null) {
                    config.put("cameraId", camCfg.optInt("probedCameraId", -1));
                    config.put("cameraManualOverride", camCfg.optBoolean("manualOverride", false));
                    // Persisted ingestion mode. Default = "default" (legacy
                    // ImageReader + 4-strip → 2x2). UI uses this to pre-select
                    // the radio group; absence falls back to default.
                    String cameraMode = camCfg.optString("cameraMode", "default");
                    config.put("cameraMode", cameraMode);
                    if ("dilink5".equalsIgnoreCase(cameraMode)) {
                        config.put(
                            com.overdrive.app.camera.dilink5.DiLink5QCarCamBackend
                                .CONFIG_CAMERA_MAPPING_KEY,
                            camCfg.optString(
                                com.overdrive.app.camera.dilink5.DiLink5QCarCamBackend
                                    .CONFIG_CAMERA_MAPPING_KEY,
                                ""));
                    }
                    if (com.overdrive.app.camera.camera2.Camera2Platform.isMode(cameraMode)) {
                        config.put(
                            com.overdrive.app.camera.camera2.Camera2AvmBackend
                                .CONFIG_SLICE_ORDER_KEY,
                            camCfg.optString(
                                com.overdrive.app.camera.camera2.Camera2AvmBackend
                                    .CONFIG_SLICE_ORDER_KEY,
                                ""));
                    }
                    // Red-calibration-overlay GL mask fallback. The dialog
                    // reads this to pre-check the switch.
                    config.put("dilink4RedMask",
                        camCfg.optBoolean("dilink4RedMask", false));
                    passiveApaMode = camCfg.optBoolean("dilink4PassiveApaMode", false);
                    config.put("dilink4PassiveApaMode", passiveApaMode);
                }
                // DiLink 4 mosaic-viewpoint handshake result. This is the write
                // that flips the byd_apa HAL out of single-camera dashcam mode;
                // when it does not land, the HAL streams ONE camera and every 2x2
                // quadrant assumption downstream is wrong — which looks to a user
                // like a garbled or wrong-looking tile. Surfacing it here is what
                // makes that distinguishable in the field instead of guessed at.
                //
                // Emitted ONLY on dilink4 so a legacy car's response payload is
                // byte-identical to before (the values would be meaningless there
                // anyway — the viewpoint write is never attempted).
                if (camCfg != null
                        && "dilink4".equalsIgnoreCase(camCfg.optString("cameraMode", "default"))
                        && !passiveApaMode) {
                    config.put("dilink4MosaicViewpointConfirmed",
                        com.overdrive.app.camera.BydApaViewpointHelper.isMosaicViewpointConfirmed());
                    config.put("dilink4ViewpointRc",
                        com.overdrive.app.camera.BydApaViewpointHelper.getLastAcquireRc());
                }
                // Recording engine (Camera probe): what the running pipeline uses and why.
                com.overdrive.app.surveillance.GpuSurveillancePipeline enginePipeline =
                    CameraDaemon.getGpuPipeline();
                config.put("recordingEngineCpu",
                    com.overdrive.app.surveillance.RecordingEngine.prefersCpu());
                if (enginePipeline != null) {
                    config.put("recordingEngineActive", enginePipeline.getRecordingEngineActive());
                    String engineWhy = enginePipeline.getRecordingEngineWhy();
                    if (engineWhy != null) config.put("recordingEngineWhy", engineWhy);
                }
            } catch (Exception ignored) {}
        } else {
            config.put("environmentPreset", "outdoor");
            config.put("sensitivityLevel", 3);
            config.put("detectionZone", "normal");
            config.put("loiteringTime", 3);
            config.put("approachTrigger", 2);
            config.put("criticalDwell", 0);
            config.put("cameraFront", true);
            config.put("cameraRight", true);
            config.put("cameraLeft", true);
            config.put("cameraRear", true);
            config.put("motionHeatmap", false);
            config.put("filterDebugLog", false);
            config.put("discardEmptyBrightMotionEvents", false);
            config.put("discardEmptyMotionAtNight", false);
            config.put("motionSalienceEnabled", false);
            config.put("postParkVigilanceEnabled", true);
            config.put("telegramSendStartPing", false);
            // Tier toggles live on the telegram unified-config section, so
            // they're available even when SurveillanceConfig isn't loaded.
            config.put("telegramNotices",
                    com.overdrive.app.telegram.config.UnifiedTelegramConfig.isTierNotices());
            config.put("telegramAlerts",
                    com.overdrive.app.telegram.config.UnifiedTelegramConfig.isTierAlerts());
            config.put("telegramCritical",
                    com.overdrive.app.telegram.config.UnifiedTelegramConfig.isTierCritical());
            config.put("shadowFilter", 2);
        }

        // Merge resolved camera profile summary so the diagnostics camera-
        // mapping dialog can populate role list, current mappings, and
        // preview candidates in a single round-trip. Failures are non-fatal —
        // the rest of the config response still ships.
        try {
            com.overdrive.app.camera.ResolvedCameraConfig resolvedCamera =
                com.overdrive.app.camera.CameraConfigResolver.resolve();
            JSONObject resolvedJson = com.overdrive.app.camera.CameraConfigResolver
                .resolvedSummaryJson(resolvedCamera);
            java.util.Iterator<String> keys = resolvedJson.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                config.put(key, resolvedJson.get(key));
            }
        } catch (Exception e) {
            CameraDaemon.log("Failed to resolve camera profile summary: " + e.getMessage());
        }

        response.put("config", config);
        HttpResponse.sendJson(out, response.toString());
    }
    
    private static void sendStatus(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        response.put("success", true);
        
        java.util.Map<String, Object> statusMap = CameraDaemon.getSurveillanceStatus();
        JSONObject statusJson = new JSONObject(statusMap);
        statusJson.put("bluetoothKeepAlive", com.overdrive.app.config.UnifiedConfigManager
                .isBluetoothKeepAliveEnabled());
        response.put("status", statusJson);
        HttpResponse.sendJson(out, response.toString());
    }
    
    /**
     * Restarts the camera service after a web recording-engine change, through the daemon's
     * trip-safe restart (the watchdog relaunches it). Delayed so the reply reaches the page.
     */
    private static void restartForRecordingEngine() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
            }
            CameraDaemon.requestProcessRestartPreservingTrip("recording engine changed in the web settings");
        }, "RecEngineRestart");
        t.setDaemon(true);
        t.start();
    }

    private static void handleConfigPost(OutputStream out, String body) throws Exception {
        GpuSurveillancePipeline gpuPipeline = CameraDaemon.getGpuPipeline();

        try {
            JSONObject configJson = new JSONObject(body);
            if (configJson.has("bluetoothKeepAlive")
                    && !(configJson.opt("bluetoothKeepAlive") instanceof Boolean)) {
                HttpResponse.sendJsonError(out, "Bluetooth setting must be a boolean");
                return;
            }

            // ---- Camera profile selection (vehicle class) ----
            // Surfaces save failures back to the caller — saveCameraProfile
            // returns false when the unified-config write fails (filesystem
            // permission on app-UID writes is the common case on this device).
            if (configJson.has("cameraProfile")
                    || configJson.optBoolean("clearCameraProfile", false)) {
                String requestedProfile = configJson.optBoolean("clearCameraProfile", false)
                    ? com.overdrive.app.camera.CameraProfiles.PROFILE_AUTO
                    : configJson.optString("cameraProfile",
                        com.overdrive.app.camera.CameraProfiles.PROFILE_AUTO);
                if (!com.overdrive.app.camera.CameraConfigResolver
                        .saveCameraProfile(requestedProfile)) {
                    CameraDaemon.log("Failed to save camera profile: " + requestedProfile);
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_camera_config_persist_failed"));
                    return;
                }
                CameraDaemon.log("Camera profile saved: " + requestedProfile);
            }

            // ---- Camera role → source mapping (diagnostics camera-mapping dialog) ----
            // Single-role write: { cameraRoleMapping: { role: "panoFront",
            //   source: { kind: "panoramicSlice", slice: "slice4" } } }
            //   - or { kind: "direct", cameraId: 2 }
            //   - or { kind: "panoramicVirtual", view: "front" }
            // Or clear: { cameraRoleMapping: { role: "panoFront", clear: true } }
            if (configJson.has("cameraRoleMapping")) {
                JSONObject mappingJson = configJson.optJSONObject("cameraRoleMapping");
                if (mappingJson == null) {
                    HttpResponse.sendJsonError(out, "Invalid cameraRoleMapping payload");
                    return;
                }
                com.overdrive.app.camera.CameraRole role =
                    com.overdrive.app.camera.CameraRole.fromKey(
                        mappingJson.optString("role", null));
                if (role == null) {
                    HttpResponse.sendJsonError(out,
                        "Unknown role: " + mappingJson.optString("role", "(missing)"));
                    return;
                }
                if (mappingJson.optBoolean("clear", false)) {
                    if (!com.overdrive.app.camera.CameraConfigResolver.clearRoleMapping(role)) {
                        HttpResponse.sendJsonError(out,
                            Messages.get("errors.surveillance_camera_config_persist_failed"));
                        return;
                    }
                } else {
                    com.overdrive.app.camera.CameraSourceRef source =
                        com.overdrive.app.camera.CameraSourceRef.fromJson(
                            mappingJson.optJSONObject("source"));
                    if (source == null) {
                        HttpResponse.sendJsonError(out,
                            "Invalid or missing source for role " + role.getKey());
                        return;
                    }
                    if (!com.overdrive.app.camera.CameraConfigResolver
                            .saveRoleMapping(role, source)) {
                        CameraDaemon.log("Failed to save role mapping for " + role.getKey());
                        HttpResponse.sendJsonError(out,
                            Messages.get("errors.surveillance_camera_config_persist_failed"));
                        return;
                    }
                }
            }

            // ---- Bulk reset: revert all role mappings to profile defaults ----
            if (configJson.optBoolean("clearCameraRoleMappings", false)) {
                if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_role_mapping_dilink5"));
                    return;
                }
                for (com.overdrive.app.camera.CameraRole role
                        : com.overdrive.app.camera.CameraRole.values()) {
                    if (!com.overdrive.app.camera.CameraConfigResolver
                            .clearRoleMapping(role)) {
                        HttpResponse.sendJsonError(out,
                            Messages.get("errors.surveillance_camera_config_persist_failed"));
                        return;
                    }
                }
            }

            SurveillanceEngineGpu sentry = null;
            if (gpuPipeline != null) {
                sentry = gpuPipeline.getSentry();
            }
            
            SurveillanceConfig sentryConfig = null;
            if (sentry != null) {
                sentryConfig = sentry.getConfig();
            }
            if (sentryConfig == null) {
                try {
                    SurveillanceConfigManager configManager = new SurveillanceConfigManager();
                    sentryConfig = configManager.configExists() ? configManager.loadConfig() : new SurveillanceConfig();
                } catch (Exception e) {
                    sentryConfig = new SurveillanceConfig();
                }
            }
            
            boolean configChanged = false;
            boolean engineRestart = false;
            boolean reconcileOperatingMode = false;
            boolean reconcileDi5CloudKeepAlive = false;

            // Optional DiLink 5 hardware-ID order. Empty means Auto and
            // preserves the existing property/model fallback.
            if (configJson.has(
                    com.overdrive.app.camera.dilink5.DiLink5QCarCamBackend
                        .CONFIG_CAMERA_MAPPING_KEY)) {
                boolean dilink5Selected =
                    com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
                if (!dilink5Selected) {
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_dilink5_mapping_mode_only"));
                    return;
                }
                String requested = configJson.optString(
                    com.overdrive.app.camera.dilink5.DiLink5QCarCamBackend
                        .CONFIG_CAMERA_MAPPING_KEY,
                    "");
                String normalized =
                    com.overdrive.app.camera.dilink5.DiLink5QCarCamBackend
                        .normalizeCameraMapping(requested);
                if (normalized == null) {
                    HttpResponse.sendJsonError(out,
                        "DiLink 5 camera mapping must contain four or five unique "
                            + "camera IDs from 0 to 255");
                    return;
                }
                org.json.JSONObject camCfg = new org.json.JSONObject();
                camCfg.put(
                    com.overdrive.app.camera.dilink5.DiLink5QCarCamBackend
                        .CONFIG_CAMERA_MAPPING_KEY,
                    normalized);
                if (!com.overdrive.app.config.UnifiedConfigManager
                        .updateSection("camera", camCfg)) {
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_camera_config_persist_failed"));
                    return;
                }
                CameraDaemon.log(normalized.isEmpty()
                    ? "DiLink 5 camera mapping reset to Auto"
                    : "DiLink 5 camera mapping set to " + normalized);
                configChanged = true;
            }

            // Camera2 360 slice order. Empty means Auto (the camera's own order).
            if (configJson.has(
                    com.overdrive.app.camera.camera2.Camera2AvmBackend.CONFIG_SLICE_ORDER_KEY)) {
                if (!com.overdrive.app.camera.camera2.Camera2Platform.isSelected()) {
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_camera_order_camera2_only"));
                    return;
                }
                String normalized = com.overdrive.app.camera.camera2.Camera2AvmBackend
                    .normalizeSliceOrder(configJson.optString(
                        com.overdrive.app.camera.camera2.Camera2AvmBackend
                            .CONFIG_SLICE_ORDER_KEY, ""));
                if (normalized == null) {
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_camera_order_invalid"));
                    return;
                }
                org.json.JSONObject camCfg = new org.json.JSONObject();
                camCfg.put(
                    com.overdrive.app.camera.camera2.Camera2AvmBackend.CONFIG_SLICE_ORDER_KEY,
                    normalized);
                if (!com.overdrive.app.config.UnifiedConfigManager
                        .updateSection("camera", camCfg)) {
                    HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_camera_order_persist_failed"));
                    return;
                }
                CameraDaemon.log(normalized.isEmpty()
                    ? "360 camera order reset to Auto"
                    : "360 camera order set to " + normalized);
                configChanged = true;
            }
            
            if (sentry != null && configJson.has("sadThreshold")) {
                sentry.setSadThreshold((float) configJson.optDouble("sadThreshold", 0.05));
            }
            
            if (configJson.has("preRecordSeconds")) {
                int val = configJson.optInt("preRecordSeconds", 5);
                sentryConfig.setPreRecordSeconds(val);
                if (sentry != null) sentry.setPreRecordSeconds(val);
                configChanged = true;
            }
            
            if (configJson.has("postRecordSeconds")) {
                int val = configJson.optInt("postRecordSeconds", 10);
                sentryConfig.setPostRecordSeconds(val);
                if (sentry != null) sentry.setPostRecordSeconds(val);
                configChanged = true;
            }
            
            if (configJson.has("sensitivity")) {
                // SOTA: Handle sensitivity slider (1-5) - controls motion detection thresholds
                Object sensVal = configJson.opt("sensitivity");
                if (sensVal instanceof Number) {
                    int sensitivityLevel = ((Number) sensVal).intValue();
                    if (sensitivityLevel >= 1 && sensitivityLevel <= 5) {
                        int requiredBlocks = SurveillanceConfigSliders.requiredBlocks(sensitivityLevel);
                        int sensitivityPercent = sensitivityLevel * 20;
                        sentryConfig.setUnifiedSensitivity(sensitivityPercent);
                        sentryConfig.setRequiredBlocks(requiredBlocks);
                        
                        if (sentry != null) {
                            sentry.setUnifiedSensitivity(sensitivityPercent);
                            sentry.setRequiredActiveBlocks(requiredBlocks);
                        }
                        
                        configChanged = true;
                        CameraDaemon.log(String.format("Motion sensitivity set to level %d (%d%%, alarm=%d blocks)",
                            sensitivityLevel, sensitivityPercent, requiredBlocks));
                    }
                }
                // Legacy string sensitivity ("LOW"/"MEDIUM"/"HIGH") is no longer supported
            }
            
            // AI detection settings
            if (configJson.has("aiConfidence")) {
                float aiConf = (float) configJson.optDouble("aiConfidence", 0.4);
                sentryConfig.setAiConfidence(aiConf);
                configChanged = true;
            }
            if (configJson.has("minObjectSize")) {
                float minObjSize = (float) configJson.optDouble("minObjectSize", 0.12);
                sentryConfig.setMinObjectSize(minObjSize);
                configChanged = true;
            }
            // ALL-CLASSES-OFF GUARD. A save whose RESULTING state disables every
            // object class silently degrades the whole trigger stack: aiEnabled
            // flips false, the YOLO interpreter is unloaded, and the no-AI rate
            // limit (NO_AI_MIN_GAP_MS) suppresses+resets motion sequences for 30s
            // after every recording — real loiter events die without triggering
            // (observed on-car 2026-07-19: a stale/mis-tapped Detection-tab Apply
            // carried all four flags false alongside a preset change; detection
            // was blind for 14 minutes until the next save). Compute the WOULD-BE
            // state (request value where present, else current persisted value)
            // and reject unless the caller explicitly confirms — the UI shows a
            // confirmation dialog and retries with confirmDisableAllClasses:true.
            boolean anyDetectFlagInRequest = configJson.has("detectPerson")
                    || configJson.has("detectCar")
                    || configJson.has("detectBike")
                    || configJson.has("detectAnimal");
            if (anyDetectFlagInRequest) {
                boolean wouldPerson = configJson.has("detectPerson")
                        ? configJson.optBoolean("detectPerson", true) : sentryConfig.isDetectPerson();
                boolean wouldCar = configJson.has("detectCar")
                        ? configJson.optBoolean("detectCar", true) : sentryConfig.isDetectCar();
                boolean wouldBike = configJson.has("detectBike")
                        ? configJson.optBoolean("detectBike", true) : sentryConfig.isDetectBike();
                boolean wouldAnimal = configJson.has("detectAnimal")
                        ? configJson.optBoolean("detectAnimal", false) : sentryConfig.isDetectAnimal();
                boolean anyCurrentlyOn = sentryConfig.isDetectPerson() || sentryConfig.isDetectCar()
                        || sentryConfig.isDetectBike() || sentryConfig.isDetectAnimal();
                if (!wouldPerson && !wouldCar && !wouldBike && !wouldAnimal
                        && anyCurrentlyOn
                        && !configJson.optBoolean("confirmDisableAllClasses", false)) {
                    CameraDaemon.log("WARN: config save would disable ALL object classes "
                            + "(AI gate + YOLO off) — rejected without confirmDisableAllClasses");
                    // Machine-readable code so the UI can key its confirm dialog
                    // off it instead of matching localized error text.
                    JSONObject rejection = new JSONObject();
                    rejection.put("success", false);
                    rejection.put("code", "all_classes_off");
                    rejection.put("error", Messages.get("errors.surveillance_all_classes_off"));
                    HttpResponse.sendJson(out, rejection.toString());
                    return;
                }
            }
            if (configJson.has("detectPerson")) {
                sentryConfig.setDetectPerson(configJson.optBoolean("detectPerson", true));
                configChanged = true;
            }
            if (configJson.has("detectCar")) {
                sentryConfig.setDetectCar(configJson.optBoolean("detectCar", true));
                configChanged = true;
            }
            if (configJson.has("detectBike")) {
                sentryConfig.setDetectBike(configJson.optBoolean("detectBike", true));
                configChanged = true;
            }
            if (configJson.has("detectAnimal")) {
                sentryConfig.setDetectAnimal(configJson.optBoolean("detectAnimal", false));
                configChanged = true;
            }

            // Apply object filters to running engine
            if (sentry != null && configChanged) {
                sentry.setObjectFilters(
                    sentryConfig.getMinObjectSize(),
                    sentryConfig.getAiConfidence(),
                    sentryConfig.isDetectPerson(),
                    sentryConfig.isDetectCar(),
                    sentryConfig.isDetectBike(),
                    sentryConfig.isDetectAnimal()
                );
            }
            
            // Flash immunity setting
            if (configJson.has("flashImmunity")) {
                int val = configJson.optInt("flashImmunity", 2);
                sentryConfig.setFlashImmunity(val);
                if (sentry != null) sentry.setFlashImmunity(val);
                configChanged = true;
            }
            
            // Arm mode: "lock" or "power". Takes effect on the next ACC-off cycle
            // (the door-lock gate / immediate-arm branch reads it fresh then), so
            // no mid-session engine restart is needed here. Invalid values are
            // rejected — getSurveillanceArmMode() falls back to "lock" anyway, but
            // logging the bad value aids debugging.
            if (configJson.has("armMode")) {
                String armMode = configJson.optString("armMode", "lock");
                if ("lock".equals(armMode) || "power".equals(armMode)) {
                    boolean persisted = com.overdrive.app.config.UnifiedConfigManager.updateValues(
                            "surveillance", java.util.Collections.singletonMap("armMode", armMode));
                    if (!persisted) {
                        CameraDaemon.log("Failed to persist armMode=" + armMode);
                        HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_arm_mode_save_failed"));
                        return;
                    }
                    CameraDaemon.log("Arm mode set to: " + armMode);
                    configChanged = true;
                } else {
                    CameraDaemon.log("Rejected armMode: " + armMode);
                }
            }

            // Operating mode: onAndOff (default full behaviour) | onOnly (disable all
            // post-vehicle-OFF work so the head unit can sleep). Settings writes remain
            // next-cycle changes. Automation may set applyCurrentAccState=true so an action
            // triggered on the ACC-off edge safely completes or cancels parked shutdown now.
            // Invalid values are rejected; isVehicleOnOnlyMode() fails open to onAndOff.
            if (configJson.has("operatingMode")) {
                String opMode = configJson.optString("operatingMode", "onAndOff");
                if ("onAndOff".equals(opMode) || "onOnly".equals(opMode)) {
                    // Persist the mode AND a "user explicitly set this" marker in one
                    // atomic write. The marker lets the onboarding daemon-ready flush
                    // (OnboardingHost.flushPendingOperatingMode) tell an untouched default
                    // ("onAndOff", never chosen) apart from a deliberate later Settings
                    // change — without it, a stale pending onboarding choice could re-POST
                    // over a change the user just made here. Every operatingMode write
                    // (onboarding OR Settings) is a genuine user choice, so set it true.
                    java.util.Map<String, Object> opModeVals = new java.util.HashMap<>();
                    opModeVals.put("operatingMode", opMode);
                    opModeVals.put("operatingModeSetByUser", true);
                    boolean persisted = com.overdrive.app.config.UnifiedConfigManager.updateValues(
                            "surveillance", opModeVals);
                    if (!persisted) {
                        CameraDaemon.log("Failed to persist operatingMode=" + opMode);
                        HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_operating_mode_save_failed"));
                        return;
                    }
                    CameraDaemon.log("Operating mode set to: " + opMode);
                    if ("onAndOff".equals(opMode)) {
                        // The parked-shutdown marker belongs to onOnly; the app-side
                        // startup gates honour it without consulting the mode, so it
                        // must not outlive a switch to onAndOff.
                        CameraDaemon.clearParkedShutdownMarkerForOnAndOff();
                    }
                    reconcileOperatingMode =
                            configJson.optBoolean("applyCurrentAccState", false);
                    reconcileDi5CloudKeepAlive = true;
                    configChanged = true;
                } else {
                    CameraDaemon.log("Rejected operatingMode: " + opMode);
                }
            } else if (configJson.has("operatingModeSetByUser")) {
                // Standalone write of the "user explicitly chose a mode" marker WITHOUT an
                // operatingMode change. Used by onboarding reset/replay to clear the flag
                // (operatingModeSetByUser=false) so a wiped session no longer inherits a
                // prior session's choice marker — otherwise the daemon-ready flush would
                // wrongly drop a legitimate NEW replay pick as if it were stale. Only the
                // false-write is meaningful here (true is set atomically with the mode
                // above); accept the boolean as sent.
                boolean setByUser = configJson.optBoolean("operatingModeSetByUser", false);
                boolean persisted = com.overdrive.app.config.UnifiedConfigManager.updateValues(
                        "surveillance", java.util.Collections.singletonMap("operatingModeSetByUser", setByUser));
                if (!persisted) {
                    CameraDaemon.log("Failed to persist operatingModeSetByUser=" + setByUser);
                    HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_operating_mode_save_failed"));
                    return;
                }
                CameraDaemon.log("operatingModeSetByUser set to: " + setByUser);
                configChanged = true;
            }

            // SOTA: Deterrent action setting (silent / flash_lights / find_car)
            if (configJson.has("deterrentAction")) {
                String action = configJson.optString("deterrentAction", "silent");
                if ("silent".equals(action) || "flash_lights".equals(action) || "find_car".equals(action)) {
                    com.overdrive.app.config.UnifiedConfigManager.updateValues(
                            "surveillance", java.util.Collections.singletonMap("deterrentAction", action));
                    CameraDaemon.log("Deterrent action set to: " + action);
                    // Reset deterrent so it picks up new config
                    try {
                        com.overdrive.app.byd.cloud.BydCloudDeterrent.getInstance().reset();
                    } catch (Exception ignored) {}
                }
            }
            
            if (configJson.has("impactDetection") || configJson.has("impactSensitivity")
                    || configJson.has("impactDeterrentAction")) {
                java.util.Map<String, Object> impactUpdates = new java.util.HashMap<>();
                Object enabled = configJson.opt("impactDetection");
                if (enabled instanceof Boolean) impactUpdates.put("impactDetection", enabled);
                String sens = configJson.optString("impactSensitivity", null);
                if ("low".equals(sens) || "medium".equals(sens) || "high".equals(sens)) {
                    impactUpdates.put("impactSensitivity", sens);
                }
                String impactAction = configJson.optString("impactDeterrentAction", null);
                if ("silent".equals(impactAction) || "flash_lights".equals(impactAction)
                        || "find_car".equals(impactAction)) {
                    impactUpdates.put("impactDeterrentAction", impactAction);
                }
                if (!impactUpdates.isEmpty()) {
                    boolean persisted = com.overdrive.app.config.UnifiedConfigManager
                            .updateValues("surveillance", impactUpdates);
                    if (!persisted) {
                        HttpResponse.sendJsonError(out,
                                Messages.get("errors.surveillance_setting_save_failed"));
                        return;
                    }
                    if (configJson.has("impactDetection") || configJson.has("impactSensitivity")) {
                        com.overdrive.app.surveillance.impact.ParkedImpactController.reconcileNow();
                    }
                }
            }

            if (configJson.has("deterrentTrigger")) {
                String trigger = configJson.optString("deterrentTrigger", "any");
                if ("any".equals(trigger) || "person".equals(trigger)
                        || "person_or_vehicle".equals(trigger)) {
                    com.overdrive.app.config.UnifiedConfigManager.updateValues(
                            "surveillance", java.util.Collections.singletonMap("deterrentTrigger", trigger));
                }
            }

            // Deterrent zone: an extra filter on top of the detection zone; "follow" adds none.
            if (configJson.has("deterrentZone")) {
                String zone = configJson.optString("deterrentZone", "follow");
                if ("follow".equals(zone) || "close".equals(zone)
                        || "normal".equals(zone) || "extended".equals(zone)) {
                    com.overdrive.app.config.UnifiedConfigManager.updateValues(
                            "surveillance", java.util.Collections.singletonMap("deterrentZone", zone));
                }
            }

            // Deterrent hours: minutes since local midnight, 0..1439.
            if (configJson.has("deterrentScheduleEnabled") || configJson.has("deterrentScheduleStartMin")
                    || configJson.has("deterrentScheduleEndMin")) {
                java.util.Map<String, Object> scheduleUpdates = new java.util.HashMap<>();
                Object scheduleEnabled = configJson.opt("deterrentScheduleEnabled");
                if (scheduleEnabled instanceof Boolean) scheduleUpdates.put("deterrentScheduleEnabled", scheduleEnabled);
                for (String key : new String[]{"deterrentScheduleStartMin", "deterrentScheduleEndMin"}) {
                    Object minutes = configJson.opt(key);
                    if (minutes instanceof Number) {
                        int value = ((Number) minutes).intValue();
                        if (value >= 0 && value <= 1439 && value == ((Number) minutes).doubleValue()) {
                            scheduleUpdates.put(key, value);
                        }
                    }
                }
                if (!scheduleUpdates.isEmpty()) {
                    com.overdrive.app.config.UnifiedConfigManager.updateValues("surveillance", scheduleUpdates);
                }
            }

            if (configJson.has("deterrentCooldownSeconds")) {
                int cooldown = configJson.optInt("deterrentCooldownSeconds", 60);
                if (cooldown >= 10 && cooldown <= 600) {
                    com.overdrive.app.config.UnifiedConfigManager.updateValues(
                            "surveillance", java.util.Collections.singletonMap("deterrentCooldownSeconds", cooldown));
                }
            }

            // Screen deterrent (independent of cloud deterrent — both can be on).
            // Commit every supplied field in one UCM transaction so the browser
            // never receives success for a partial or failed immediate save.
            java.util.Map<String, Object> screenDeterrentUpdates =
                    new java.util.HashMap<>();
            boolean resetScreenDeterrent = false;
            Boolean screenDeterrentEnabledValue = null;
            if (configJson.has("screenDeterrentEnabled")) {
                boolean enabled = configJson.optBoolean("screenDeterrentEnabled", false);
                screenDeterrentUpdates.put("screenDeterrentEnabled", enabled);
                resetScreenDeterrent = true;
                screenDeterrentEnabledValue = enabled;
            }

            if (configJson.has("screenDeterrentDurationSeconds")) {
                int dur = configJson.optInt("screenDeterrentDurationSeconds", 8);
                if (dur < 3 || dur > 30) {
                    HttpResponse.sendJsonError(out,
                            Messages.get("errors.surveillance_deterrent_duration_range"));
                    return;
                }
                screenDeterrentUpdates.put("screenDeterrentDurationSeconds", dur);
            }

            // Which motion may light the screen; "any" / "follow" add no filter. Invalid values are ignored.
            String screenTrigger = configJson.optString("screenDeterrentTrigger", "");
            if ("any".equals(screenTrigger) || "person".equals(screenTrigger)
                    || "person_or_vehicle".equals(screenTrigger)) {
                screenDeterrentUpdates.put("screenDeterrentTrigger", screenTrigger);
            }
            String screenZone = configJson.optString("screenDeterrentZone", "");
            if ("follow".equals(screenZone) || "close".equals(screenZone)
                    || "normal".equals(screenZone) || "extended".equals(screenZone)) {
                screenDeterrentUpdates.put("screenDeterrentZone", screenZone);
            }
            // Seconds, 0 = off: longest continuous warning, and the pause before the next one.
            // The cap takes 0 or 10-60 (the warning activity ends every session at 60 s, and a
            // shorter cap relaunches it every few seconds); the pause takes 0-3600.
            for (String limitKey : new String[]{"screenDeterrentMaxSessionSeconds",
                    "screenDeterrentCooldownSeconds"}) {
                Object limit = configJson.opt(limitKey);
                if (limit instanceof Number && ((Number) limit).intValue() >= 0
                        && ((Number) limit).intValue() <= 3600
                        && ((Number) limit).intValue() == ((Number) limit).doubleValue()
                        && (!"screenDeterrentMaxSessionSeconds".equals(limitKey)
                            || com.overdrive.app.surveillance.ScreenDeterrentPolicy
                                    .isValidSessionCapSeconds(((Number) limit).intValue()))) {
                    screenDeterrentUpdates.put(limitKey, ((Number) limit).intValue());
                }
            }

            if (configJson.has("screenDeterrentMessage")) {
                String msg = configJson.optString("screenDeterrentMessage", "");
                if (msg.length() > 120) msg = msg.substring(0, 120);
                screenDeterrentUpdates.put("screenDeterrentMessage", msg);
            }

            if (!screenDeterrentUpdates.isEmpty()) {
                boolean persisted =
                        com.overdrive.app.config.UnifiedConfigManager.updateValues(
                                "surveillance", screenDeterrentUpdates);
                if (!persisted) {
                    HttpResponse.sendJsonError(out,
                            Messages.get("errors.surveillance_deterrent_settings_save_failed"));
                    return;
                }
                if (screenDeterrentEnabledValue != null) {
                    CameraDaemon.log("Screen deterrent enabled: "
                            + screenDeterrentEnabledValue);
                }
                if (resetScreenDeterrent) {
                    try {
                        com.overdrive.app.surveillance.ScreenDeterrent
                                .getInstance().reset();
                    } catch (Exception ignored) {}
                }
            }

            // ACC-OFF mode: only "smart" or "continuous" are valid; anything
            // else is rejected silently (the engine falls back to "smart"
            // anyway, but logging the bad value here makes debugging easier).
            if (configJson.has("accOffMode")) {
                String mode = configJson.optString("accOffMode", "smart");
                if ("smart".equals(mode) || "continuous".equals(mode)) {
                    String prevMode = com.overdrive.app.config.UnifiedConfigManager
                            .getSurveillance().optString("accOffMode", "smart");
                    boolean persisted = com.overdrive.app.config.UnifiedConfigManager.updateValues(
                            "surveillance", java.util.Collections.singletonMap("accOffMode", mode));
                    if (!persisted) {
                        // UCM write failed (typically EACCES on app-UID writes
                        // to /data/local/tmp). Without this guard the engine
                        // would still flip — but since enable() forceReloads
                        // and reads the OLD value from disk, the engine ends
                        // up back in the previous mode while the JS layer
                        // shows a "saved" toast. Surface the failure so the
                        // UI revert path runs.
                        CameraDaemon.log("Failed to persist accOffMode=" + mode);
                        HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_accoff_mode_save_failed"));
                        return;
                    }
                    CameraDaemon.log("ACC-OFF mode set to: " + mode);

                    // Mid-session honor: if surveillance is currently armed
                    // (ACC OFF + door-lock arm fired) AND the mode actually
                    // flipped, restart the engine. disableSurveillance()
                    // closes the in-flight recording cleanly and clears the
                    // engine's latch; enableSurveillance() re-runs sentry.enable(),
                    // which forceReloads UnifiedConfig and picks up the new mode.
                    // Skip when ACC is ON — the change just sits in config and
                    // takes effect on the next ACC OFF cycle.
                    boolean modeChanged = !mode.equals(prevMode);
                    boolean accOff = !com.overdrive.app.monitor.AccMonitor.isAccOn();
                    // Genuinely armed = user wants surveillance AND the engine
                    // is actually live. Safe-zone-suppressed sessions have
                    // surveillanceEnabled=true (intent flag) but the engine
                    // never started, so a disable+enable roundtrip is wasted
                    // work that bounces the safeZoneSuppressed flag. The next
                    // time the car leaves the safe zone, the cloud-MQTT zone-
                    // exit handler will arm surveillance fresh and sentry.enable()
                    // will read the latest mode from UCM at that point.
                    boolean armed = CameraDaemon.isSurveillanceEnabled()
                            && !CameraDaemon.isSafeZoneSuppressed();
                    if (modeChanged && accOff && armed) {
                        CameraDaemon.log("Mid-session mode switch (" + prevMode + "→" + mode
                                + ") — restarting surveillance engine");
                        // Restart on a worker so the HTTP response thread isn't
                        // tied up by the brief stop+restart. The engine's
                        // disable() drains in-flight inferences (~50 ms) and
                        // closeEventRecording flushes the muxer; enable() then
                        // re-allocates the pipeline state and triggers the
                        // first segment of the new mode.
                        //
                        // Edge cases the post-sleep recheck guards against:
                        //  - ACC turns ON during the 300 ms gap → enableSurveillance()
                        //    has its own ACC-ON guard, so the recheck is belt-and-
                        //    braces but cheap.
                        //  - Owner unlocks the car during the gap → applyLockEvent
                        //    fires disableSurveillance() and clears surveillanceEnabled.
                        //    Without this recheck we'd silently re-arm a session the
                        //    user just disarmed by walking up to the car.
                        //  - Concurrent mode flips → the LATER worker's disable wins
                        //    because both sleep then re-check; whichever observes
                        //    surveillanceEnabled=false (from the other's disable)
                        //    skips its enable. The remaining flip stays armed in
                        //    the latest mode persisted to UCM.
                        new Thread(() -> {
                            try {
                                CameraDaemon.disableSurveillance();
                                Thread.sleep(300);
                                if (com.overdrive.app.monitor.AccMonitor.isAccOn()) {
                                    CameraDaemon.log("Mode-switch: ACC turned ON during restart — skipping re-arm");
                                    return;
                                }
                                // Re-arm only if the door-lock gate is still
                                // armed (owner hasn't returned). UnifiedConfig's
                                // isSurveillanceEnabled is the user's general
                                // preference and stays true even after an
                                // owner-unlock disarm — it would falsely re-arm
                                // a session the owner just walked into. The
                                // door-lock arm flag is the runtime truth and
                                // is independent of disableSurveillance() so it
                                // survives our stop call.
                                if (!CameraDaemon.isDoorLockArmed()) {
                                    CameraDaemon.log("Mode-switch: lock gate disarmed during restart — skipping re-arm");
                                    return;
                                }
                                // Schedule check: if the user has a time-window
                                // schedule and we fall outside it during the gap,
                                // the schedule checker would have disabled
                                // surveillance — we must respect that. Without
                                // this re-check the schedule-checker's tick at
                                // the window edge can race our re-arm and the
                                // engine ends up running outside the user's
                                // configured surveillance window.
                                try {
                                    com.overdrive.app.surveillance.SurveillanceSchedule sch =
                                        com.overdrive.app.config.UnifiedConfigManager.getSurveillanceSchedule();
                                    if (sch != null && sch.isEnabled() && !sch.isActiveNow()) {
                                        CameraDaemon.log("Mode-switch: outside schedule window — skipping re-arm");
                                        return;
                                    }
                                } catch (Throwable ignored) {}
                                // If a peer (schedule checker, lock-event source)
                                // re-armed the engine during our gap, the engine
                                // is already running in the new mode — re-calling
                                // enableSurveillance() would re-init pipelineV2,
                                // reset baselines, and clobber the in-flight
                                // recording. SurveillanceEngineGpu.enable() has
                                // no idempotency guard. Skip if already armed.
                                if (CameraDaemon.isSurveillanceEnabled()) {
                                    CameraDaemon.log("Mode-switch: peer re-armed during gap — skipping redundant enable");
                                    return;
                                }
                                CameraDaemon.enableSurveillance();
                            } catch (Throwable t) {
                                CameraDaemon.log("Mode-switch restart error: " + t.getMessage());
                            }
                        }, "AccOffModeSwitch").start();
                    }
                } else {
                    CameraDaemon.log("Rejected accOffMode: " + mode);
                }
            }

            // Keep ONLY the USB/data rail powered after ACC OFF (cameras unaffected).
            // Pure persist — no mid-session restart: AccSentryDaemon reads this fresh
            // on the next ACC-OFF setup, so the change takes effect on the next cycle
            // exactly as the user expects (the current parked session, if any, already
            // configured its rail). Default true; only a real boolean is accepted.
            if (configJson.has("keepUsbPowerOnAccOff")) {
                boolean keepUsb = configJson.optBoolean("keepUsbPowerOnAccOff", true);
                boolean persisted = com.overdrive.app.config.UnifiedConfigManager.updateValues(
                        "surveillance", java.util.Collections.singletonMap("keepUsbPowerOnAccOff", keepUsb));
                if (!persisted) {
                    CameraDaemon.log("Failed to persist keepUsbPowerOnAccOff=" + keepUsb);
                    HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_usb_power_save_failed"));
                    return;
                }
                CameraDaemon.log("Keep USB powered while parked set to: " + keepUsb
                        + " (takes effect next ACC-OFF cycle)");
            }

            // Parked cellular keep-alive. Same pure-persist contract as the USB toggle
            // above: the daemon snapshots this when the next parked session starts, so
            // an in-flight session keeps whatever it armed with. Default FALSE.
            if (configJson.has("mobileDataKeepAlive")) {
                boolean dataKeepAlive = configJson.optBoolean("mobileDataKeepAlive", false);
                boolean persisted = com.overdrive.app.config.UnifiedConfigManager.updateValues(
                        "surveillance",
                        java.util.Collections.singletonMap("mobileDataKeepAlive", dataKeepAlive));
                if (!persisted) {
                    CameraDaemon.log("Failed to persist mobileDataKeepAlive=" + dataKeepAlive);
                    HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_mobile_data_save_failed"));
                    return;
                }
                CameraDaemon.log("Mobile-data keep-alive while parked set to: " + dataKeepAlive
                        + " (takes effect next ACC-OFF cycle)");
            }

            // The shared Bluetooth preference applies immediately to the app-owned
            // adapter, and is also rechecked by the existing parked maintenance tick.
            if (configJson.has("bluetoothKeepAlive")) {
                boolean bluetoothKeepAlive = configJson.getBoolean("bluetoothKeepAlive");
                if (!com.overdrive.app.config.UnifiedConfigManager
                        .setBluetoothKeepAliveEnabled(bluetoothKeepAlive)) {
                    HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_bluetooth_save_failed"));
                    return;
                }
                boolean applied = RemoteAccessApiHandler.reconcileBluetoothKeepAlive(true);
                CameraDaemon.log("Shared parked Bluetooth set to: " + bluetoothKeepAlive
                        + " (app reconciliation " + (applied ? "accepted" : "pending") + ")");
            }

            // DiLink 5 BYD-cloud heartbeat. Unlike the mobile-data bearer hold,
            // this sends the existing realtime-status request every 15 seconds,
            // which asks BYD's backend to wake/poll the T-Box. It is opt-in and
            // rejected unless both platform and cloud-account prerequisites
            // are satisfied. Disabling is always accepted so users can stop
            // data/power use even after credentials become unavailable.
            if (configJson.has("di5CloudKeepAlive")) {
                boolean cloudKeepAlive =
                        configJson.optBoolean("di5CloudKeepAlive", false);
                if (cloudKeepAlive
                        && !com.overdrive.app.config.UnifiedConfigManager
                                .isDi5CloudKeepAlivePollerEnabled()) {
                    HttpResponse.sendJsonError(
                            out, "DI5 cloud keep-alive polling is disabled by configuration");
                    return;
                }
                if (cloudKeepAlive
                        && !com.overdrive.app.camera.dilink5.DiLink5Platform
                                .isSelected()) {
                    HttpResponse.sendJsonError(
                            out, "This setting is available only in DiLink 5 mode");
                    return;
                }
                if (cloudKeepAlive
                        && !com.overdrive.app.byd.cloud.BydCloudConfig
                                .fromUnifiedConfig().isVerified()) {
                    HttpResponse.sendJsonError(
                            out, "Connect and verify BYD Cloud before enabling this setting");
                    return;
                }
                boolean persisted =
                        com.overdrive.app.config.UnifiedConfigManager
                                .updateValues(
                                        "surveillance",
                                        java.util.Collections.singletonMap(
                                                "di5CloudKeepAlive",
                                                cloudKeepAlive));
                if (!persisted) {
                    CameraDaemon.log(
                            "Failed to persist di5CloudKeepAlive="
                                    + cloudKeepAlive);
                    HttpResponse.sendJsonError(
                            out, "Failed to save DI5 cloud keep-alive setting");
                    return;
                }
                CameraDaemon.log("DI5 BYD-cloud keep-alive set to: "
                        + cloudKeepAlive);
                reconcileDi5CloudKeepAlive = true;
            }

            // BYD100F parked Surveillance opt-in (#1911, Experimental). Pure persist: the
            // ACC-OFF dispatch and every parked arm path read it fresh, so it applies from the
            // next switch-off (or daemon restart while parked). Only a real boolean is accepted.
            if (configJson.has(com.overdrive.app.camera.Byd100fParkedSentryGate.KEY_OPT_IN)) {
                Object raw = configJson.opt(
                        com.overdrive.app.camera.Byd100fParkedSentryGate.KEY_OPT_IN);
                if (!(raw instanceof Boolean)) {
                    HttpResponse.sendJsonError(out,
                            "BYD100F parked surveillance setting must be a boolean");
                    return;
                }
                boolean optIn = (Boolean) raw;
                boolean persisted =
                        com.overdrive.app.config.UnifiedConfigManager.updateValues(
                                "surveillance",
                                java.util.Collections.singletonMap(
                                        com.overdrive.app.camera.Byd100fParkedSentryGate
                                                .KEY_OPT_IN,
                                        optIn));
                if (!persisted) {
                    CameraDaemon.log("Failed to persist "
                            + com.overdrive.app.camera.Byd100fParkedSentryGate.KEY_OPT_IN
                            + "=" + optIn);
                    HttpResponse.sendJsonError(out,
                            "Failed to save BYD100F parked surveillance setting");
                    return;
                }
                CameraDaemon.log("BYD100F parked surveillance opt-in (Experimental, #1911) set to: "
                        + optIn + " (applies from the next switch-off)");
            }

            // DiLink 5 parked keep-alive (Experimental). Pure persist: the lease
            // in acc_sentry_daemon re-reads this on its next 10 s parked tick (so
            // OFF releases within one tick) and on the next ACC-OFF transition.
            // No camera-mode gate on purpose (two DiLink 5 head-unit flavours;
            // see the GET side) — the user's opt-in is the platform declaration.
            if (configJson.has("di5ParkedKeepAlive")) {
                boolean parkedKeepAlive =
                        configJson.optBoolean("di5ParkedKeepAlive", false);
                boolean persisted =
                        com.overdrive.app.config.UnifiedConfigManager
                                .updateValues(
                                        "surveillance",
                                        java.util.Collections.singletonMap(
                                                "di5ParkedKeepAlive",
                                                parkedKeepAlive));
                if (!persisted) {
                    CameraDaemon.log(
                            "Failed to persist di5ParkedKeepAlive="
                                    + parkedKeepAlive);
                    HttpResponse.sendJsonError(
                            out, "Failed to save DI5 parked keep-alive setting");
                    return;
                }
                CameraDaemon.log("DI5 parked keep-alive (Experimental) set to: "
                        + parkedKeepAlive
                        + " (acc_sentry_daemon applies it on its next parked tick)");
                com.overdrive.app.power.Di5SafeZoneSkipState.observeCameraLocation();
            }

            // DiLink 5 parked keep-alive safe-zone skip option and the selected
            // existing safe zones. Pure persist: the lease and the sentry hold
            // gate evaluate the current location on their next parked check.
            if (configJson.has("di5ParkedKeepAliveSkipSafeZones")
                    || configJson.has("di5ParkedKeepAliveSafeZoneIds")) {
                java.util.Map<String, Object> keepAliveZoneValues =
                        new java.util.LinkedHashMap<>();
                if (configJson.has("di5ParkedKeepAliveSkipSafeZones")) {
                    Object raw = configJson.opt("di5ParkedKeepAliveSkipSafeZones");
                    if (!(raw instanceof Boolean)) {
                        HttpResponse.sendJsonError(out,
                                "DI5 parked keep-alive safe-zone skip setting must be a boolean");
                        return;
                    }
                    keepAliveZoneValues.put("di5ParkedKeepAliveSkipSafeZones", raw);
                }
                if (configJson.has("di5ParkedKeepAliveSafeZoneIds")) {
                    JSONArray raw = configJson.optJSONArray("di5ParkedKeepAliveSafeZoneIds");
                    if (raw == null) {
                        HttpResponse.sendJsonError(out,
                                "DI5 parked keep-alive safe-zone ids must be a list");
                        return;
                    }
                    try {
                        keepAliveZoneValues.put("di5ParkedKeepAliveSafeZoneIds",
                                com.overdrive.app.power.Di5ParkedKeepAliveSettings
                                        .validatedSafeZoneIds(raw));
                    } catch (IllegalArgumentException invalid) {
                        HttpResponse.sendJsonError(out, invalid.getMessage());
                        return;
                    }
                }
                boolean persisted = com.overdrive.app.config.UnifiedConfigManager
                        .updateValues("surveillance", keepAliveZoneValues);
                if (!persisted) {
                    CameraDaemon.log("Failed to persist DI5 parked keep-alive safe-zone settings: "
                            + keepAliveZoneValues);
                    HttpResponse.sendJsonError(out,
                            "Failed to save DI5 parked keep-alive safe-zone settings");
                    return;
                }
                CameraDaemon.log("DI5 parked keep-alive safe-zone settings saved: "
                        + keepAliveZoneValues
                        + " (acc_sentry_daemon applies them on its next parked tick)");
                com.overdrive.app.power.Di5SafeZoneSkipState.observeCameraLocation();
            }

            // HV-battery SoC surveillance cutoff (%). Routed to the "power"
            // section — power.lowSocCutoffPercent is the EXACT key
            // SocCutoffMonitor.cutoffPercent() reads, so the slider must land
            // there (not in "surveillance"). Range 0..30; 0 = Off (the monitor
            // early-returns on pct<=0 before the cutoff compare, so it never
            // arms). Out-of-range is clamped, not rejected.
            if (configJson.has("lowSocCutoffPercent")) {
                int pct = requestedLowSocCutoff(configJson);
                boolean persisted = com.overdrive.app.config.UnifiedConfigManager.updateValues(
                        "power", java.util.Collections.singletonMap("lowSocCutoffPercent", pct));
                if (!persisted) {
                    CameraDaemon.log("Failed to persist lowSocCutoffPercent=" + pct);
                    HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_low_soc_cutoff_save_failed"));
                    return;
                }
                CameraDaemon.log("Low-battery surveillance cutoff set to: "
                        + (pct == 0 ? "Off" : pct + "%")
                        + " (SocCutoffMonitor reads live on next SoC tick)");
            }

            // Persist only the requested controls. The vehicle process applies them at startup.
            if (configJson.has("assistOff")) {
                JSONObject assistOff = configJson.optJSONObject("assistOff");
                if (assistOff == null || assistOff.length() == 0) {
                    HttpResponse.sendJsonError(out,
                            "assistOff must name at least one of cpd, lda, elka, dms, slw, chime, "
                                    + "dmsMode, whileDriving");
                    return;
                }
                String scope = configJson.optString("assistOffScope");
                // Keep the live equipment read outside the configuration lock.
                boolean cpdEquipped = "parked".equals(scope) && assistOff.has("cpd")
                        && com.overdrive.app.byd.BydDataCollector.getInstance().hasChildPresenceDetection();
                // Validate and save against the same selection, even if another tab changes the model.
                boolean persisted = UnifiedConfigManager.runUnderConfigLock(() -> {
                    JSONObject vehicle = UnifiedConfigManager.getVehicle();
                    boolean dedicated = DiLink5AssistOffGate.modelConfirmedForProfile(DiLink5Platform.isSelected(),
                            vehicle.optString("modelId"), vehicle.optString("modelSource"));
                    boolean d50f = D50fDmsOffApplier.available();
                    EnumSet<Control> parked = ParkedAssistOff.supported(vehicle, cpdEquipped);
                    Map<String, Object> assistOffValues = startupPatch(assistOff, scope, dedicated, d50f, parked);
                    return assistOffValues != null && UnifiedConfigManager.updateValues("vehicle", assistOffValues);
                });
                if (!persisted) {
                    CameraDaemon.log("Startup assistance settings rejected or not saved");
                    HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_assist_off_save_failed"));
                    return;
                }
            }

            if (configJson.has("clearScreenDeterrentImage") && configJson.optBoolean("clearScreenDeterrentImage", false)) {
                synchronized (SCREEN_DETERRENT_ASSET_LOCK) {
                    // Clear the configured pointer first. If persistence fails,
                    // leave every file untouched so the current deterrent keeps
                    // working instead of pointing UCM at a deleted asset.
                    boolean persisted =
                            com.overdrive.app.config.UnifiedConfigManager.updateValues(
                                    "surveillance",
                                    java.util.Collections.singletonMap(
                                            "screenDeterrentImagePath", ""));
                    if (!persisted) {
                        HttpResponse.sendJsonError(out,
                                Messages.get("errors.surveillance_deterrent_clear_failed"));
                        return;
                    }
                    java.io.File dir = new java.io.File(SCREEN_DETERRENT_DIR);
                    if (RemovableStorageFs.isDirectory(dir)) {
                        deleteDeterrentAssetsExcept(dir, null);
                    }
                }
                CameraDaemon.log("Screen deterrent image cleared");
            }
            
            // SOTA: Handle distance slider (1-5) - ONLY controls minObjectSize (AI detection range)
            // Motion sensitivity (requiredBlocks, densityThreshold) is handled separately
            if (configJson.has("distance") || configJson.has("distancePreset")) {
                String distanceStr = configJson.has("distance") ? 
                    configJson.optString("distance", "3") : 
                    configJson.optString("distancePreset", "MEDIUM");
                
                CameraDaemon.log("Distance field received: " + distanceStr);
                
                SurveillanceConfigSliders.Distance distance;
                try {
                    int distanceValue = Integer.parseInt(distanceStr);
                    if (distanceValue <= 5) {
                        distance = SurveillanceConfigSliders.Distance.forSlider(distanceValue);
                        CameraDaemon.log("Distance slider index " + distanceValue + " mapped to: " + distance.label);
                    } else {
                        distance = SurveillanceConfigSliders.Distance.forMetres(distanceValue);
                        CameraDaemon.log("Distance " + distanceValue + "m mapped to: " + distance.label);
                    }
                } catch (NumberFormatException e) {
                    distance = SurveillanceConfigSliders.Distance.forName(distanceStr);
                    CameraDaemon.log("Distance preset name: " + distance.label);
                }
                float minObjSize = distance.minObjectSize;

                // Only update minObjectSize - don't touch motion sensitivity settings
                sentryConfig.setMinObjectSize(minObjSize);
                configChanged = true;
                
                // Apply to running engine if available
                if (sentry != null) {
                    float confidence = sentryConfig.getAiConfidence();
                    boolean dPerson = sentryConfig.isDetectPerson();
                    boolean dCar = sentryConfig.isDetectCar();
                    boolean dBike = sentryConfig.isDetectBike();
                    boolean dAnimal = sentryConfig.isDetectAnimal();
                    sentry.setObjectFilters(minObjSize, confidence, dPerson, dCar, dBike, dAnimal);
                }
                
                CameraDaemon.log(String.format("Distance set: %s (minObjectSize=%.0f%%)",
                    distance.label, minObjSize * 100));
            } else {
                CameraDaemon.log("No distance field in request - using existing config");
            }
            
            // SOTA: Handle night mode toggle
            if (configJson.has("nightMode")) {
                boolean val = configJson.optBoolean("nightMode", false);
                sentryConfig.setNightMode(val);
                if (sentry != null) sentry.setNightMode(val);
                configChanged = true;
            }
            
            // V2 Motion Detection settings
            // These are persisted to SurveillanceConfig; sentry.setConfig() below re-applies
            // them to the live pipeline via pipelineV2Config.applyConfig().
            if (configJson.has("environmentPreset")) {
                String preset = configJson.optString("environmentPreset", "outdoor");
                sentryConfig.setEnvironmentPreset(preset);
                if (sentry != null) sentry.applyV2EnvironmentPreset(preset);
                configChanged = true;
            }
            if (configJson.has("sensitivityLevel")) {
                int level = configJson.optInt("sensitivityLevel", 3);
                sentryConfig.setSensitivityLevel(level);
                if (sentry != null) sentry.applyV2Sensitivity(level);
                configChanged = true;
            }
            if (configJson.has("detectionZone")) {
                String zone = configJson.optString("detectionZone", "normal");
                sentryConfig.setDetectionZone(zone);
                configChanged = true;
            }
            if (configJson.has("loiteringTime")) {
                int seconds = configJson.optInt("loiteringTime", 3);
                sentryConfig.setLoiteringTimeSeconds(seconds);
                if (sentry != null) sentry.setV2LoiteringTime(seconds);
                configChanged = true;
            }
            if (configJson.has("approachTrigger")) {
                int seconds = configJson.optInt("approachTrigger", 2);
                sentryConfig.setApproachTriggerSeconds(seconds);
                if (sentry != null) sentry.setV2ApproachTrigger(seconds);
                configChanged = true;
            }
            if (configJson.has("criticalDwell")) {
                int seconds = configJson.optInt("criticalDwell", 0);
                sentryConfig.setCriticalDwellSeconds(seconds);
                if (sentry != null) sentry.setCriticalDwell(sentryConfig.getCriticalDwellSeconds());
                configChanged = true;
            }
            if (configJson.has("shadowFilter")) {
                int mode = configJson.optInt("shadowFilter", 2);
                sentryConfig.setShadowFilterMode(mode);
                if (sentry != null) sentry.setV2ShadowFilterMode(mode);
                configChanged = true;
            }
            if (configJson.has("cameraFront") || configJson.has("cameraRight") ||
                configJson.has("cameraLeft")  || configJson.has("cameraRear")) {
                boolean[] existing = sentryConfig.getCameraEnabled();
                boolean front = configJson.optBoolean("cameraFront", existing[0]);
                boolean right = configJson.optBoolean("cameraRight", existing[1]);
                boolean rear  = configJson.optBoolean("cameraRear",  existing[2]);
                boolean left  = configJson.optBoolean("cameraLeft",  existing[3]);
                sentryConfig.setCameraEnabled(0, front);
                sentryConfig.setCameraEnabled(1, right);
                sentryConfig.setCameraEnabled(2, rear);
                sentryConfig.setCameraEnabled(3, left);
                if (sentry != null) {
                    sentry.setV2QuadrantEnabled(0, front);
                    sentry.setV2QuadrantEnabled(1, right);
                    sentry.setV2QuadrantEnabled(2, rear);
                    sentry.setV2QuadrantEnabled(3, left);
                }
                configChanged = true;
            }
            if (configJson.has("quadrantOverrides")) {
                org.json.JSONObject overrides = configJson.optJSONObject("quadrantOverrides");
                String[] qKeysOv = {"Q0", "Q1", "Q2", "Q3"};
                for (int q = 0; q < 4; q++) {
                    org.json.JSONObject perQ = overrides != null
                            ? overrides.optJSONObject(qKeysOv[q]) : null;
                    if (perQ == null) {
                        sentryConfig.setQuadrantSensitivityOverride(q, null);
                        sentryConfig.setQuadrantDetectionZoneOverride(q, null);
                    } else {
                        sentryConfig.setQuadrantSensitivityOverride(q,
                                perQ.has("sensitivityLevel") ? perQ.optInt("sensitivityLevel", 3) : null);
                        sentryConfig.setQuadrantDetectionZoneOverride(q,
                                perQ.has("detectionZone") ? perQ.optString("detectionZone", null) : null);
                    }
                }
                configChanged = true;
            }
            if (configJson.has("motionHeatmap")) {
                sentryConfig.setMotionHeatmapEnabled(configJson.optBoolean("motionHeatmap", false));
                configChanged = true;
            }
            if (configJson.has("discardEmptyBrightMotionEvents")) {
                sentryConfig.setDiscardEmptyBrightMotionEvents(
                        configJson.optBoolean("discardEmptyBrightMotionEvents", false));
                configChanged = true;
            }
            if (configJson.has("motionSalienceEnabled")) {
                sentryConfig.setMotionSalienceEnabled(
                        configJson.optBoolean("motionSalienceEnabled", false));
                configChanged = true;
            }
            if (configJson.has("postParkVigilanceEnabled")) {
                sentryConfig.setPostParkVigilanceEnabled(
                        configJson.optBoolean("postParkVigilanceEnabled", true));
                configChanged = true;
            }
            if (configJson.has("discardEmptyMotionAtNight")) {
                sentryConfig.setDiscardEmptyMotionAtNight(
                        configJson.optBoolean("discardEmptyMotionAtNight", false));
                configChanged = true;
            }
            if (configJson.has("filterDebugLog")) {
                boolean val = configJson.optBoolean("filterDebugLog", false);
                sentryConfig.setFilterDebugLogEnabled(val);
                if (sentry != null) sentry.setFilterDebugEnabled(val);
                configChanged = true;
            }
            if (configJson.has("telegramSendStartPing")) {
                sentryConfig.setTelegramSendStartPing(
                        configJson.optBoolean("telegramSendStartPing", false));
                configChanged = true;
            }
            // Per-tier Telegram filter — persisted in the telegram section
            // of unified config so NotificationGate.shouldTelegram() picks
            // the new value up immediately via forceReload(), instead of
            // waiting for the next camera-daemon restart.
            if (configJson.has("telegramNotices")) {
                com.overdrive.app.telegram.config.UnifiedTelegramConfig.setBoolean(
                        com.overdrive.app.telegram.config.UnifiedTelegramConfig.K_TIER_NOTICES,
                        configJson.optBoolean("telegramNotices", false));
            }
            if (configJson.has("telegramAlerts")) {
                com.overdrive.app.telegram.config.UnifiedTelegramConfig.setBoolean(
                        com.overdrive.app.telegram.config.UnifiedTelegramConfig.K_TIER_ALERTS,
                        configJson.optBoolean("telegramAlerts", true));
            }
            if (configJson.has("telegramCritical")) {
                com.overdrive.app.telegram.config.UnifiedTelegramConfig.setBoolean(
                        com.overdrive.app.telegram.config.UnifiedTelegramConfig.K_TIER_CRITICAL,
                        configJson.optBoolean("telegramCritical", true));
            }
            
            // Per-quadrant ROI polygons
            if (configJson.has("roiPolygons")) {
                try {
                    org.json.JSONObject roiObj = configJson.getJSONObject("roiPolygons");
                    String[] quadrantKeys = {"Q0", "Q1", "Q2", "Q3"};
                    for (int q = 0; q < 4; q++) {
                        if (roiObj.has(quadrantKeys[q])) {
                            org.json.JSONArray polyArr = roiObj.optJSONArray(quadrantKeys[q]);
                            if (polyArr != null && polyArr.length() >= 3) {
                                float[][] polygon = new float[polyArr.length()][2];
                                for (int v = 0; v < polyArr.length(); v++) {
                                    org.json.JSONObject pt = polyArr.getJSONObject(v);
                                    polygon[v][0] = (float) pt.getDouble("x");
                                    polygon[v][1] = (float) pt.getDouble("y");
                                }
                                sentryConfig.setRoiPolygon(q, polygon);
                                // Per-quadrant versions preserve saved polygon rasterization.
                                org.json.JSONObject survCfg = new org.json.JSONObject(
                                        com.overdrive.app.config.UnifiedConfigManager.getSurveillance().toString());
                                String gridVersionKey = "roiGridVersion_" + quadrantKeys[q];
                                survCfg.put(gridVersionKey, configJson.optInt(gridVersionKey,
                                        configJson.optInt("roiGridVersion", 1)));
                                com.overdrive.app.config.UnifiedConfigManager.setSurveillance(survCfg);
                                // Only apply to C++ if ROI is enabled for this quadrant
                                if (sentryConfig.isRoiEnabled(q) && sentry != null) {
                                    sentry.applyQuadrantRoi(q, polygon);
                                }
                            } else if (polyArr == null) {
                                // Explicit null = clear polygon data
                                sentryConfig.clearRoi(q);
                                if (sentry != null) sentry.clearQuadrantRoi(q);
                            }
                        }
                    }
                    configChanged = true;
                } catch (Exception e) {
                    CameraDaemon.log("ROI parse error: " + e.getMessage());
                }
            }
            
            // Per-quadrant ROI enabled/disabled toggle (separate from polygon/block data).
            // Handles BOTH storage modes:
            //   - polygon ROI: re-apply the persisted polygon on enable.
            //   - block-tap ROI: the mask lives in unified config; on disable we must
            //     clear the unified-config roiEnabled_* flag too, otherwise the
            //     engine's applyEffectiveRoi() (which reads unified config) would
            //     revive the just-disabled zone on the setConfig() re-apply below.
            {
                String[] quadrantKeys = {"Q0", "Q1", "Q2", "Q3"};
                for (int q = 0; q < 4; q++) {
                    String enabledKey = "roiEnabled_" + quadrantKeys[q];
                    if (configJson.has(enabledKey)) {
                        boolean enabled = configJson.optBoolean(enabledKey, false);
                        if (enabled && sentryConfig.getRoiPolygon(q) != null) {
                            // Enable polygon ROI — apply the persisted polygon to C++
                            sentryConfig.setRoiEnabled(q, true);
                            if (sentry != null) sentry.applyQuadrantRoi(q, sentryConfig.getRoiPolygon(q));
                        } else if (!enabled) {
                            // Disable ROI — clear C++ mask, keep polygon data in config,
                            // and mirror the disable into unified config so the block-tap
                            // mask is not revived by the engine's config re-apply.
                            sentryConfig.setRoiEnabled(q, false);
                            if (sentry != null) sentry.clearQuadrantRoi(q);
                            try {
                                org.json.JSONObject survCfg = new org.json.JSONObject(
                                    com.overdrive.app.config.UnifiedConfigManager.getSurveillance().toString());
                                survCfg.put(enabledKey, false);
                                com.overdrive.app.config.UnifiedConfigManager.setSurveillance(survCfg);
                            } catch (Exception e) {
                                CameraDaemon.log("ROI disable persist failed Q" + q + ": " + e.getMessage());
                            }
                        } else {
                            // enabled==true but no polygon: a block-tap ROI is being
                            // enabled. The roiBlocks_* handler below carries the mask and
                            // its own enable flag; just record the intent on sentryConfig.
                            sentryConfig.setRoiEnabled(q, true);
                        }
                        configChanged = true;
                    }
                }
            }
            
            // Direct block mask per quadrant (from block-tap UI)
            // Accept current full-height masks and migrate legacy 70-cell clients.
            {
                String[] quadrantKeys = {"Q0", "Q1", "Q2", "Q3"};
                for (int q = 0; q < 4; q++) {
                    String blocksKey = "roiBlocks_" + quadrantKeys[q];
                    if (configJson.has(blocksKey)) {
                        org.json.JSONArray arr = configJson.optJSONArray(blocksKey);
                        byte[] blockMask = MotionPipelineV2.roiMaskFromJson(arr);
                        if (blockMask != null) {
                            boolean anyActive = false;
                            for (byte enabledBlock : blockMask) {
                                if (enabledBlock != 0) anyActive = true;
                            }
                            if (anyActive) {
                                sentryConfig.setRoiEnabled(q, true);
                                // Store block mask as a synthetic polygon (not used, blocks are direct)
                                // Apply directly to C++ via JNI
                                try {
                                    com.overdrive.app.surveillance.NativeMotion.setQuadrantRoi(
                                            q, MotionPipelineV2.toNativeRoiMask(blockMask));
                                    CameraDaemon.log("ROI blocks applied to Q" + q + " via direct mask");
                                } catch (Exception e) {
                                    CameraDaemon.log("ROI blocks apply failed Q" + q + ": " + e.getMessage());
                                }
                            } else {
                                sentryConfig.setRoiEnabled(q, false);
                                if (sentry != null) sentry.clearQuadrantRoi(q);
                            }
                            // Persist the block array in unified config
                            try {
                                org.json.JSONObject survCfg = new org.json.JSONObject(
                                        com.overdrive.app.config.UnifiedConfigManager.getSurveillance().toString());
                                survCfg.put(blocksKey, MotionPipelineV2.roiMaskToJson(blockMask));
                                survCfg.put("roiEnabled_" + quadrantKeys[q], anyActive);
                                com.overdrive.app.config.UnifiedConfigManager.setSurveillance(survCfg);
                            } catch (Exception e) {
                                CameraDaemon.log("ROI blocks persist failed: " + e.getMessage());
                            }
                            configChanged = true;
                        }
                    }
                }
            }
            
            // Surveillance schedule
            if (configJson.has("scheduleEnabled") || configJson.has("scheduleRules")) {
                try {
                    com.overdrive.app.surveillance.SurveillanceSchedule schedule = sentryConfig.getSchedule();
                    if (configJson.has("scheduleEnabled")) {
                        schedule.setEnabled(configJson.optBoolean("scheduleEnabled", false));
                    }
                    if (configJson.has("scheduleRules")) {
                        schedule.getRules().clear();
                        org.json.JSONArray rulesArr = configJson.getJSONArray("scheduleRules");
                        for (int i = 0; i < rulesArr.length(); i++) {
                            com.overdrive.app.surveillance.SurveillanceSchedule.Rule rule =
                                com.overdrive.app.surveillance.SurveillanceSchedule.Rule.fromJson(rulesArr.getJSONObject(i));
                            if (rule != null) schedule.getRules().add(rule);
                        }
                    }
                    // Persist schedule to unified config
                    org.json.JSONObject survConfig = new org.json.JSONObject(
                            com.overdrive.app.config.UnifiedConfigManager.getSurveillance().toString());
                    org.json.JSONObject scheduleJson = schedule.toJson();
                    survConfig.put("scheduleEnabled", scheduleJson.optBoolean("scheduleEnabled", false));
                    survConfig.put("scheduleRules", scheduleJson.optJSONArray("scheduleRules"));
                    com.overdrive.app.config.UnifiedConfigManager.setSurveillance(survConfig);
                    CameraDaemon.log("Schedule updated: " + schedule.getSummary());
                    configChanged = true;
                    
                    // IMMEDIATE ENFORCEMENT: If surveillance is currently active and the
                    // new schedule says we're outside the window, stop it now. Don't wait
                    // for the 5-minute periodic checker.
                    // Conversely, if surveillance is inactive and the schedule now allows it,
                    // start it (respecting safe zone and other gates).
                    if (schedule.isEnabled()) {
                        boolean withinWindow = schedule.isActiveNow();
                        boolean currentlyActive = sentry != null && sentry.isActive();
                        
                        if (!withinWindow && currentlyActive) {
                            CameraDaemon.log("SCHEDULE: Immediately stopping surveillance (outside new schedule window)");
                            CameraDaemon.disableSurveillance();
                        } else if (withinWindow && !currentlyActive 
                                && !com.overdrive.app.monitor.AccMonitor.isAccOn()
                                && !CameraDaemon.isSafeZoneSuppressed()) {
                            CameraDaemon.log("SCHEDULE: Immediately enabling surveillance (within new schedule window)");
                            CameraDaemon.enableSurveillance();
                        }
                    } else {
                        // Schedule just disabled — if surveillance was suppressed by schedule,
                        // resume it now (respecting safe zone and ACC state)
                        boolean currentlyActive = sentry != null && sentry.isActive();
                        if (!currentlyActive 
                                && !com.overdrive.app.monitor.AccMonitor.isAccOn()
                                && !CameraDaemon.isSafeZoneSuppressed()
                                && com.overdrive.app.config.UnifiedConfigManager.isSurveillanceEnabled()) {
                            CameraDaemon.log("SCHEDULE: Disabled — resuming surveillance immediately");
                            CameraDaemon.enableSurveillance();
                        }
                    }
                } catch (Exception e) {
                    CameraDaemon.log("Schedule parse error: " + e.getMessage());
                }
            }
            
            // Manual camera ID override. Persists into the same `camera`
            // section keys the new resolver reads (probedCameraId,
            // probedSurfaceMode, probedWidth, probedHeight, probedAndValidated,
            // manualOverride), with width/height pulled from the resolved
            // profile so a Tang override keeps Tang's 720 height, not Seal's 960.
            //
            // Surfaces save failures back to the caller — UnifiedConfigManager
            // can return false on this device when the app UID can't write
            // /data/local/tmp/overdrive_config.json (EACCES). Previously we
            // swallowed the failure and still answered success, leaving the
            // dialog reporting "saved" while the disk record was unchanged.
            // Also writes the manualOverride keys + camera section atomically
            // via UnifiedConfigManager.updateSection so a partial write can't
            // leave the resolver reading inconsistent state.
            if (configJson.has("manualCameraId")) {
                if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_manual_camera_id_dilink5"));
                    return;
                }
                int camId = configJson.optInt("manualCameraId", -1);
                if (camId >= 0 && camId <= 5) {
                    if (!com.overdrive.app.camera.CameraConfigResolver
                            .isManualPanoCameraIdAllowed(camId)) {
                        HttpResponse.sendJsonError(out,
                            Messages.get("errors.surveillance_dilink4_manual_id_locked"));
                        return;
                    }
                    com.overdrive.app.camera.ResolvedCameraConfig resolvedCamera =
                        com.overdrive.app.camera.CameraConfigResolver.resolve();
                    org.json.JSONObject camCfg = new org.json.JSONObject();
                    try {
                        camCfg.put("probedCameraId", camId);
                        camCfg.put("probedSurfaceMode", resolvedCamera.getPanoSurfaceMode());
                        camCfg.put("probedWidth", resolvedCamera.getPanoWidth());
                        camCfg.put("probedHeight", resolvedCamera.getPanoHeight());
                        camCfg.put("probedAndValidated", true);
                        camCfg.put("fallbackFromProbe", false);
                        camCfg.put("manualOverride", true);
                    } catch (org.json.JSONException je) {
                        HttpResponse.sendJsonError(out, "Failed to build camera config: " + je.getMessage());
                        return;
                    }
                    boolean saved = com.overdrive.app.config.UnifiedConfigManager
                        .updateSection("camera", camCfg);
                    if (!saved) {
                        CameraDaemon.log("Failed to persist manual camera ID " + camId
                            + " — UnifiedConfigManager.updateSection returned false");
                        HttpResponse.sendJsonError(out,
                            Messages.get("errors.surveillance_camera_config_persist_failed"));
                        return;
                    }
                    CameraDaemon.log("Manual camera ID set: " + camId
                        + " (will take effect on next pipeline init)");
                    configChanged = true;
                } else {
                    HttpResponse.sendJsonError(out,
                        "manualCameraId must be in range 0..5, got " + camId);
                    return;
                }
            }
            // Decoupled encoder lane opt-in (camera.decoupledEncoderLane) —
            // the native-AVM reverse-camera starvation fix. Persist-only:
            // PanoramicCameraGpu reads the flag once at construction (USE_*
            // selector pattern), so it goes live on the next camera restart.
            // Accepted on every platform because the pipeline hard-gates the
            // flag off outside the legacy ImageReader path — persisting it on
            // DiLink 4/5 is inert by construction, and rejecting it here
            // would only complicate fleet config pushes.
            if (configJson.has("decoupledEncoderLane")) {
                boolean laneEnabled = configJson.optBoolean("decoupledEncoderLane", false);
                boolean laneSaved = com.overdrive.app.camera.CameraConfigResolver
                    .saveDecoupledEncoderLane(laneEnabled);
                if (!laneSaved) {
                    CameraDaemon.log("Failed to persist decoupledEncoderLane="
                        + laneEnabled
                        + " — UnifiedConfigManager.updateSection returned false");
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_camera_config_persist_failed"));
                    return;
                }
                CameraDaemon.log("decoupledEncoderLane set to " + laneEnabled
                    + " (legacy path only; takes effect on next camera restart)");
                configChanged = true;
            }
            // Recording engine: "cpu" / "gpu"; anything else = platform default.
            // Like the app's Camera Mapping switch, a change that flips the engine in
            // effect restarts the camera service (trip-safe) once the reply is sent:
            // the camera reader and encoder are chosen when the camera opens.
            if (configJson.has("recordingEngine")) {
                String engine = com.overdrive.app.surveillance.RecordingEngine
                    .normalize(configJson.optString("recordingEngine", ""));
                boolean wasCpu = com.overdrive.app.surveillance.RecordingEngine.prefersCpu();
                if (!com.overdrive.app.camera.CameraConfigResolver.saveRecordingEngineMode(engine)) {
                    CameraDaemon.log("Failed to persist recordingEngine=" + engine);
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_camera_config_persist_failed"));
                    return;
                }
                engineRestart = com.overdrive.app.surveillance.RecordingEngine.prefersCpu() != wasCpu;
                CameraDaemon.log("recordingEngine set to " + (engine.isEmpty() ? "auto" : engine)
                    + (engineRestart ? " (restarting the camera service)" : " (no change in effect)"));
                configChanged = true;
            }
            if (configJson.has("clearManualCameraId")
                    && configJson.optBoolean("clearManualCameraId", false)) {
                if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_manual_camera_id_dilink5"));
                    return;
                }
                com.overdrive.app.camera.ResolvedCameraConfig resolvedCamera =
                    com.overdrive.app.camera.CameraConfigResolver.resolve();
                org.json.JSONObject camCfg = new org.json.JSONObject();
                try {
                    camCfg.put("probedCameraId", -1);
                    camCfg.put("probedSurfaceMode", -1);
                    camCfg.put("probedWidth", resolvedCamera.getPanoWidth());
                    camCfg.put("probedHeight", resolvedCamera.getPanoHeight());
                    camCfg.put("probedAndValidated", false);
                    camCfg.put("fallbackFromProbe", false);
                    camCfg.put("manualOverride", false);
                } catch (org.json.JSONException je) {
                    HttpResponse.sendJsonError(out, "Failed to build camera config: " + je.getMessage());
                    return;
                }
                boolean saved = com.overdrive.app.config.UnifiedConfigManager
                    .updateSection("camera", camCfg);
                if (!saved) {
                    CameraDaemon.log("Failed to clear manual camera ID — "
                        + "UnifiedConfigManager.updateSection returned false");
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_camera_config_persist_failed"));
                    return;
                }
                CameraDaemon.log("Manual camera ID cleared — will auto-detect on next pipeline init");
                configChanged = true;
            }

            // DiLink 4 compatibility options. Passive APA mode leaves preview
            // port 0 untouched and suppresses all panorama viewpoint writes;
            // the red mask remains a cosmetic fallback for baked-in chrome.
            if (configJson.has("dilink4PassiveApaMode")
                    || configJson.has("dilink4RedMask")) {
                if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                    HttpResponse.sendJsonError(out,
                        "DiLink 4 camera options are unavailable in DiLink 5 mode");
                    return;
                }
                org.json.JSONObject camCfg = new org.json.JSONObject();
                try {
                    if (configJson.has("dilink4PassiveApaMode")) {
                        camCfg.put("dilink4PassiveApaMode",
                            configJson.optBoolean("dilink4PassiveApaMode", false));
                    }
                    if (configJson.has("dilink4RedMask")) {
                        camCfg.put("dilink4RedMask",
                            configJson.optBoolean("dilink4RedMask", false));
                    }
                } catch (org.json.JSONException je) {
                    HttpResponse.sendJsonError(out, "Failed to build camera config: " + je.getMessage());
                    return;
                }
                boolean saved = com.overdrive.app.config.UnifiedConfigManager
                    .updateSection("camera", camCfg);
                if (!saved) {
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_dilink4_options_persist_failed"));
                    return;
                }
                CameraDaemon.log("DiLink 4 compatibility options updated: " + camCfg);
                configChanged = true;
            }

            // Camera ingestion mode: legacy, DiLink 4 SurfaceTexture, or
            // DiLink 5 native QCarCam. Persisted under camera.cameraMode and read by
            // PanoramicCameraGpu / GpuSurveillancePipeline at init. Save
            // triggers the same prepare-restart flow as a manual cam-id
            // change so the new mode takes effect.
            if (configJson.has("cameraMode")) {
                String mode = configJson.optString("cameraMode", "default")
                    .toLowerCase(java.util.Locale.US);
                if (com.overdrive.app.camera.camera2.Camera2Platform.isMode(mode)) {
                    mode = com.overdrive.app.camera.camera2.Camera2Platform.MODE;
                } else if (com.overdrive.app.camera.AvmSurfaceTexturePlatform.isMode(mode)) {
                    mode = com.overdrive.app.camera.AvmSurfaceTexturePlatform.MODE;
                } else
                if (!"default".equals(mode)
                        && !"dilink4".equals(mode)
                        && !"dilink5".equals(mode)) {
                    HttpResponse.sendJsonError(out,
                        "cameraMode must be 'default', 'dilink4', 'dilink5', "
                            + "'camera2', or 'surfacetexture', got '"
                            + mode + "'");
                    return;
                }
                org.json.JSONObject camCfg = new org.json.JSONObject();
                try {
                    camCfg.put("cameraMode", mode);
                    if (!"dilink5".equals(mode)) {
                        org.json.JSONObject currentCamera =
                            com.overdrive.app.camera.CameraConfigResolver.getCameraSection();
                        if (com.overdrive.app.camera.CameraProfiles.PROFILE_DILINK5_SEALION7
                                .equalsIgnoreCase(currentCamera.optString(
                                    "cameraProfile", ""))) {
                            camCfg.put("cameraProfile",
                                com.overdrive.app.camera.CameraProfiles.PROFILE_AUTO);
                        }
                    }
                } catch (org.json.JSONException je) {
                    HttpResponse.sendJsonError(out, "Failed to build camera config: " + je.getMessage());
                    return;
                }
                boolean saved = com.overdrive.app.config.UnifiedConfigManager
                    .updateSection("camera", camCfg);
                if (!saved) {
                    CameraDaemon.log("Failed to persist cameraMode=" + mode
                        + " — UnifiedConfigManager.updateSection returned false");
                    HttpResponse.sendJsonError(out,
                        Messages.get("errors.surveillance_camera_mode_persist_failed"));
                    return;
                }
                CameraDaemon.log("Camera ingestion mode set: " + mode
                    + " (will take effect on next daemon restart)");
                configChanged = true;
            }

            if (configChanged) {
                try {
                    // Apply config to the running surveillance engine
                    if (sentry != null) sentry.setConfig(sentryConfig);
                } catch (Exception e) {
                    CameraDaemon.log("Failed to apply config: " + e.getMessage());
                }

                // Persist to disk so settings survive ACC OFF/ON (pipeline.stop()
                // sets initialized=false, and the next start() reloads config from
                // disk via SurveillanceConfigManager.loadConfig() — without this
                // save, every detection/recording field reverts to the last
                // persisted value on the next ACC cycle).
                try {
                    new SurveillanceConfigManager().saveConfig(sentryConfig);
                } catch (Exception e) {
                    CameraDaemon.log("Failed to persist surveillance config: " + e.getMessage());
                }
            }
            
            // Save recording settings (quality tier, codec) to unified config.
            // Accepts both the new `recordingQuality` (ECONOMY..MAX) and the
            // legacy `recordingBitrate` (LOW/MEDIUM/HIGH) for forward compat.
            boolean recordingChanged = false;
            if (configJson.has("recordingQuality") || configJson.has("recordingBitrate") || configJson.has("recordingCodec")) {
                try {
                    JSONObject recording = new JSONObject(
                            com.overdrive.app.config.UnifiedConfigManager.getRecording().toString());
                    String appliedTier = null;
                    if (configJson.has("recordingQuality")) {
                        appliedTier = configJson.optString("recordingQuality", "STANDARD");
                    } else if (configJson.has("recordingBitrate")) {
                        // Legacy path: translate LOW/MEDIUM/HIGH → tier name
                        // and persist under the canonical key.
                        String bitrate = configJson.optString("recordingBitrate", "MEDIUM");
                        switch (bitrate.toUpperCase(java.util.Locale.ROOT)) {
                            case "LOW":    appliedTier = "ECONOMY"; break;
                            case "MEDIUM": appliedTier = "STANDARD"; break;
                            case "HIGH":   appliedTier = "HIGH"; break;
                            default:       appliedTier = "STANDARD"; break;
                        }
                    }
                    if (appliedTier != null) {
                        recording.put("recordingQuality", appliedTier);
                        recording.put("quality", appliedTier);  // mirror for legacy readers
                        recording.remove("bitrate");  // drop stale LOW/MEDIUM/HIGH so cross-channel readers don't see drift
                        recordingChanged = true;
                        try {
                            CameraDaemon.setRecordingQuality(appliedTier);
                        } catch (Exception e) {
                            CameraDaemon.log("Failed to apply recordingQuality to pipeline: " + e.getMessage());
                        }
                        // Keep QualitySettingsApiHandler's static tier in step with
                        // what we just persisted (the IPC path does the same). Its
                        // persistSettings() — run by unrelated codec/streaming saves
                        // — writes that static back to recording.recordingQuality,
                        // so a stale STANDARD there would silently revert this save
                        // and the next daemon boot would size its encoder (and the
                        // shared replay ring) for the wrong bitrate.
                        HttpServer.setRecordingBitrateStatic(appliedTier);
                    }
                    if (configJson.has("recordingCodec")) {
                        String codec = configJson.optString("recordingCodec", "H264");
                        recording.put("codec", codec);
                        recordingChanged = true;
                        // Apply to running pipeline (will take effect on next recording)
                        try {
                            CameraDaemon.setRecordingCodec(codec);
                        } catch (Exception e) {
                            CameraDaemon.log("Failed to apply codec to pipeline: " + e.getMessage());
                        }
                        // Same static sync as the tier above, for the codec mirror.
                        HttpServer.setRecordingCodecStatic(codec);
                    }
                    if (recordingChanged) {
                        com.overdrive.app.config.UnifiedConfigManager.setRecording(recording);
                        CameraDaemon.log("Recording settings saved: recordingQuality="
                                + recording.optString("recordingQuality")
                                + ", codec=" + recording.optString("codec"));
                    }
                } catch (Exception e) {
                    CameraDaemon.log("Failed to save recording settings: " + e.getMessage());
                }
            }

            if (reconcileOperatingMode) {
                CameraDaemon.reconcileOperatingModeForCurrentAccState();
            }
            if (reconcileDi5CloudKeepAlive) {
                CameraDaemon.reconcileDi5CloudKeepAliveFromConfig();
            }
            
            if (engineRestart) {
                HttpResponse.sendJson(out, "{\"success\":true,\"restarting\":true}");
                restartForRecordingEngine();
            } else {
                HttpResponse.sendJsonSuccess(out);
            }
            
        } catch (Exception e) {
            CameraDaemon.log("Error applying surveillance config: " + e.getMessage());
            HttpResponse.sendJsonError(out, e.getMessage());
        }
    }
    
    private static void handleEnable(OutputStream out) throws Exception {
        // SOTA: Only persist the preference. Surveillance should only activate on ACC OFF.
        // Starting motion detection while driving wastes CPU/GPU and is meaningless.
        //
        // The persist result is LOAD-BEARING, not advisory: the ACC-OFF arm
        // dispatch re-reads the persisted flag, so a failed write (EACCES on
        // app-UID writes is the common case here) means surveillance will NOT
        // arm on the next park. Reporting success there is what makes an
        // automation look like it ran while nothing was ever armed.
        if (!com.overdrive.app.config.UnifiedConfigManager.setSurveillanceEnabled(true)) {
            CameraDaemon.log("Failed to persist surveillanceEnabled=true — surveillance will NOT arm on next ACC OFF");
            HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_persist_failed"));
            return;
        }

        // Only actually start surveillance if ACC is currently OFF (sentry mode)
        boolean accIsOn = com.overdrive.app.monitor.AccMonitor.isAccOn();
        if (!accIsOn) {
            CameraDaemon.enableSurveillance();   // fires OEM recalc internally
        } else {
            CameraDaemon.log("Surveillance preference saved — will activate on next ACC OFF");
            // Even though pano sentry doesn't arm during ACC ON, the OEM
            // resolver reads UnifiedConfigManager.isSurveillanceEnabled()
            // into survSuppressed (negated). Without this recalc, an OEM
            // surv=continuous user who flips master ON while driving would
            // see correct behavior on next ACC OFF only because the ACC OFF
            // dispatch fires another recalc — but the resolver also feeds
            // keepWarmSurv at any reachable ACC OFF transition. Defensive.
            try {
                com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc();
            } catch (Throwable ignored) {}
        }
        // deferred=true means "preference stored, nothing armed yet" — the
        // caller (automation / web toggle / key mapping) can say so instead of
        // reporting a plain success the user reads as "surveillance is on now".
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("deferred", accIsOn || !CameraDaemon.isAccOffAdmitted());
        HttpResponse.sendJson(out, response.toString());
    }

    private static void handleDisable(OutputStream out) throws Exception {
        // Persist first so a slow, already-running enable observes the newer
        // disabled preference and rolls itself back before reporting success.
        if (!com.overdrive.app.config.UnifiedConfigManager.setSurveillanceEnabled(false)) {
            CameraDaemon.log("Failed to persist surveillanceEnabled=false — surveillance may re-arm on next ACC OFF");
            HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_persist_failed"));
            return;
        }
        // ACC-GATED teardown. While ACC is ON no sentry is armed, so
        // disableSurveillance() has nothing to tear down — its only effects are
        // gpuPipeline.disableSurveillance() and clearing the in-memory
        // `surveillanceEnabled` intent field. The pipeline call is the hazard:
        // it forces currentMode IDLE (GpuSurveillancePipeline:3855) and pushes
        // the dashcam layout profile, so an automation firing "surveillance off"
        // mid-drive re-applies the layout under a live CONTINUOUS/DRIVE_MODE
        // recording for no reason. The ACC-ON path already clears the intent
        // field itself, so skipping the whole call here loses nothing.
        boolean accIsOn = com.overdrive.app.monitor.AccMonitor.isAccOn();
        if (!accIsOn) {
            CameraDaemon.disableSurveillance();   // fires OEM recalc internally
        } else {
            // No runtime teardown while driving, but the resolver still needs
            // the newly persisted master state.
            try {
                com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc();
            } catch (Throwable ignored) {}
        }
        JSONObject response = new JSONObject();
        response.put("success", true);
        // Nothing was armed to stop, so the write only affects the next park.
        response.put("deferred", accIsOn);
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * Graceful pre-restart flush. Called by the camera-mapping dialog
     * BEFORE killing the daemon, so the running pipeline finalizes any
     * in-flight recording (writes the MP4 moov atom, flushes the H264
     * circular buffer, closes encoder + EGL surfaces) instead of being
     * SIGKILL'd mid-write.
     *
     * <p>Synchronous: blocks until pipeline.stop() returns. Bounded by the
     * pipeline's own bounded teardown timeline; the caller's read timeout
     * exceeds the daemon's 20-second confirmation window.
     */
    private static void handlePrepareRestart(
            OutputStream out, String body) throws Exception {
        JSONObject request = (body == null || body.trim().isEmpty())
                ? new JSONObject() : new JSONObject(body);
        String restartReason = sanitizeRestartMetadata(
                request.optString("reason", "unspecified"), 80);
        String requestId = sanitizeRestartMetadata(
                request.optString("requestId", ""), 64);
        CameraDaemon.log("prepare-restart: requested reason=" + restartReason
                + (requestId.isEmpty() ? "" : " requestId=" + requestId)
                + " diLink5="
                + com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected());
        // Stop promising new preview work while the durable checkpoint and
        // daemon-wide camera barrier are established below.
        shutdownInProgress = true;
        // CHECKPOINT any in-progress trip before the caller SIGKILLs us. The
        // client's restart flow is prepare-restart + `killall -9`, which never
        // runs the JVM shutdown hook, so the hook's trip finalize is skipped
        // here and the trip would otherwise lose everything buffered since the
        // last periodic flush.
        //
        // Deliberately prepareForProcessRestart(), NOT shutdown(). shutdown() would
        // finalizeActiveTrip() → apply the 60s/0.2km floors → discardTrip() →
        // DELETE the telemetry file, destroying a short trip that previously
        // survived the kill as a recoverable file. It would also flip
        // initialized/enabled false and close the H2 store, which strands trips
        // dead for the rest of the process whenever the caller's SIGKILL fails
        // (the abort-restart endpoint exists precisely because it can).
        // A positive result is mandatory. Reporting success after a timed-out
        // or failed flush lets the caller kill the only process holding the
        // telemetry tail and is indistinguishable from data loss.
        boolean tripCheckpointDurable = true;
        // Carried into the 503 body. Without it every distinct cause below
        // reached the updater as an indistinguishable "HTTP 503".
        String tripCheckpointFailure = null;
        try {
            com.overdrive.app.trips.TripAnalyticsManager tam =
                CameraDaemon.getTripAnalyticsManager();
            if (tam == null || !tam.isInitialized()) {
                tripCheckpointDurable = false;
                // Trip analytics initializes on its own thread while HTTP is
                // already serving, so this is a startup race, not a fault.
                tripCheckpointFailure = "trip analytics is still starting up";
                CameraDaemon.log("prepare-restart: trip manager is not ready");
            } else if (tam.isEnabled()) {
                CameraDaemon.log("prepare-restart: checkpointing active trip before kill");
                // Flush buffered telemetry so the on-disk .jsonl.gz covers
                // everything sampled so far. The trip is left OPEN — next boot
                // rebuilds the row from the file. Best-effort by contract, so
                // there is no verdict to gate the restart on.
                tam.checkpointActiveTrip();
            }
        } catch (Throwable t) {
            CameraDaemon.log("prepare-restart: trip checkpoint failed: " + t.getMessage());
            tripCheckpointDurable = false;
            tripCheckpointFailure = "trip checkpoint threw "
                    + t.getClass().getSimpleName();
        }
        // Force-forward callers (the app update) are killed regardless, so a missing
        // checkpoint must not also cost them the clean camera release.
        boolean allowUncheckpointedTrip =
                request.optBoolean("allowUncheckpointedTrip", false);
        if (!tripCheckpointDurable && allowUncheckpointedTrip) {
            CameraDaemon.log("prepare-restart: " + tripCheckpointFailure
                    + " — releasing cameras anyway (" + restartReason + ")");
        }
        if (!tripCheckpointDurable && !allowUncheckpointedTrip) {
            shutdownInProgress = false;
            JSONObject failure = new JSONObject();
            failure.put("success", false);
            failure.put("error", tripCheckpointFailure != null
                    ? "Active trip could not be durably checkpointed: "
                            + tripCheckpointFailure
                    : "Active trip could not be durably checkpointed");
            // Every cause here clears on its own within a few seconds (spool
            // drain, startup, final flush), so the client should retry.
            failure.put("retryable", true);
            failure.put("retryAfterMs", 1000);
            failure.put("requestId", requestId);
            HttpResponse.sendJson(out, 503, failure.toString());
            return;
        }
        CameraDaemon.log("prepare-restart: stopping all camera consumers");
        boolean pipelinePrepared =
                CameraDaemon.stopAllCamerasForProcessRestart();
        if (!pipelinePrepared) {
            // No trip state to undo: the checkpoint above only flushed
            // telemetry and left the trip open and recording.
            CameraDaemon.abortCameraRestartPreparation();
            shutdownInProgress = false;
            JSONObject failure = new JSONObject();
            failure.put("success", false);
            failure.put("error", "Camera pipeline could not be stopped safely");
            // Deliberately NOT retryable: pipeline.stop() catches its own
            // per-step failures, so reaching here means teardown threw out of
            // the whole block. Retrying that would re-enter stop() on a
            // half-torn-down encoder rather than wait out a transient state.
            failure.put("retryable", false);
            failure.put("requestId", requestId);
            HttpResponse.sendJson(out, 503, failure.toString());
            return;
        }
        JSONObject success = new JSONObject();
        success.put("success", true);
        success.put("requestId", requestId);
        success.put("reason", restartReason);
        success.put("tripCheckpointed", tripCheckpointDurable);
        HttpResponse.sendJson(out, success.toString());
    }

    private static String sanitizeRestartMetadata(String value, int maxLength) {
        if (value == null) return "";
        String clean = value.replaceAll("[^A-Za-z0-9_.:-]", "_");
        if (clean.length() > maxLength) clean = clean.substring(0, maxLength);
        return clean;
    }
    
    /**
     * Returns per-quadrant block confidence data for the motion heatmap overlay.
     * 
     * Response format:
     * {
     *   "quadrants": [
     *     { "id": 0, "name": "front", "enabled": true, "suppressed": false,
     *       "meanLuma": 85.3, "activeBlocks": 2, "confirmedBlocks": 1,
     *       "threatLevel": 2, "confidence": [0.0, 0.0, 0.3, 0.7, ...] },
     *     ...
     *   ],
     *   Pixel geometry is explicit; the final row may be shorter than blockSize.
     * }
     */
    private static void sendHeatmap(OutputStream out) throws Exception {
        GpuSurveillancePipeline gpuPipeline = CameraDaemon.getGpuPipeline();
        
        JSONObject response = new JSONObject();
        int nativeRows = MotionGridGeometry.GRID_ROWS;
        
        // Include current stream view mode so the UI knows whether to draw
        // a 2x2 mosaic heatmap or a single full-frame quadrant heatmap.
        // 0=Mosaic, 1=Front, 2=Right, 3=Rear, 4=Left, -1=No stream
        int viewMode = -1;
        if (gpuPipeline != null) {
            if (gpuPipeline.isStreamingEnabled()) {
                viewMode = gpuPipeline.getStreamViewMode();
            }
            // If not streaming but surveillance is running, report the recording view.
            // Surveillance always records the mosaic, but the heatmap should show
            // all quadrants in a unified layout since there's no visible stream.
            if (viewMode < 0 && gpuPipeline.isSurveillanceMode()) {
                viewMode = 0;  // Mosaic (surveillance records all cameras)
            }
        }
        response.put("viewMode", viewMode);
        
        JSONArray quadrants = new JSONArray();
        // MUST match MotionPipelineV2.QUADRANT_NAMES: Q0=front, Q1=right, Q2=REAR,
        // Q3=LEFT. This array had "left" and "rear" transposed, so the heatmap
        // labelled every Q2 (rear) reading "left" and every Q3 (left) reading
        // "rear" — i.e. enabling the debug heatmap showed motion blocks on the
        // rear camera when the motion was actually on the left one. It was the
        // only place in the codebase with this order (grep: EventTimelineCollector
        // and MotionPipelineV2 both use the canonical one).
        String[] names = MotionPipelineV2.QUADRANT_NAMES;
        
        SurveillanceEngineGpu sentry = (gpuPipeline != null) ? gpuPipeline.getSentry() : null;
        MotionPipelineV2.QuadrantResult[] results = (sentry != null) ? sentry.getV2Results() : null;
        if (results != null && results.length > 0 && results[0] != null) {
            nativeRows = results[0].nativeBlockCount / MotionGridGeometry.GRID_COLS;
        }
        JSONObject grid = motionGridJson(nativeRows);
        response.put("gridCols", MotionGridGeometry.GRID_COLS);
        response.put("gridRows", nativeRows);
        response.put("blockSize", MotionGridGeometry.BLOCK_SIZE);
        response.put("quadrantWidth", MotionGridGeometry.QUADRANT_WIDTH);
        response.put("quadrantHeight", MotionGridGeometry.QUADRANT_HEIGHT);
        response.put("motionGrid", grid);
        
        for (int q = 0; q < 4; q++) {
            JSONObject qObj = new JSONObject();
            qObj.put("id", q);
            qObj.put("name", names[q]);
            
            if (results != null && results[q] != null) {
                qObj.put("enabled", true);
                qObj.put("suppressed", results[q].brightnessSuppressed);
                qObj.put("meanLuma", Math.round(results[q].meanLuma * 10) / 10.0);
                qObj.put("activeBlocks", results[q].activeBlocks);
                qObj.put("confirmedBlocks", results[q].confirmedBlocks);
                qObj.put("threatLevel", results[q].threatLevel);
                qObj.put("componentSize", results[q].componentSize);
                
                // Serialize the validated native count, including legacy libraries.
                JSONArray conf = new JSONArray();
                for (int i = 0; i < results[q].nativeBlockCount; i++) {
                    conf.put(Math.round(results[q].blockConfidence[i] * 100) / 100.0);
                }
                qObj.put("confidence", conf);
            } else {
                qObj.put("enabled", false);
                qObj.put("suppressed", false);
            }
            
            quadrants.put(qObj);
        }
        
        response.put("quadrants", quadrants);
        HttpResponse.sendJson(out, response.toString());
    }

    private static JSONObject motionGridJson(int rows) throws org.json.JSONException {
        JSONObject grid = new JSONObject();
        grid.put("version", MotionGridGeometry.NATIVE_ABI_VERSION);
        grid.put("gridCols", MotionGridGeometry.GRID_COLS);
        grid.put("gridRows", rows);
        grid.put("blockSize", MotionGridGeometry.BLOCK_SIZE);
        grid.put("quadrantWidth", MotionGridGeometry.QUADRANT_WIDTH);
        grid.put("quadrantHeight", MotionGridGeometry.QUADRANT_HEIGHT);
        grid.put("coveredHeight", Math.min(rows * MotionGridGeometry.BLOCK_SIZE,
                MotionGridGeometry.QUADRANT_HEIGHT));
        grid.put("policyRows", MotionGridGeometry.POLICY_ROWS);
        return grid;
    }
    
    /**
     * Returns recent filter debug log entries.
     * Ring buffer of the last 100 filter decisions (newest first).
     */
    private static void sendFilterLog(OutputStream out) throws Exception {
        GpuSurveillancePipeline gpuPipeline = CameraDaemon.getGpuPipeline();
        SurveillanceEngineGpu sentry = (gpuPipeline != null) ? gpuPipeline.getSentry() : null;
        
        JSONObject response = new JSONObject();
        JSONArray entries = new JSONArray();
        
        if (sentry != null) {
            String[] logEntries = sentry.getFilterLogEntries();
            for (String entry : logEntries) {
                if (entry != null) entries.put(entry);
            }
        }
        
        response.put("entries", entries);
        response.put("count", entries.length());
        HttpResponse.sendJson(out, response.toString());
    }
    
    /**
     * Serves a JPEG snapshot of a specific camera quadrant for the ROI drawing UI.
     * 
     * Strategy:
     * 1. Try live mosaic frame from surveillance engine (available when sentry is running)
     * 2. Fall back to extracting a frame from the most recent event video on disk
     */
    private static void sendQuadrantSnapshot(OutputStream out, int quadrant) throws Exception {
        if (quadrant < 0 || quadrant > 3) {
            HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_invalid_quadrant_with_id", quadrant));
            return;
        }
        
        // Try live mosaic frame first
        byte[] mosaicRgb = null;
        GpuSurveillancePipeline gpuPipeline = CameraDaemon.getGpuPipeline();
        if (gpuPipeline != null && gpuPipeline.getSentry() != null) {
            mosaicRgb = gpuPipeline.getSentry().getLatestMosaicFrame();
        }
        
        if (mosaicRgb != null) {
            // Live frame available — crop quadrant from 640x480 mosaic
            sendQuadrantFromMosaic(out, mosaicRgb, quadrant, 640, 480);
            return;
        }
        
        // Fallback: extract frame from most recent event video on disk
        android.graphics.Bitmap frameBitmap = getFrameFromLatestEvent();
        if (frameBitmap != null) {
            try {
                // Event videos are mosaic (all 4 cameras) — crop the quadrant
                int fullW = frameBitmap.getWidth();
                int fullH = frameBitmap.getHeight();
                int qW = fullW / 2;
                int qH = fullH / 2;
                int startX = (quadrant % 2) * qW;
                int startY = (quadrant / 2) * qH;
                
                android.graphics.Bitmap cropped = android.graphics.Bitmap.createBitmap(
                        frameBitmap, startX, startY, qW, qH);
                
                java.io.ByteArrayOutputStream jpegOut = new java.io.ByteArrayOutputStream();
                cropped.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, jpegOut);
                if (cropped != frameBitmap) cropped.recycle();
                frameBitmap.recycle();
                
                byte[] jpegBytes = jpegOut.toByteArray();
                String header = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: " + jpegBytes.length + "\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "\r\n";
                out.write(header.getBytes());
                out.write(jpegBytes);
                out.flush();
            } catch (Exception e) {
                frameBitmap.recycle();
                HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_event_frame_failed_with_detail", e.getMessage()));
            }
            return;
        }
        
        HttpResponse.sendJsonError(out, Messages.get("errors.surveillance_no_frame_available"));
    }
    
    /**
     * Crops a quadrant from a raw RGB mosaic byte array and sends as JPEG.
     */
    private static void sendQuadrantFromMosaic(OutputStream out, byte[] mosaicRgb, int quadrant, int mosaicW, int mosaicH) throws Exception {
        int qW = mosaicW / 2, qH = mosaicH / 2;
        int startX = (quadrant % 2) * qW;
        int startY = (quadrant / 2) * qH;
        
        int[] pixels = new int[qW * qH];
        for (int y = 0; y < qH; y++) {
            for (int x = 0; x < qW; x++) {
                int srcIdx = ((startY + y) * mosaicW + (startX + x)) * 3;
                if (srcIdx + 2 < mosaicRgb.length) {
                    int r = mosaicRgb[srcIdx] & 0xFF;
                    int g = mosaicRgb[srcIdx + 1] & 0xFF;
                    int b = mosaicRgb[srcIdx + 2] & 0xFF;
                    pixels[y * qW + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
        }
        
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(
                pixels, qW, qH, android.graphics.Bitmap.Config.ARGB_8888);
        
        java.io.ByteArrayOutputStream jpegOut = new java.io.ByteArrayOutputStream();
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, jpegOut);
        bitmap.recycle();
        
        byte[] jpegBytes = jpegOut.toByteArray();
        String header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: " + jpegBytes.length + "\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "\r\n";
        out.write(header.getBytes());
        out.write(jpegBytes);
        out.flush();
    }
    
    /**
     * Extracts a frame from the most recent event video in the surveillance directory.
     * Returns a Bitmap or null if no events exist.
     */
    private static android.graphics.Bitmap getFrameFromLatestEvent() {
        try {
            com.overdrive.app.storage.StorageManager storage = com.overdrive.app.storage.StorageManager.getInstance();
            java.io.File survDir = storage.getSurveillanceDir();
            if (survDir == null || !RemovableStorageFs.exists(survDir)) return null;
            
            java.io.File[] events = RemovableStorageFs.listFiles(survDir, (dir, name) -> 
                    name.startsWith("event_") && name.endsWith(".mp4"));
            if (events == null || events.length == 0) return null;
            
            // Sort by name descending (newest first — filenames contain timestamp)
            java.util.Arrays.sort(events, (a, b) -> b.getName().compareTo(a.getName()));
            
            // Try the most recent file (fall back to next if extraction fails).
            for (int i = 0; i < Math.min(3, events.length); i++) {
                android.media.MediaMetadataRetriever retriever = new android.media.MediaMetadataRetriever();
                try (java.io.FileInputStream fis = RemovableStorageFs.openInput(events[i])) {
                    if (RemovableStorageFs.needsMediaDataSource(events[i])) RemovableStorageFs.setDataSource(retriever, events[i]);
                    else retriever.setDataSource(fis.getFD());
                    android.graphics.Bitmap frame = retriever.getFrameAtTime(
                            1000000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    if (frame == null) {
                        frame = retriever.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    }
                    if (frame != null) {
                        return com.overdrive.app.surveillance.LensTag.dewarpFrameForClip(frame, events[i]);
                    }
                } catch (Exception e) {
                    // Try next file
                } finally {
                    try { retriever.release(); } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            // Storage not available
        }
        return null;
    }

    // ==================== Camera-preview cold-start single-flight ====================
    //
    // The camera-mapping dialog renders preview tiles in sequence (Prev/Next
    // navigation, ~2s polling cadence). Without coordination, each unmapped-
    // pipeline request would call gpuPipeline.start(false) + Thread.sleep on
    // the HTTP worker; multiple in-flight requests stacked starts and burned
    // 6+ seconds of HTTP-thread time per dialog open.
    //
    // Single-flight gate — first request triggers an async start on a
    // dedicated executor and returns 503 Retry-After=2s. Subsequent requests
    // also return 503 until the pipeline is up. No HTTP worker ever blocks on
    // a HAL warm-up.
    private static final java.util.concurrent.atomic.AtomicBoolean coldStartInProgress =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final long CAMERA_PREVIEW_START_WAIT_MS = 60_000L;
    private static final long CAMERA_PREVIEW_IDLE_LEASE_MS = 30_000L;
    private static final long CAMERA_PREVIEW_WATCHDOG_POLL_MS = 250L;
    private static final Object cameraPreviewLeaseLock = new Object();
    private static long lastCameraPreviewRequestElapsedMs = Long.MIN_VALUE;
    private static final Object cameraPreviewWatchdogLock = new Object();
    private static long cameraPreviewWatchdogRequestSequence;
    private static GpuSurveillancePipeline cameraPreviewWatchdogPipeline;
    private static boolean cameraPreviewWatchdogWorkerRunning;
    private static long cameraPreviewWatchdogRelinquishedSequence =
        Long.MIN_VALUE;
    // Set by prepare-restart to mark the daemon as "shutting down for a
    // restart that the dialog is about to SIGKILL through". When true,
    // requestColdStartAsync returns false → sendCameraPreview falls through
    // to "Preview unavailable" instead of looping the dialog on 503 while
    // the daemon dies. The flag isn't cleared on this daemon (the kill is
    // imminent); the relaunched JVM resets it naturally.
    private static volatile boolean shutdownInProgress = false;
    private static final java.util.concurrent.ExecutorService coldStartExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "CameraPreviewColdStart");
            t.setDaemon(true);
            return t;
        });

    private static boolean requestColdStartAsync(GpuSurveillancePipeline pipeline) {
        if (pipeline == null) return false;
        // If a shutdown is in flight, do not promise the dialog that
        // warming-up will eventually serve a frame — the daemon is about
        // to die. Tell sendCameraPreview to send "Preview unavailable" so
        // the dialog stops polling.
        if (shutdownInProgress) return false;
        // CAS: if another cold-start is already in flight, that's fine —
        // the existing executor task will finish and serve subsequent
        // requests. Tell caller to send 503 retry.
        if (!coldStartInProgress.compareAndSet(false, true)) return true;
        final long cameraStartEpoch = CameraDaemon.captureCameraStartEpoch();
        try {
            coldStartExecutor.execute(() -> {
                try {
                    if (shutdownInProgress
                            || !CameraDaemon.isCameraStartEpochCurrent(
                                cameraStartEpoch)
                            || CameraDaemon.isProcessRestartPending()) {
                        return;
                    }
                    CameraDaemon.log("camera-preview: cold-starting pipeline "
                        + "(single-flight)");
                    pipeline.start(false, cameraStartEpoch);
                } catch (Throwable e) {
                    CameraDaemon.log("camera-preview cold start failed: "
                        + e.getMessage());
                } finally {
                    coldStartInProgress.set(false);
                }
            });
            armCameraPreviewOrphanWatchdog(pipeline);
        } catch (Throwable scheduleFailure) {
            coldStartInProgress.set(false);
            CameraDaemon.log("camera-preview cold start scheduling failed: "
                + scheduleFailure.getMessage());
            return false;
        }
        return true;
    }

    private static void noteCameraPreviewRequest() {
        synchronized (cameraPreviewLeaseLock) {
            lastCameraPreviewRequestElapsedMs =
                android.os.SystemClock.elapsedRealtime();
        }
    }

    /**
     * Stops only a pipeline that this diagnostics preview cold-started and
     * that no real camera owner adopted. Every preview request refreshes a
     * short monotonic lease; the final stop claim is serialized against lease
     * refresh so a newly-arrived preview cannot be torn down underneath.
     */
    private static void armCameraPreviewOrphanWatchdog(
            GpuSurveillancePipeline pipeline) {
        if (pipeline == null) return;
        synchronized (cameraPreviewWatchdogLock) {
            cameraPreviewWatchdogPipeline = pipeline;
            cameraPreviewWatchdogRequestSequence++;
            if (cameraPreviewWatchdogWorkerRunning) return;
            cameraPreviewWatchdogWorkerRunning = true;

            Thread watchdog = new Thread(
                SurveillanceApiHandler::runCameraPreviewWatchdogLoop,
                "CameraPreviewOrphanWatchdog");
            watchdog.setDaemon(true);
            try {
                watchdog.start();
            } catch (Throwable startFailure) {
                cameraPreviewWatchdogWorkerRunning = false;
                CameraDaemon.log(
                    "camera-preview orphan watchdog could not start: "
                        + startFailure.getMessage());
            }
        }
    }

    private static void runCameraPreviewWatchdogLoop() {
        while (true) {
            final long requestSequence;
            final GpuSurveillancePipeline pipeline;
            synchronized (cameraPreviewWatchdogLock) {
                requestSequence = cameraPreviewWatchdogRequestSequence;
                pipeline = cameraPreviewWatchdogPipeline;
            }
            try {
                runCameraPreviewWatchdog(pipeline, requestSequence);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                CameraDaemon.log("camera-preview orphan watchdog failed: "
                    + t.getMessage());
            }
            GpuSurveillancePipeline releasedPipeline = null;
            synchronized (cameraPreviewWatchdogLock) {
                if (requestSequence
                        == cameraPreviewWatchdogRequestSequence) {
                    cameraPreviewWatchdogWorkerRunning = false;
                    releasedPipeline = cameraPreviewWatchdogPipeline;
                    cameraPreviewWatchdogPipeline = null;
                } else {
                    continue;
                }
            }
            try {
                if (releasedPipeline != null) {
                    releasedPipeline.auditOwnerlessPipelineAfterExternalRelease(
                        "diagnostics preview lease ended");
                }
            } catch (Throwable t) {
                CameraDaemon.log(
                    "camera-preview lease-end owner audit failed: "
                        + t.getMessage());
            }
            return;
        }
    }

    private static boolean isCameraPreviewWatchdogRequestCurrent(
            GpuSurveillancePipeline pipeline, long requestSequence) {
        synchronized (cameraPreviewWatchdogLock) {
            return cameraPreviewWatchdogWorkerRunning
                    && pipeline == cameraPreviewWatchdogPipeline
                    && requestSequence
                        == cameraPreviewWatchdogRequestSequence;
        }
    }

    /**
     * Short diagnostics-preview lease exposed to the pipeline's centralized
     * owner verdict. Requests refresh its monotonic deadline separately under
     * cameraPreviewLeaseLock.
     */
    public static boolean hasActiveCameraPreviewLeaseOwner(
            GpuSurveillancePipeline pipeline) {
        synchronized (cameraPreviewWatchdogLock) {
            return cameraPreviewWatchdogWorkerRunning
                    && pipeline != null
                    && pipeline == cameraPreviewWatchdogPipeline
                    && cameraPreviewWatchdogRelinquishedSequence
                        != cameraPreviewWatchdogRequestSequence;
        }
    }

    private static boolean relinquishCameraPreviewLeaseOwner(
            GpuSurveillancePipeline pipeline, long requestSequence) {
        synchronized (cameraPreviewWatchdogLock) {
            if (!cameraPreviewWatchdogWorkerRunning
                    || pipeline != cameraPreviewWatchdogPipeline
                    || requestSequence
                        != cameraPreviewWatchdogRequestSequence) {
                return false;
            }
            cameraPreviewWatchdogRelinquishedSequence = requestSequence;
            return true;
        }
    }

    private static void runCameraPreviewWatchdog(
            GpuSurveillancePipeline pipeline, long requestSequence)
            throws InterruptedException {
        if (pipeline == null) return;
        long startDeadline = android.os.SystemClock.elapsedRealtime()
            + CAMERA_PREVIEW_START_WAIT_MS;
        while (isCameraPreviewWatchdogRequestCurrent(
                    pipeline, requestSequence)
                && !pipeline.isRunning()
                && !shutdownInProgress
                && !CameraDaemon.isProcessRestartPending()
                && android.os.SystemClock.elapsedRealtime()
                    < startDeadline) {
            Thread.sleep(CAMERA_PREVIEW_WATCHDOG_POLL_MS);
        }
        if (!isCameraPreviewWatchdogRequestCurrent(
                    pipeline, requestSequence)
                || !pipeline.isRunning()
                || shutdownInProgress
                || CameraDaemon.isProcessRestartPending()) {
            return;
        }

        long generation = pipeline.getLifecycleGeneration();
        while (isCameraPreviewWatchdogRequestCurrent(
                pipeline, requestSequence)) {
            if (!pipeline.isRunning()
                    || pipeline.getLifecycleGeneration() != generation
                    || shutdownInProgress
                    || CameraDaemon.isProcessRestartPending()) {
                return;
            }
            long remaining;
            synchronized (cameraPreviewLeaseLock) {
                remaining = lastCameraPreviewRequestElapsedMs
                    + CAMERA_PREVIEW_IDLE_LEASE_MS
                    - android.os.SystemClock.elapsedRealtime();
            }
            if (remaining <= 0L) break;
            Thread.sleep(Math.min(
                CAMERA_PREVIEW_WATCHDOG_POLL_MS, remaining));
        }

        if (!isCameraPreviewWatchdogRequestCurrent(
                pipeline, requestSequence)) {
            return;
        }
        synchronized (cameraPreviewLeaseLock) {
            long idleFor =
                android.os.SystemClock.elapsedRealtime()
                    - lastCameraPreviewRequestElapsedMs;
            if (idleFor < CAMERA_PREVIEW_IDLE_LEASE_MS
                    || !isCameraPreviewWatchdogRequestCurrent(
                        pipeline, requestSequence)
                    || !pipeline.isRunning()
                    || pipeline.getLifecycleGeneration() != generation
                    || shutdownInProgress
                    || CameraDaemon.isProcessRestartPending()) {
                return;
            }
            if (!relinquishCameraPreviewLeaseOwner(
                    pipeline, requestSequence)) {
                return;
            }
            pipeline.stopIfLiveViewStartupOrphaned(generation);
        }
    }

    private static void sendWarmingUp(OutputStream out) throws Exception {
        String body = "{\"success\":false,\"error\":\"warming-up\",\"retryAfterMs\":2000}";
        byte[] payload = body.getBytes("UTF-8");
        String header = "HTTP/1.1 503 Service Unavailable\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: " + payload.length + "\r\n" +
                "Retry-After: 2\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n";
        out.write(header.getBytes());
        out.write(payload);
        out.flush();
    }

    /**
     * GET /api/surveillance/camera-preview?kind=&...
     *
     * Three preview kinds for the diagnostics camera-mapping dialog:
     *   kind=direct&cameraId=N[&width=W&height=H]   — direct AVMCamera open;
     *      refused when surveillance pipeline currently holds the same
     *      cameraId (multi-claim crashes the BYD HAL — event 1002).
     *   kind=panoramicSlice&slice=sliceN            — quadrant of the live
     *      mosaic JPEG published by SurveillanceEngineGpu. Zero camera open,
     *      zero GL work — volatile read + JPEG decode/crop on HTTP worker.
     *   kind=panoramic&view=front|right|rear|left   — same as panoramicSlice
     *      but keyed by virtual view (legacy view-mode mapping).
     *
     * On cold pipeline (proximity-guard mode, surveillance idle) the
     * panoramic kinds trigger a single-flight cold-start and return 503
     * Retry-After=2s. Direct kind never auto-starts the pipeline.
     */
    private static void sendCameraPreview(String path, OutputStream out) throws Exception {
        noteCameraPreviewRequest();
        com.overdrive.app.camera.ResolvedCameraConfig resolvedCamera =
            com.overdrive.app.camera.CameraConfigResolver.resolve();
        String kind = getQueryParam(path, "kind");
        GpuSurveillancePipeline gpuPipeline = CameraDaemon.getGpuPipeline();
        byte[] jpegBytes = null;
        boolean dilink5 =
            com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
        if (dilink5
                && !com.overdrive.app.camera.dilink5.DiLink5QCarCamBackend
                        .isSupported()) {
            HttpResponse.sendJsonError(out,
                "DiLink 5 camera backend is unavailable on this firmware");
            return;
        }

        if ("direct".equalsIgnoreCase(kind)) {
            if (dilink5) {
                HttpResponse.sendJsonError(out,
                    "Direct camera previews are unavailable in DiLink 5 mode");
                return;
            }
            int cameraId = safeParseInt(getQueryParam(path, "cameraId"), -1);
            if (cameraId < 0 || cameraId > 5) {
                HttpResponse.sendJsonError(out, "Invalid direct camera ID");
                return;
            }
            int width = safeParseInt(getQueryParam(path, "width"),
                    resolvedCamera.getProfile().getDirectPreviewWidth());
            int height = safeParseInt(getQueryParam(path, "height"),
                    resolvedCamera.getProfile().getDirectPreviewHeight());

            // For the panoramic camera ID, ALWAYS route to the 2x2 mosaic
            // sampler — never call captureDirectPreviewJpeg. The BYD HAL
            // delivers a 5120×960 raw strip on this camera ID, and an
            // ImageReader sized to (1280×960) just squashes the strip
            // horizontally → wide compressed image, not the 2x2 mosaic
            // the user expects to see. The mosaic sampler renders the
            // proper 2560×1920 (Seal) / 2560×1440 (Tang) 2x2 grid via
            // a sync FBO on its own GL thread (recording-safe).
            //
            // Cold-start the pipeline if it's not running (fresh install /
            // proximity-guard mode before first dialog open).
            if (cameraId == resolvedCamera.getPanoCameraId() && gpuPipeline != null) {
                if (!gpuPipeline.isRunning()) {
                    if (requestColdStartAsync(gpuPipeline)) {
                        sendWarmingUp(out);
                        return;
                    }
                }
                if (gpuPipeline.getCamera() != null) {
                    jpegBytes = gpuPipeline.getCamera().sampleFullResMosaicJpeg();
                }
            } else {
                // Other direct cameras (front-facing, dashcam, cabin, etc.)
                // are single-feed and ImageReader-sizing works correctly.
                jpegBytes = com.overdrive.app.camera.CameraPreviewHelper
                    .captureDirectPreviewJpeg(cameraId, width, height);
            }
        } else if ("panoramicSlice".equalsIgnoreCase(kind)) {
            com.overdrive.app.camera.PanoramicSlice slice =
                com.overdrive.app.camera.PanoramicSlice.fromId(getQueryParam(path, "slice"));
            if (slice == null) {
                HttpResponse.sendJsonError(out, "Invalid panoramic slice");
                return;
            }
            jpegBytes = com.overdrive.app.camera.CameraPreviewHelper.capturePanoramicSliceJpeg(slice);
            if (jpegBytes == null && gpuPipeline != null) {
                if (!gpuPipeline.isRunning()) {
                    if (requestColdStartAsync(gpuPipeline)) {
                        sendWarmingUp(out);
                        return;
                    }
                }
                // Pipeline running, capturePanoramicSliceJpeg already tried
                // both engine-mosaic and high-res slice render via
                // CameraPreviewHelper. If both came back null the camera
                // texture isn't bound yet (cold HAL warmup) — tell dialog
                // to retry.
                if (jpegBytes == null) {
                    sendWarmingUp(out);
                    return;
                }
            }
        } else {
            com.overdrive.app.camera.CameraVirtualView view =
                com.overdrive.app.camera.CameraVirtualView.fromId(getQueryParam(path, "view"));
            if (view == null) {
                HttpResponse.sendJsonError(out, "Invalid panoramic view");
                return;
            }
            jpegBytes = com.overdrive.app.camera.CameraPreviewHelper.capturePanoramicViewJpeg(view);
            if (jpegBytes == null && gpuPipeline != null) {
                boolean cold = !gpuPipeline.isRunning();
                if (cold && requestColdStartAsync(gpuPipeline)) {
                    sendWarmingUp(out);
                    return;
                }
                if (!cold) {
                    sendWarmingUp(out);
                    return;
                }
            }
        }

        if (jpegBytes == null || jpegBytes.length == 0) {
            HttpResponse.sendJsonError(out, "Preview unavailable");
            return;
        }

        String header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: " + jpegBytes.length + "\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "\r\n";
        out.write(header.getBytes());
        out.write(jpegBytes);
        out.flush();
    }

    // ==================== Camera-preview helpers for the agent camera tool ====================
    // Pass-throughs so mcp/tools/CameraLive reuses this preview's single-flight cold start and idle lease
    // instead of starting cameras its own way. No route calls them.

    /** Refreshes the preview idle lease, as each camera-preview request does. */
    public static void keepCameraPreviewLease() {
        noteCameraPreviewRequest();
    }

    /** {@code requestColdStartAsync}: true when a start is in flight (or already was), false when none can start. */
    public static boolean requestCameraPreviewColdStart(GpuSurveillancePipeline pipeline) {
        return requestColdStartAsync(pipeline);
    }

    /** True while a preview cold start is running. */
    public static boolean isCameraPreviewColdStartInProgress() {
        return coldStartInProgress.get();
    }

    /** True once prepare-restart has latched this daemon for its restart. */
    public static boolean isCameraPreviewShutdownLatched() {
        return shutdownInProgress;
    }

    private static String getQueryParam(String path, String key) {
        if (path == null) return null;
        int queryStart = path.indexOf('?');
        if (queryStart < 0 || queryStart >= path.length() - 1) return null;
        String[] pairs = path.substring(queryStart + 1).split("&");
        for (String pair : pairs) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && key.equalsIgnoreCase(kv[0])) {
                try {
                    return java.net.URLDecoder.decode(kv[1], "UTF-8");
                } catch (java.io.UnsupportedEncodingException e) {
                    return kv[1];
                }
            }
        }
        return null;
    }

    private static int safeParseInt(String value, int defaultValue) {
        if (value == null) return defaultValue;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
