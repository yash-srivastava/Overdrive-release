package com.overdrive.app.server;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.cloud.BydCloudConfig;
import com.overdrive.app.byd.cloud.BydCloudDataProvider;
import com.overdrive.app.byd.cloud.VehicleCloudSnapshot;
import com.overdrive.app.byd.light.LightConstants;
import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.byd.routing.VehicleCommandRouter.CommandResult;
import com.overdrive.app.byd.routing.VehicleCommandRouter.VehicleCommand;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.genai.GenAiRoutineLearner;
import com.overdrive.app.launcher.dilink5.cluster.Sealion7HdmiProjection;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/**
 * API handler for the Vehicle Control page. All write endpoints route
 * through {@link VehicleCommandRouter}, which decides per command whether to
 * attempt cloud first, fall back to SDK, or treat as cloud-only / SDK-only.
 *
 * Endpoints:
 *   GET  /api/vehicle/state         — current door/window/trunk/lock state
 *   GET  /api/vehicle/steering      — live steering-wheel angle while the car is on
 *   GET  /api/vehicle/cloud-status  — BYD Cloud connection status
 *   GET  /api/vehicle/cloud-lock    — cached cloud lock state (REST refresh if stale)
 *   POST /api/vehicle/lock          — SDK_FIRST on the local rail, cloud as confirmed fallback
 *   POST /api/vehicle/unlock        — SDK_FIRST on the local rail, cloud as confirmed fallback
 *   POST /api/vehicle/trunk         — SDK first with safe cloud fallback when parked
 *   POST /api/vehicle/window        — area=0 open/close SDK_FIRST with cloud fallback
 *   POST /api/vehicle/flash         — SDK_FIRST on the local rail, cloud as confirmed fallback
 *   POST /api/vehicle/find-car      — SDK_FIRST on the local rail, cloud as confirmed fallback
 *   POST /api/vehicle/power-on      — SDK_ONLY, blocked unless parked and stationary
 *   POST /api/vehicle/power-off     — SDK_ONLY, blocked unless parked and stationary
 *   POST /api/vehicle/climate       — power=SDK_FIRST with cloud fallback, set_temp/set_fan=SDK_ONLY
 *                                     vent_mode/vent_direction=SDK_ONLY (DiLink 3)
 *   POST /api/vehicle/climate-preset — timed preconditioning with optional airflow and seat heat
 *   GET  /api/vehicle/climate-schedule — BOOKINGAIR booking list (cloud reported)
 *   POST /api/vehicle/climate-schedule — BOOKINGAIR create/update/delete, CLOUD_ONLY
 *   POST /api/vehicle/seat          — SDK_FIRST with guarded cloud fallback
 *   POST /api/vehicle/lights        — SDK_ONLY
 *   POST /api/vehicle/adas          — SDK_ONLY
 *   POST /api/vehicle/setting       — SDK_ONLY
 *   POST /api/vehicle/media         — media volume (AudioManager) + screen brightness (setting HAL)
 *   POST /api/system/ivi-reboot     — parked-only Android head-unit reboot
 *   POST /api/vehicle/battery-heat  — CLOUD_FIRST (SDK while awake)
 *   GET  /api/vehicle/charging-schedule  — cloud state with local last-known fallback
 *   POST /api/vehicle/charging-schedule  — { startChargeTime, endChargeTime, chargeWay, enabled } cloud-first, local fallback
 *   POST /api/vehicle/start-charging      — CLOUD_ONLY, terminally confirmed
 *   GET  /api/vehicle/charge-cap         — { percent, enabled, supported } SDK_ONLY (verified charge-stop backend)
 *   POST /api/vehicle/charge-cap         — { percent? 50..100, enabled? } SDK_ONLY (verified charge-stop backend)
 *   GET  /api/vehicle/ac-charge-current-limit  — { state, label, supported } SDK_ONLY
 *   POST /api/vehicle/ac-charge-current-limit  — { state: 1..5 } SDK_ONLY, readback verified
 *   GET  /api/vehicle/v2l                      — { state, adapterConnected, remainingMinutes }
 *   POST /api/vehicle/v2l                      — { action: start|stop } SDK_ONLY, parked only
 *   GET  /api/vehicle/camp                     camp mode: V2L status plus camp settings and state
 *   POST /api/vehicle/camp                     camp mode settings, any subset; saves, runs one pass
 */
public class VehicleControlApiHandler {

    private static final DaemonLogger logger = DaemonLogger.getInstance("VehicleControlApi");

    // DI5 ambient palette size, read over the app bridge off the poll thread (each bridge request
    // starts the app's service). A known count is kept 10 minutes, an unknown one retried after 1;
    // so is a missing car palette, for its first few reads.
    private static volatile int diLink5AmbientColours = BydVehicleData.UNAVAILABLE;
    private static volatile String[] diLink5AmbientCarPalette;
    private static volatile int diLink5AmbientPaletteMisses;
    private static final int DILINK5_AMBIENT_PALETTE_RETRIES = 5;
    private static volatile long diLink5AmbientColoursReadAtMs = 0L;
    private static final java.util.concurrent.atomic.AtomicBoolean diLink5AmbientColoursReading =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final long DILINK5_AMBIENT_COLOURS_TTL_MS = 10 * 60_000L;
    private static final long DILINK5_AMBIENT_COLOURS_RETRY_MS = 60_000L;

    /** The palette this DI5 car has; the 31-colour table until a read lands. */
    private static String[] diLink5AmbientOptions() {
        long now = android.os.SystemClock.elapsedRealtime();
        long ttl = diLink5AmbientColours == BydVehicleData.UNAVAILABLE
                || (diLink5AmbientCarPalette == null
                        && diLink5AmbientPaletteMisses < DILINK5_AMBIENT_PALETTE_RETRIES)
                ? DILINK5_AMBIENT_COLOURS_RETRY_MS : DILINK5_AMBIENT_COLOURS_TTL_MS;
        if ((diLink5AmbientColoursReadAtMs == 0L || now - diLink5AmbientColoursReadAtMs > ttl)
                && diLink5AmbientColoursReading.compareAndSet(false, true)) {
            Thread reader = new Thread(() -> {
                try {
                    com.overdrive.app.byd.VehicleActuatorBridge.DiLink5AmbientColours read =
                            com.overdrive.app.byd.VehicleActuatorBridge.readDiLink5AmbientColours(
                                    BydDataCollector.getInstance().getRuntimeContext());
                    if (read.palette != null && diLink5AmbientCarPalette == null) {
                        logger.info("DI5 ambient palette reported by the car: "
                                + String.join(",", read.palette));
                    }
                    // A read before the car body adapter binds carries no palette; keep the last one.
                    if (read.palette != null) diLink5AmbientCarPalette = read.palette;
                    if (read.count != BydVehicleData.UNAVAILABLE) diLink5AmbientColours = read.count;
                    if (read.palette == null && read.count != BydVehicleData.UNAVAILABLE) {
                        diLink5AmbientPaletteMisses++;
                    }
                } catch (Throwable t) {
                    logger.debug("DI5 ambient palette read failed: " + t.getMessage());
                } finally {
                    diLink5AmbientColoursReadAtMs = android.os.SystemClock.elapsedRealtime();
                    diLink5AmbientColoursReading.set(false);
                }
            }, "Di5AmbientPalette");
            reader.setDaemon(true);
            reader.start();
        }
        int count = diLink5AmbientColours;
        if (count == 0 || count == 1) return new String[0];
        String[] carPalette = diLink5AmbientCarPalette;
        // An unknown count writes 1..31, so a 31-entry car palette still applies.
        int fit = count == BydVehicleData.UNAVAILABLE ? 31 : count;
        if (carPalette != null && carPalette.length == fit) return carPalette;
        String[] palette = com.overdrive.app.byd.light.AmbientPalette.paletteFor(count, true);
        return palette != null ? palette : LightConstants.AMBIENT_COLOURS;
    }

    /**
     * lv2-ambientaccent: what this DiLink 5 car's colour numbers mean, as ARGB, from the same cached read as the
     * vehicle page's swatches (made in the background when due); null while that isn't known.
     */
    public static int[] diLink5AmbientArgb() {
        diLink5AmbientOptions();
        return com.overdrive.app.byd.light.AmbientPalette.carPalette(
                diLink5AmbientColours, true, diLink5AmbientCarPalette);
    }

    static final long IVI_REBOOT_GUARD_MS = 5L * 60_000L;
    private static final String IVI_REBOOT_BOOT_ID_KEY = "iviRebootGuardBootId";
    private static final String IVI_REBOOT_ELAPSED_KEY = "iviRebootGuardElapsedMs";
    private static final String BOOT_ID_PATH = "/proc/sys/kernel/random/boot_id";
    private static final Object IVI_REBOOT_LOCK = new Object();

    /**
     * GET /api/vehicle/di5-assist-off — diagnostics for the opt-in DiLink 5 assist-off profile.
     * The applier runs in the app process and publishes its per-cycle status into the app's
     * external files directory (the app UID cannot write the shell scratch root); this server
     * runs in byd_cam_daemon and reads that file. Additive: nothing here is a capability verdict
     * for other controls.
     */
    private static void handleDi5AssistOffStatus(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        response.put("success", true);
        JSONObject vehicle = com.overdrive.app.config.UnifiedConfigManager.getVehicle();
        String modelId = vehicle.optString("modelId", "");
        String modelSource = vehicle.optString("modelSource", "");
        boolean di5Selected = com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
        response.put("profile",
                com.overdrive.app.byd.assist.DiLink5AssistOffProfile.fromVehicle(vehicle).toJson());
        response.put("whileDriving",
                com.overdrive.app.byd.assist.DiLink5AssistOffProfile.whileDrivingFromVehicle(vehicle));
        response.put("dmsMode",
                com.overdrive.app.byd.assist.DiLink5AssistOffProfile.dmsModeFromVehicle(vehicle));
        response.put("modelId", modelId);
        response.put("modelSource", modelSource);
        response.put("modelConfirmed",
                com.overdrive.app.byd.assist.DiLink5AssistOffGate.modelConfirmedForProfile(
                        di5Selected, modelId, modelSource));
        response.put("cameraMode",
                com.overdrive.app.camera.dilink5.DiLink5Platform.currentActiveMode());
        JSONObject status = com.overdrive.app.byd.assist.DiLink5AssistOffStatus
                .readLatest();
        response.put("status", status == null ? JSONObject.NULL : status);
        response.put("statusFile",
                com.overdrive.app.byd.assist.DiLink5AssistOffStatus.daemonReadCandidates()[0]
                        .getPath());
        HttpResponse.sendJson(out, response.toString());
    }

    /** Upper bound for the lease status file; anything larger is treated as corrupt. */
    private static final long DI5_KEEPALIVE_STATUS_MAX_BYTES = 64L * 1024L;

    private static void handleDi5KeepAliveStatus(OutputStream out) throws Exception {
        org.json.JSONObject response = new org.json.JSONObject();
        response.put("success", true);
        response.put("enabled",
                com.overdrive.app.config.UnifiedConfigManager.isDi5ParkedKeepAliveEnabled());
        // Diagnostics only. The lease is deliberately NOT gated on the camera-mode
        // selection (two DiLink 5 head-unit flavours), so these are context for
        // reading a field log, not a capability verdict.
        response.put("cameraMode",
                com.overdrive.app.camera.dilink5.DiLink5Platform.currentActiveMode());
        response.put("dilink5CameraHardware",
                com.overdrive.app.camera.dilink5.DiLink5Platform.hasDiLink5CameraHardware());
        java.io.File statusFile = new java.io.File(
                com.overdrive.app.power.Di5ParkedPowerHold.DEFAULT_STATUS_PATH);
        org.json.JSONObject status = null;
        if (statusFile.isFile()
                && statusFile.length() > 0
                && statusFile.length() <= DI5_KEEPALIVE_STATUS_MAX_BYTES) {
            try {
                status = new org.json.JSONObject(new String(
                        java.nio.file.Files.readAllBytes(statusFile.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8));
            } catch (Throwable t) {
                logger.warn("di5-keepalive status unreadable: " + t.getMessage());
            }
        }
        response.put("status", status == null ? org.json.JSONObject.NULL : status);
        response.put("statusFile", statusFile.getPath());
        HttpResponse.sendJson(out, response.toString());
    }

    private static volatile String lastBackgroundAccessFailure;
    private static volatile String lastBackgroundAccessResult;

    /** The grant helpers log nowhere in this process; record an incomplete result once per change. */
    private static void logDiLink5BackgroundAccess(JSONObject access) {
        String failure = access.optBoolean("success", false) ? null : access.toString();
        if (failure != null && !failure.equals(lastBackgroundAccessFailure)) {
            logger.warn("DI5 background access incomplete: " + failure);
        }
        lastBackgroundAccessFailure = failure;
        lastBackgroundAccessResult = access.toString();
    }

    /** A calibration log must stand alone: by the time it is sent, startup lines are often truncated. */
    private static void logDiLink5CalibrationContext() {
        Thread context = new Thread(() -> {
            String access = lastBackgroundAccessResult;
            logger.warn("DI5 cal context: background access "
                    + (access != null ? access : "not requested since daemon start"));
            KeymapApiHandler.logDiLink5A11yDiagnosticsSnapshot();
        }, "Dilink5CalContext");
        context.setDaemon(true);
        context.start();
    }

    /** POST routes that stay open to every caller during a hidden Service Mode visit: the app's own feeds and stops. */
    private static final java.util.Set<String> OPEN_DURING_SERVICE_VISIT = new java.util.HashSet<>(
            java.util.Arrays.asList(
                    "/api/vehicle/drive-mode-window/resumed",
                    "/api/vehicle/di5-diag",
                    "/api/vehicle/stop-audio",
                    "/api/vehicle/cluster-stop",
                    "/api/vehicle/cluster-mirror-publish"));

    /**
     * Whether a hidden Service Mode visit refuses this request. OverDrive does nothing to the car or the head unit by
     * itself during one, so a POST that acts must come from the owner's phone (any caller off the car screen). It is
     * refused from an automation or a timer (in-process, no caller), and from a mapped key, the voice assistant, the
     * Glass widgets, the launcher or the car screen (OverDrive's own apps over loopback). Reads, the app's own feeds
     * and the stops stay open. Outside a hidden visit nothing is refused.
     */
    static boolean refusedDuringServiceVisit(String method, String cleanPath, HttpServer.CallerFacts caller) {
        if (!ServiceVisit.isHidden() || !"POST".equals(method)) return false;
        if (!cleanPath.startsWith("/api/vehicle/") && !"/api/system/ivi-reboot".equals(cleanPath)) return false;
        if (OPEN_DURING_SERVICE_VISIT.contains(cleanPath)) return false;
        return caller == null || StepUpGate.fromCarScreen(caller);
    }

    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        String cleanPath = path.contains("?") ? path.substring(0, path.indexOf("?")) : path;

        // A hidden Service Mode visit: nothing OverDrive asks of the car by itself goes through; the owner's phone
        // commands still do.
        if (refusedDuringServiceVisit(method, cleanPath, HttpServer.callerFacts())) {
            logger.info("Refused during a hidden Service Mode visit: " + method + " " + cleanPath);
            JSONObject refused = new JSONObject();
            refused.put("success", false);
            refused.put("error", Messages.get("service_mode.paused_hidden"));
            HttpResponse.sendJson(out, 423, refused.toString());
            return true;
        }

        if (cleanPath.equals("/api/system/ivi-reboot")
                && method.equals("POST")) {
            handleIviReboot(out, body);
            return true;
        }

        if (cleanPath.equals("/api/system/background-access")
                && method.equals("POST")
                && com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
            boolean startupAppVerified = false;
            try {
                startupAppVerified = body != null && !body.isEmpty()
                        && new JSONObject(body).optBoolean("startupApp", false);
            } catch (Exception ignored) {
                // An empty or legacy body means the app did not verify the app-boot entry.
            }
            JSONObject access = com.overdrive.app.daemon.AccSentryDaemon
                    .applyBackgroundAccess(startupAppVerified);
            logDiLink5BackgroundAccess(access);
            HttpResponse.sendJson(out, access.toString());
            return true;
        }

        // BYD100F drive mode window (#1002): status, opt-in, and the app's "main screen resumed" ping.
        if (cleanPath.equals("/api/vehicle/drive-mode-window") && method.equals("GET")) {
            HttpResponse.sendJson(out, com.overdrive.app.launcher.DriveModeWindow
                    .status(null).toString());
            return true;
        }
        if (cleanPath.equals("/api/vehicle/drive-mode-window") && method.equals("POST")) {
            JSONObject req;
            try {
                req = new JSONObject(body == null || body.isEmpty() ? "{}" : body);
            } catch (Exception e) {
                HttpResponse.sendJsonError(out, "Invalid JSON");
                return true;
            }
            if (!req.has("enabled")) {
                HttpResponse.sendJsonError(out, "Missing enabled");
                return true;
            }
            HttpResponse.sendJson(out, com.overdrive.app.launcher.DriveModeWindow
                    .setEnabled(req.optBoolean("enabled", false)).toString());
            return true;
        }
        if (cleanPath.equals("/api/vehicle/drive-mode-window/resumed") && method.equals("POST")) {
            com.overdrive.app.launcher.DriveModeWindow.onAppResumed();
            HttpResponse.sendJson(out, new JSONObject().put("success", true).toString());
            return true;
        }

        // POST /api/vehicle/di5-diag — app-process DiLink 5 diagnostics (that log is not uploadable).
        if (cleanPath.equals("/api/vehicle/di5-diag") && method.equals("POST")) {
            try {
                JSONObject req = new JSONObject(body == null || body.isEmpty() ? "{}" : body);
                String detail = req.optString("detail", "");
                if (detail.length() > 300) detail = detail.substring(0, 300);
                logger.info("DI5 diag " + req.optString("tag", "?") + ": " + detail);
            } catch (Exception ignored) {
                // Malformed report: nothing to record.
            }
            HttpResponse.sendJson(out, "{\"success\":true}");
            return true;
        }

        // GET /api/vehicle/di5-keepalive — diagnostics for the DiLink 5 parked
        // keep-alive lease. The lease runs in acc_sentry_daemon; this server runs
        // in byd_cam_daemon, so the snapshot is read from the lease's status file.
        if (cleanPath.equals("/api/vehicle/di5-keepalive") && method.equals("GET")) {
            handleDi5KeepAliveStatus(out);
            return true;
        }

        // GET /api/vehicle/di5-assist-off — diagnostics for the opt-in DiLink 5
        // assist-off profile (status file published by the app process).
        if (cleanPath.equals("/api/vehicle/di5-assist-off") && method.equals("GET")) {
            handleDi5AssistOffStatus(out);
            return true;
        }

        // GET /api/vehicle/state
        if (cleanPath.equals("/api/vehicle/state") && method.equals("GET")) {
            handleGetState(out);
            return true;
        }

        if (cleanPath.equals("/api/vehicle/steering") && method.equals("GET")) {
            boolean accOn = isAccConfirmedOn();
            JSONObject steering = new JSONObject().put("success", true).put("accOn", accOn)
                    .put("ts", System.currentTimeMillis());
            putLiveSteering(steering, accOn);
            HttpResponse.sendJson(out, steering.toString());
            return true;
        }

        if (cleanPath.equals("/api/vehicle/local-control-diagnostics") && method.equals("GET")) {
            JSONObject diagnostics = BydDataCollector.getInstance().getLocalControlDiagnostics();
            logger.info("LocalControlCapabilities: " + diagnostics);
            HttpResponse.sendJson(out, new JSONObject().put("success", true)
                    .put("diagnostics", diagnostics).toString());
            return true;
        }

        // App-process actuator/activity final-boundary safety check. The caller fails
        // closed if this endpoint cannot be reached or returns malformed data.
        if (cleanPath.startsWith("/api/vehicle/driving-safety/")
                && method.equals("GET")) {
            String key = cleanPath.substring("/api/vehicle/driving-safety/".length());
            if (!DrivingSafetyGuard.isKnownGuard(key)) {
                HttpResponse.sendJsonError(out, "Unknown driving-safety guard");
                return true;
            }
            JSONObject response = new JSONObject();
            response.put("success", true);
            response.put("guard", key);
            if (DrivingSafetyGuard.GUARD_SCREEN_MEDIA.equals(key)) {
                boolean movementBlocked = DrivingSafetyGuard.getMovementBlockReason() != null;
                response.put("movementBlocked", movementBlocked);
                response.put("blocked", DrivingSafetyGuard.isGuardEnabled(key) && movementBlocked);
            } else {
                response.put("blocked", DrivingSafetyGuard.isActionBlocked(key));
            }
            HttpResponse.sendJson(out, response.toString());
            return true;
        }

        // GET /api/vehicle/cloud-status
        if (cleanPath.equals("/api/vehicle/cloud-status") && method.equals("GET")) {
            handleCloudStatus(out);
            return true;
        }

        // GET /api/vehicle/cloud-lock
        if (cleanPath.equals("/api/vehicle/cloud-lock") && method.equals("GET")) {
            handleCloudLock(out);
            return true;
        }

        // POST /api/vehicle/lock
        if (cleanPath.equals("/api/vehicle/lock") && method.equals("POST")) {
            handleLock(out);
            return true;
        }

        // POST /api/vehicle/unlock
        if (cleanPath.equals("/api/vehicle/unlock") && method.equals("POST")) {
            if (!StepUpGate.require(StepUpGate.UNLOCK, out)) return true;
            handleUnlock(out);
            return true;
        }

        // POST /api/vehicle/trunk
        if (cleanPath.equals("/api/vehicle/trunk") && method.equals("POST")) {
            handleTrunk(out, body);
            return true;
        }

        // POST /api/vehicle/window
        if (cleanPath.equals("/api/vehicle/window") && method.equals("POST")) {
            handleWindow(out, body);
            return true;
        }

        // POST /api/vehicle/flash
        if (cleanPath.equals("/api/vehicle/flash") && method.equals("POST")) {
            handleFlash(out);
            return true;
        }

        // POST /api/vehicle/dms-off — Seal D50F: driver monitoring off now (#1252 automation
        // action). Stationary only, read back; works without the "off at every ignition" opt-in.
        if (cleanPath.equals("/api/vehicle/dms-off") && method.equals("POST")) {
            org.json.JSONObject r = new org.json.JSONObject();
            if (!com.overdrive.app.byd.assist.D50fDmsOffApplier.available()) {
                r.put("success", false);
                r.put("error", Messages.get("errors.dms_off_not_supported"));
            } else {
                boolean started = com.overdrive.app.byd.assist.D50fDmsOffApplier.requestNow(
                        com.overdrive.app.daemon.CameraDaemon.getAppContext());
                r.put("success", started);
                if (started) r.put("message", Messages.get("messages.dms_off_requested"));
                else r.put("error", Messages.get("errors.dms_off_busy"));
            }
            HttpResponse.sendJson(out, r.toString());
            return true;
        }

        // POST /api/vehicle/climate
        if (cleanPath.equals("/api/vehicle/climate") && method.equals("POST")) {
            handleClimate(out, body);
            return true;
        }

        // POST /api/vehicle/climate-preset
        if (cleanPath.equals("/api/vehicle/climate-preset") && method.equals("POST")) {
            handleClimatePreset(out, body);
            return true;
        }

        // GET /api/vehicle/climate-schedule
        if (cleanPath.equals("/api/vehicle/climate-schedule") && method.equals("GET")) {
            handleGetClimateSchedule(out);
            return true;
        }

        // POST /api/vehicle/climate-schedule
        if (cleanPath.equals("/api/vehicle/climate-schedule") && method.equals("POST")) {
            handleClimateSchedule(out, body);
            return true;
        }

        // POST /api/vehicle/seat
        if (cleanPath.equals("/api/vehicle/seat") && method.equals("POST")) {
            handleSeat(out, body);
            return true;
        }

        // POST /api/vehicle/lights
        if (cleanPath.equals("/api/vehicle/lights") && method.equals("POST")) {
            handleLights(out, body);
            return true;
        }

        // GET /api/vehicle/adas — read-only ADAS state (currently ESP), for
        // on-device verification of the ESP feature id before trusting the toggle.
        if (cleanPath.equals("/api/vehicle/adas") && method.equals("GET")) {
            handleAdasState(out);
            return true;
        }

        // POST /api/vehicle/adas
        if (cleanPath.equals("/api/vehicle/adas") && method.equals("POST")) {
            handleAdas(out, body);
            return true;
        }

        // POST /api/vehicle/setting
        if (cleanPath.equals("/api/vehicle/setting") && method.equals("POST")) {
            handleSetting(out, body);
            return true;
        }

        // POST /api/vehicle/media — media volume + screen brightness. These are
        // Android-level controls (AudioManager / BYD setting HAL), not cloud/CAN.
        if (cleanPath.equals("/api/vehicle/media") && method.equals("POST")) {
            handleMedia(out, body);
            return true;
        }

        // POST /api/vehicle/play-audio — play a user file (MP3/WAV/MP4) on a channel
        // through the daemon MediaPlayer. POST /api/vehicle/stop-audio — stop it.
        // Under the already-allowlisted /api/vehicle/ prefix so automation + keymap
        // reach it without widening the bypass surface.
        if (cleanPath.equals("/api/vehicle/play-audio") && method.equals("POST")) {
            // Sound in the cabin could be heard by the car's own voice assistant.
            if (isRemoteCaller()
                    && !StepUpGate.requireBundle("cabinAudio", Messages.get("stepup.play_sound_in_the_car"), out)) return true;
            handlePlayAudio(out, body);
            return true;
        }
        if (cleanPath.equals("/api/vehicle/stop-audio") && method.equals("POST")) {
            com.overdrive.app.byd.AudioPlaybackController.stop();
            JSONObject r = new JSONObject();
            r.put("success", true);
            HttpResponse.sendJson(out, r.toString());
            return true;
        }

        // POST /api/vehicle/speak — speak text aloud via TextToSpeech (app-process,
        // same bridge as play-audio; the daemon can't run TTS). Body { text, channel? }.
        if (cleanPath.equals("/api/vehicle/speak") && method.equals("POST")) {
            if (isRemoteCaller()
                    && !StepUpGate.requireBundle("cabinAudio", Messages.get("stepup.speak_in_the_car"), out)) return true;
            handleSpeak(out, body);
            return true;
        }

        // POST /api/vehicle/message — show an on-screen toast or dialog (app-process
        // overlay; the daemon has no UI surface). Body { kind:toast|dialog, message,
        // title?, button?, duration?, position?, severity?, timeoutSec? }.
        if (cleanPath.equals("/api/vehicle/message") && method.equals("POST")) {
            handleMessage(out, body);
            return true;
        }

        // POST /api/vehicle/system — UI navigation + screenshot + move-app-to-display.
        // Nav / move shell out as UID 2000 (input keyevent / am start); screenshot captures
        // in-process by layer stack (the a11y takeScreenshot route is API 30+, and screencap's
        // -d takes a PhysicalDisplayId that cannot address the cluster's virtual display).
        if (cleanPath.equals("/api/vehicle/system") && method.equals("POST")) {
            handleSystem(out, body);
            return true;
        }

        // POST /api/vehicle/find-car
        if (cleanPath.equals("/api/vehicle/find-car") && method.equals("POST")) {
            handleFindCar(out);
            return true;
        }

        // POST /api/vehicle/power-on | /api/vehicle/power-off
        if ((cleanPath.equals("/api/vehicle/power-on") || cleanPath.equals("/api/vehicle/power-off"))
                && method.equals("POST")) {
            if (!StepUpGate.require(cleanPath.endsWith("/power-on")
                    ? StepUpGate.POWER_ON : StepUpGate.POWER_OFF, out)) return true;
            handleVehiclePower(out, cleanPath.endsWith("/power-on"));
            return true;
        }

        // POST /api/vehicle/battery-heat
        if (cleanPath.equals("/api/vehicle/battery-heat") && method.equals("POST")) {
            handleBatteryHeat(out, body);
            return true;
        }

        // GET /api/vehicle/charging-schedule
        if (cleanPath.equals("/api/vehicle/charging-schedule") && method.equals("GET")) {
            handleGetChargingSchedule(out);
            return true;
        }

        // POST /api/vehicle/charging-schedule
        if (cleanPath.equals("/api/vehicle/charging-schedule") && method.equals("POST")) {
            handleChargingSchedule(out, body);
            return true;
        }

        // POST /api/vehicle/start-charging
        if (cleanPath.equals("/api/vehicle/start-charging") && method.equals("POST")) {
            handleStartCharging(out);
            return true;
        }

        // GET /api/vehicle/charge-cap
        if (cleanPath.equals("/api/vehicle/charge-cap") && method.equals("GET")) {
            handleGetChargeCap(out);
            return true;
        }

        // POST /api/vehicle/charge-cap
        if (cleanPath.equals("/api/vehicle/charge-cap") && method.equals("POST")) {
            handleChargeCap(out, body);
            return true;
        }

        // GET/POST /api/vehicle/ac-charge-current-limit
        if (cleanPath.equals("/api/vehicle/ac-charge-current-limit") && method.equals("GET")) {
            handleGetAcChargeCurrentLimit(out);
            return true;
        }
        if (cleanPath.equals("/api/vehicle/ac-charge-current-limit") && method.equals("POST")) {
            handleAcChargeCurrentLimit(out, body);
            return true;
        }

        // GET/POST /api/vehicle/v2l
        if (cleanPath.equals(V2lApiHandler.PATH) && method.equals("GET")) {
            V2lApiHandler.handleStatus(out);
            return true;
        }
        if (cleanPath.equals(V2lApiHandler.PATH) && method.equals("POST")) {
            V2lApiHandler.handleAction(body, out);
            return true;
        }

        // Camp mode, see CampApiHandler: the GET reads only; the POST saves settings behind
        // the step up lock and never starts or stops V2L itself.
        if (cleanPath.equals(CampApiHandler.PATH) && method.equals("GET")) {
            CampApiHandler.handleGet(out);
            return true;
        }
        if (cleanPath.equals(CampApiHandler.PATH) && method.equals("POST")) {
            CampApiHandler.handlePost(body, out);
            return true;
        }

        // ── Projection screen (driver-cluster cast + live mirror + touch relay) ─────
        // GET /api/vehicle/cluster-apps — launchable apps for the cast picker
        if (cleanPath.equals("/api/vehicle/cluster-apps") && method.equals("GET")) {
            handleClusterApps(out);
            return true;
        }
        // POST /api/vehicle/cluster-cast — cast a package onto the cluster
        if (cleanPath.equals("/api/vehicle/cluster-cast") && method.equals("POST")) {
            if (!StepUpGate.requireBundle("screenControl", Messages.get("stepup.show_app_on_cluster"), out)) return true;
            handleClusterCast(out, body);
            return true;
        }
        // POST /api/vehicle/cluster-stop — stop the cast + mirror, restore gauges
        if (cleanPath.equals("/api/vehicle/cluster-stop") && method.equals("POST")) {
            handleClusterStop(out);
            return true;
        }
        // POST /api/vehicle/cluster-resize — { l,t,r,b } in CLUSTER px. Resize the LIVE cast
        // app ON the cluster to those bounds (freeform). No-op unless the feature flag is on
        // and a cast is active (then the app stays fullscreen). Distinct from cluster-mirror,
        // which only moves the head-unit PREVIEW pane.
        if (cleanPath.equals("/api/vehicle/cluster-resize") && method.equals("POST")) {
            handleClusterResize(out, body);
            return true;
        }
        // POST /api/vehicle/cluster-window — { package, l,t,r,b } as panel FRACTIONS (0..1).
        // SAVES a per-app box without touching any live cast, so a cast started with no
        // Projection screen in the loop (ACC-on auto-start, key mapping, automation) can still
        // place the app at the user's chosen scale.
        if (cleanPath.equals("/api/vehicle/cluster-window") && method.equals("POST")) {
            handleClusterWindow(out, body);
            return true;
        }
        // POST /api/vehicle/cluster-mirror — { action: start|stop|rect, x,y,w,h }
        if (cleanPath.equals("/api/vehicle/cluster-mirror") && method.equals("POST")) {
            handleClusterMirror(out, body);
            return true;
        }
        if (cleanPath.equals("/api/vehicle/cluster-park-sample") && method.equals("GET")) {
            JSONObject state = new JSONObject();
            if ("1".equals(android.net.Uri.parse(path).getQueryParameter("map"))) {
                state.put("factoryMapOpen", com.overdrive.app.launcher.dilink5.cluster.AaosNavigationPresentation
                        .isOpenOnCluster(com.overdrive.app.daemon.CameraDaemon.getAppContext()));
            }
            com.overdrive.app.monitor.GearMonitor.GearSample sample =
                    com.overdrive.app.monitor.GearMonitor.getInstance().getFreshSample();
            boolean known = sample != null && com.overdrive.app.monitor.GearMonitor.isValidGearMode(sample.gear);
            state.put("gearKnown", known)
                    .put("parked", known && sample.gear == com.overdrive.app.monitor.GearMonitor.GEAR_P)
                    .put("observedAtElapsedMs", known ? sample.observedAtElapsedMs : 0L)
                    // The window GearMonitor trusts this sample's source for.
                    .put("maxAgeMs", known ? sample.maxAgeMs : 0L);
            HttpResponse.sendJson(out, state.toString());
            return true;
        }
        // GET /api/vehicle/cluster-mirror-status — current mirror mode + fission info
        if (cleanPath.equals("/api/vehicle/cluster-mirror-status") && method.equals("GET")) {
            handleClusterMirrorStatus(out);
            return true;
        }
        // POST /api/vehicle/cluster-mirror-publish — re-broadcast the view-mirror Binder to the
        // app when it cannot resolve the service from ServiceManager (DI5 shell uid is refused).
        if (cleanPath.equals("/api/vehicle/cluster-mirror-publish") && method.equals("POST")) {
            JSONObject response = new JSONObject();
            response.put("success", com.overdrive.app.surveillance.ClusterViewMirrorService
                    .publishToApp("app-request"));
            response.put("registered", com.overdrive.app.surveillance.ClusterViewMirrorService
                    .isRegistered());
            HttpResponse.sendJson(out, response.toString());
            return true;
        }
        // POST /api/vehicle/cluster-transport — { transport: auto|legacy|dilink5 }.
        // Persists projection.clusterTransport; applies live only while no cast /
        // map / legacy projection is active (otherwise a camera-service restart
        // applies it, exactly like the camera-mode selector).
        if (cleanPath.equals("/api/vehicle/cluster-transport") && method.equals("POST")) {
            handleClusterTransport(out, body);
            return true;
        }
        // POST /api/vehicle/cluster-touch — { type: tap|swipe, sx,sy[,sx2,sy2,ms] } in
        // mirror-SURFACE px (NOT normalized); the relay inverts them to cluster px.
        if (cleanPath.equals("/api/vehicle/cluster-touch") && method.equals("POST")) {
            if (!StepUpGate.requireBundle("screenControl", Messages.get("stepup.control_the_cluster_screen"), out)) return true;
            handleClusterTouch(out, body);
            return true;
        }

        return false;
    }

    // ── Projection screen handlers ──────────────────────────────────────────────────

    /**
     * List launchable apps for the cast picker (reuses the shared AppLauncher enum), MINUS
     * OverDrive itself.
     *
     * <p>OverDrive declares a LAUNCHER activity, so the shared enumeration includes our own
     * package — but casting ourselves onto the cluster is never what the user wants and is
     * actively hazardous: {@code com.overdrive.app} also owns the head-unit UI task AND the
     * nav-map cluster task ({@code .navmap.RoadSenseClusterMapActivity}), so a self-cast makes
     * "the cast app's task" ambiguous for the freeform resize path. That path is display-scoped
     * and so resolves correctly regardless, but removing the entry eliminates the ambiguity at
     * the source rather than relying on the downstream guard. Filtered HERE (not in
     * {@code listLaunchableApps}) so the automation / key-mapping pickers, where launching our own
     * UI is legitimate, keep their existing behaviour.
     */
    private static void handleClusterApps(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONArray all = com.overdrive.app.launcher.AppLauncher.listLaunchableApps();
            String self = com.overdrive.app.BuildConfig.APPLICATION_ID;
            JSONArray apps = new JSONArray();
            for (int i = 0; i < all.length(); i++) {
                JSONObject app = all.optJSONObject(i);
                if (app == null) continue;
                if (self.equals(app.optString("package", ""))) continue;
                apps.put(app);
            }
            response.put("success", true);
            response.put("apps", apps);
        } catch (Exception e) {
            logger.warn("cluster-apps failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /** Cast a package onto the driver cluster (acquires projection, resolves the live
     *  fission id, launches fullscreen, holds it open). Reuses the proven ClusterCast. */
    private static void handleClusterCast(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            String pkg = req.optString("package", "");
            // Distinguish "app no longer installed" (so the UI can say so + refresh the
            // picker) from a generic failure, before attempting the cast.
            boolean installed = com.overdrive.app.launcher.AppLauncher.isLaunchable(pkg);
            // Route on the CLUSTER TRANSPORT, not the camera mode: DiLink 5.0
            // firmware without the QCarCam library stays in "default" camera
            // mode but must still cast through the DI5 container protocol.
            boolean diLink5 =
                    com.overdrive.app.camera.dilink5.ClusterTransport.usesHostedProjectionService();
            boolean diLink5Mode =
                    com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
            boolean diLink5Hardware =
                    com.overdrive.app.camera.dilink5.DiLink5Platform
                            .hasDiLink5CameraHardware();
            boolean modeRequired =
                    installed && diLink5Hardware && !diLink5Mode && !diLink5;
            boolean ok = false;
            if (installed && !modeRequired) {
                // Legacy: wait out a running close, then for the app to reach the cluster
                // (within the Projection screen's 70 s read timeout).
                ok = diLink5
                        ? com.overdrive.app.launcher.ClusterCast
                                .startAndAwait(pkg, 60000L)
                        : com.overdrive.app.launcher.ClusterCast
                                .startAfterSettleAndAwait(pkg, 20000L, 45000L);
            }
            response.put("success", ok);
            if (diLink5) {
                response.put("phase",
                        com.overdrive.app.launcher.ClusterCast.getStartPhase());
            }
            if (!ok) {
                String legacyVerdict = diLink5
                        ? ""
                        : com.overdrive.app.surveillance
                                .ClusterProjectionController
                                .legacyProtocolVerdict();
                String di5Failure = diLink5
                        ? com.overdrive.app.launcher.ClusterCast.getLastStartFailure()
                        : "";
                String reason;
                if (!installed) {
                    reason = "not_installed";
                } else if (modeRequired) {
                    reason = "dilink5_mode_required";
                } else if (diLink5 && di5Failure != null
                        && di5Failure.contains("reclaimed display")) {
                    // An OEM cluster app (com.byd.sr / launchermap) kept
                    // re-fronting itself on every shared surface we tried.
                    reason = "oem_cluster_takeover";
                } else if (com.overdrive.app.surveillance
                        .ClusterProjectionController
                        .LEGACY_VERDICT_UNAVAILABLE.equals(legacyVerdict)) {
                    reason = "cluster_service_unavailable";
                } else if (com.overdrive.app.surveillance
                        .ClusterProjectionController
                        .LEGACY_VERDICT_UNSUPPORTED.equals(legacyVerdict)) {
                    reason = "legacy_protocol_rejected";
                } else if (com.overdrive.app.surveillance
                        .ClusterProjectionController
                        .LEGACY_VERDICT_INDETERMINATE.equals(legacyVerdict)) {
                    reason = "recovery_lockout";
                } else {
                    reason = "cast_failed";
                }
                response.put("reason", reason);
                String detail = com.overdrive.app.launcher.ClusterCast.getLastStartFailure();
                if (diLink5 && detail != null
                        && detail.contains("was not resolved before container enable")) {
                    // Kept English in DiLink5ClusterCast for Custom Layouts: show the catalog text.
                    detail = Messages.get("projection.internal_state_failed");
                }
                if (!diLink5 && (detail == null || detail.isEmpty())) {
                    // The verdict detail is diagnostic English: log it, show the verdict's reason.
                    String verdictDetail = com.overdrive.app.surveillance
                            .ClusterProjectionController
                            .legacyProtocolVerdictDetail();
                    if (verdictDetail != null && !verdictDetail.isEmpty()) {
                        logger.warn("cluster-cast legacy verdict: " + verdictDetail);
                    }
                    detail = "cluster_service_unavailable".equals(reason)
                            ? Messages.get("projection.legacy_service_unavailable")
                            : "legacy_protocol_rejected".equals(reason)
                                ? Messages.get("projection.legacy_unsupported")
                                : "recovery_lockout".equals(reason)
                                    ? Messages.get("projection.legacy_command_pending")
                                    : "";
                }
                response.put("error", !installed
                        ? "app is not installed"
                        : (modeRequired
                            ? "DiLink 5 hardware is present but the active vehicle mode is "
                                + com.overdrive.app.camera.dilink5.DiLink5Platform
                                        .currentActiveMode()
                                + "; select DiLink 5 and restart the camera service"
                            : (detail == null || detail.isEmpty()
                                ? Messages.get("projection.cast_unresolved")
                                : detail)));
            }
        } catch (Exception e) {
            logger.warn("cluster-cast failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * Persist (and, when the cluster is idle, live-apply) the cluster transport
     * override. The three-way value mirrors {@code projection.clusterTransport}:
     * {@code auto} (firmware detection), {@code legacy}, {@code dilink5}.
     *
     * <p>Live application is refused while a cast, the cluster map, or a legacy
     * projection is active: flipping the routing under a live session would
     * split its start/stop across two different transports. The persisted value
     * still lands, so the next camera-service restart applies it — the response
     * says which of the two happened ({@code applied} vs {@code restartRequired}).
     */
    private static void handleClusterTransport(OutputStream out, String body)
            throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty())
                    ? new JSONObject() : new JSONObject(body);
            String requested = com.overdrive.app.camera.dilink5.ClusterTransport
                    .normalizeConfigured(req.optString("transport", ""));
            if (requested == null) {
                response.put("success", false);
                response.put("error",
                        "transport must be auto, legacy or dilink5");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            java.util.Map<String, Object> values = new java.util.HashMap<>();
            values.put(
                    com.overdrive.app.camera.dilink5.ClusterTransport.CONFIG_KEY,
                    requested);
            boolean persisted =
                    com.overdrive.app.config.UnifiedConfigManager.updateValues(
                            com.overdrive.app.camera.dilink5.ClusterTransport
                                    .CONFIG_SECTION,
                            values);
            if (!persisted) {
                response.put("success", false);
                response.put("error", "could not persist cluster transport");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            // Live apply only when nothing cluster-side is running on the
            // CURRENT transport. ClusterCast/ClusterMapProjector route their
            // isActive() through the current transport, and the idle check
            // also covers a transient blind-spot open with no holder token.
            boolean busy = com.overdrive.app.launcher.ClusterCast.isActive()
                    || com.overdrive.app.launcher.layout.LayoutModeGate.layoutOwnsAdmission()
                    || com.overdrive.app.navmap.ClusterMapProjector.isActive()
                    || com.overdrive.app.customlayouts.daemon.CustomLayoutsController.ownsCluster()
                    || !com.overdrive.app.surveillance.ClusterProjectionController
                            .isProjectionIdleStatic();
            com.overdrive.app.camera.dilink5.ClusterTransport.Resolution resolved;
            if (busy) {
                resolved = com.overdrive.app.camera.dilink5.ClusterTransport
                        .current();
            } else {
                resolved = com.overdrive.app.camera.dilink5.ClusterTransport
                        .refresh();
                logger.info("cluster transport override applied live: "
                        + requested + " -> " + resolved);
            }
            response.put("success", true);
            response.put("configured", requested);
            response.put("applied", !busy);
            response.put("restartRequired", busy);
            response.put("clusterTransport", resolved.transport);
            response.put("clusterTransportSource", resolved.source);
        } catch (Exception e) {
            logger.warn("cluster-transport failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /** Stop casting + tear down the mirror; the controller restores the gauges when no
     *  other consumer (map / blind-spot) still wants the projection. */
    private static void handleClusterStop(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        try {
            com.overdrive.app.surveillance.ClusterMirrorController.getInstance().stop();
            boolean stopped = com.overdrive.app.launcher.ClusterCast.stop();
            response.put("success", stopped);
            if (!stopped) {
                response.put("error", "cluster projection cleanup incomplete");
            }
        } catch (Exception e) {
            logger.warn("cluster-stop failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /** Resize the LIVE cast app ON the cluster to the given CLUSTER-px bounds (freeform).
     *  Returns {@code applied=false} (not an error) when the feature is off or no cast is
     *  active — the caller treats that as "app stays fullscreen".
     *
     *  <p>{@code commit} (default true) selects the apply strategy: true = gesture release /
     *  preset / restore, running the full escalation ladder and VERIFYING that AMS honoured the
     *  rect; false = a live drag frame, issuing a cheap bounds-only update so the window tracks
     *  the finger without a stack rescan or a shell fallback. */
    private static void handleClusterResize(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            int l = req.optInt("l", 0), t = req.optInt("t", 0);
            int r = req.optInt("r", 0), b = req.optInt("b", 0);
            boolean commit = req.optBoolean("commit", true);
            long expectedGeneration = req.has("sessionGeneration")
                    ? req.getLong("sessionGeneration") : 0L;
            if (expectedGeneration < 0L) {
                throw new IllegalArgumentException("Invalid cast session generation");
            }
            com.overdrive.app.launcher.ClusterCast.ResizeResult result =
                    com.overdrive.app.launcher.ClusterCast.resizeWithResult(
                            l, t, r, b, commit, req.optString("package", ""),
                            expectedGeneration);
            response.put("success", true);
            response.put("applied", result.applied);
            if (result.deferred) response.put("deferred", true);
            if (result.retryable) response.put("retryable", true);
            if (result.blocked) response.put("blocked", true);
            if (!result.mode.isEmpty()) response.put("mode", result.mode);
            if (result.bounds != null && !result.bounds.isEmpty()) {
                response.put("bounds", new JSONObject()
                        .put("l", result.bounds.left).put("t", result.bounds.top)
                        .put("r", result.bounds.right).put("b", result.bounds.bottom));
            }
            if (!result.reason.isEmpty()) response.put("reason", result.reason);
        } catch (Exception e) {
            logger.warn("cluster-resize failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /** Persist a per-app cluster box (panel fractions 0..1) for later UI-less casts. Purely a
     *  config write — it never resizes a live cast (that is {@code cluster-resize}), so the
     *  Projection screen can call it while nothing is being cast. {@code saved=false} means the
     *  rect was rejected as malformed or the write did not land. */
    private static void handleClusterWindow(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            String pkg = req.optString("package", "");
            boolean saved = com.overdrive.app.launcher.ClusterCast.saveWindowFractions(
                    pkg, req.optDouble("l", Double.NaN), req.optDouble("t", Double.NaN),
                    req.optDouble("r", Double.NaN), req.optDouble("b", Double.NaN));
            response.put("success", true);
            response.put("saved", saved);
        } catch (Exception e) {
            logger.warn("cluster-window failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /** Start / move / stop the live head-unit mirror of the cluster. Body:
     *  { "action": "start"|"rect"|"stop", "x":px,"y":px,"w":px,"h":px } (head-unit px). */
    private static void handleClusterMirror(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            String action = req.optString("action", "start");
            com.overdrive.app.surveillance.ClusterMirrorController ctl =
                    com.overdrive.app.surveillance.ClusterMirrorController.getInstance();
            // Optional scaling mode (fit=0 default / fill=1 / zoom=2), sent on start/rect and
            // also settable on its own via action=mode. Absent → FIT (unchanged behaviour).
            boolean hasMode = req.has("mode");
            int scaleMode = req.optInt("mode",
                    com.overdrive.app.surveillance.ClusterMirrorController.SCALE_FIT);
            if ("stop".equals(action)) {
                ctl.stop();
            } else if ("diag".equals(action)) {
                // Device debugging only: resize + capture the mirror layer's actual
                // SurfaceFlinger geometry to a file. No behaviour change on any normal path.
                String path = ctl.captureResizeDiag(req.optInt("w", 0), req.optInt("h", 0));
                response.put("success", true);
                response.put("action", action);
                response.put("diag", path);
                HttpResponse.sendJson(out, response.toString());
                return;
            } else if ("mode".equals(action)) {
                ctl.setScaleMode(scaleMode);
            } else if ("rect".equals(action)) {
                if (hasMode) ctl.setScaleMode(scaleMode);
                ctl.setRect(req.optInt("x", 0), req.optInt("y", 0),
                        req.optInt("w", 0), req.optInt("h", 0));
            } else { // start
                ctl.start(req.optInt("x", 0), req.optInt("y", 0),
                        req.optInt("w", 0), req.optInt("h", 0), scaleMode);
            }
            // Mode is resolved asynchronously on the controller's exec thread; the client
            // polls cluster-mirror-status for the settled mode. Accept here.
            response.put("success", true);
            response.put("action", action);
        } catch (Exception e) {
            logger.warn("cluster-mirror failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /** Cast state + real cluster panel size for the Projection screen. The mirror itself is
     *  driven over the ClusterViewMirrorService Binder channel (a Surface can't ride HTTP),
     *  so this endpoint only reports the cast flag + the panel aspect the UI locks its box to. */
    private static void handleClusterMirrorStatus(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
            response.put("casting", com.overdrive.app.launcher.ClusterCast.isActive());
            JSONObject layouts = com.overdrive.app.launcher.ClusterLayouts.status();
            response.put("layouts", layouts);
            response.put("layoutActive", layouts.optBoolean("active"));
            response.put("layoutBusy", layouts.optBoolean("busy"));
            response.put("layoutGeneration", layouts.optLong("generation"));
            response.put("layoutPresetId", layouts.optString("presetId"));
            response.put("vehicleMode",
                    com.overdrive.app.camera.dilink5.DiLink5Platform
                            .currentActiveMode());
            response.put("dilink5Hardware",
                    com.overdrive.app.camera.dilink5.DiLink5Platform
                            .hasDiLink5CameraHardware());
            com.overdrive.app.camera.dilink5.ClusterTransport.Resolution
                    transport = com.overdrive.app.camera.dilink5
                            .ClusterTransport.current();
            response.put("clusterTransport", transport.transport);
            response.put("clusterTransportSource", transport.source);
            // The CONFIGURED override (auto/legacy/dilink5) so the Projection
            // screen's transport control reflects the persisted choice, which
            // may differ from the resolved transport until a service restart.
            String configuredTransport = "auto";
            try {
                org.json.JSONObject projCfg =
                        com.overdrive.app.config.UnifiedConfigManager.loadConfig()
                                .optJSONObject(
                                        com.overdrive.app.camera.dilink5
                                                .ClusterTransport.CONFIG_SECTION);
                String normalized = com.overdrive.app.camera.dilink5
                        .ClusterTransport.normalizeConfigured(
                                projCfg != null
                                        ? projCfg.optString(
                                                com.overdrive.app.camera.dilink5
                                                        .ClusterTransport.CONFIG_KEY,
                                                "auto")
                                        : "auto");
                if (normalized != null) configuredTransport = normalized;
            } catch (Throwable ignored) {}
            response.put("clusterTransportConfigured", configuredTransport);
            JSONObject di5AppProjectionSnapshot = null;
            if (!com.overdrive.app.camera.dilink5.ClusterTransport.LEGACY.equals(transport.transport)) {
                org.json.JSONObject projectionConfig = null;
                try {
                    projectionConfig = com.overdrive.app.config.UnifiedConfigManager
                            .loadConfig().optJSONObject("projection");
                } catch (Throwable ignored) {}
                com.overdrive.app.launcher.dilink5.cluster.DiLink5ProjectionConfig di5Config =
                        com.overdrive.app.launcher.dilink5.cluster.DiLink5ProjectionConfig
                                .from(projectionConfig);
                response.put("projectionPathConfigured", di5Config.getTransport().getWire());
                response.put("projectionTargetConfigured", di5Config.getTarget().getWire());
                if (com.overdrive.app.camera.dilink5.ClusterTransport.AAOS_HDMI.equals(transport.transport)) {
                    android.content.Context context = com.overdrive.app.daemon.CameraDaemon.getAppContext();
                    response.put("sealion7FullHdmiSupported",
                            context != null && Sealion7HdmiProjection.isSupported(context));
                    response.put(Sealion7HdmiProjection.CONFIG_KEY, Sealion7HdmiProjection.isWindowSwitchOn(projectionConfig));
                    // #1827: opt-in test mode for untested HDMI-cluster head units (never a measured Sealion 7 build or D50F).
                    boolean experimentHeadUnit = Sealion7HdmiProjection.isExperimentHeadUnit();
                    boolean experimentOn = experimentHeadUnit && Sealion7HdmiProjection.isExperimentOn(projectionConfig);
                    response.put("di5HdmiExperimentAvailable", experimentHeadUnit);
                    response.put(Sealion7HdmiProjection.EXPERIMENT_KEY, experimentOn);
                    // Logged once per change; switching the test mode off also retries a pending instrument restore now.
                    if (experimentHeadUnit && com.overdrive.app.launcher.dilink5.cluster.Di5HdmiExperimentDiagnostics
                            .switchObserved(context, experimentOn) && !experimentOn) {
                        com.overdrive.app.launcher.DiLink5ClusterCast.onInstrumentAccOn();
                    }
                }
                if (com.overdrive.app.remoteaccess.KeyFobD50fExperiment.isD50f()) {
                    response.put("d50fClusterDisplayAvailable", true);
                    response.put(com.overdrive.app.launcher.dilink5.cluster.D50fClusterDisplay.CONFIG_KEY,
                            com.overdrive.app.launcher.dilink5.cluster.D50fClusterDisplay.isOn(projectionConfig));
                }
                response.put("di5HostedWidthPercent", di5Config.getWidthPercent());
                response.put("di5HostedHeightPercent", di5Config.getHeightPercent());
                response.put("di5HostedXOffsetPercent", di5Config.getXOffsetPercent());
                response.put("di5HostedYOffsetPercent", di5Config.getYOffsetPercent());
                response.put("di5HostedContentScalePercent", di5Config.getContentScalePercent());
                response.put("di5DirectScalePercent", di5Config.getDirectScalePercent());
                di5AppProjectionSnapshot =
                        com.overdrive.app.launcher.DiLink5ClusterCast
                                .currentAppProjectionSnapshot();
                response.put("projectionPathActive",
                        di5AppProjectionSnapshot.get("projectionPathActive"));
                response.put("castSessionGeneration",
                        di5AppProjectionSnapshot.get("castSessionGeneration"));
                response.put("hostedProjectionBounds",
                        di5AppProjectionSnapshot.get("hostedProjectionBounds"));
                response.put("factoryMiniMap", di5AppProjectionSnapshot.get("factoryMiniMap"));
                response.put("miniMapProjectionBounds", di5AppProjectionSnapshot.get("miniMapProjectionBounds"));
                response.put("physicalDisplayId",
                        com.overdrive.app.launcher.DiLink5ClusterCast
                                .currentTargetDisplayId());
                response.put("contentDisplayId",
                        com.overdrive.app.launcher.DiLink5ClusterCast
                                .currentContentDisplayId());
                response.put("castPhase",
                        com.overdrive.app.launcher.ClusterCast.getStartPhase());
                response.put("castError",
                        com.overdrive.app.launcher.ClusterCast.getLastStartFailure());
                response.put("carPlayCluster",
                        com.overdrive.app.launcher.DiLink5ClusterCast.currentCarPlayClusterStatus());
            } else {
                // Legacy transport: expose the recovery/protocol verdict so
                // the UI can explain a block instead of a bare "cast failed"
                // (unavailable / unsupported / indeterminate lockout).
                response.put("legacyVerdict",
                        com.overdrive.app.surveillance
                                .ClusterProjectionController
                                .legacyProtocolVerdict());
                response.put("legacyVerdictDetail",
                        com.overdrive.app.surveillance
                                .ClusterProjectionController
                                .legacyProtocolVerdictDetail());
                response.put("legacyAdmissionBlocked",
                        com.overdrive.app.surveillance
                                .ClusterProjectionController
                                .isLegacyProjectionAdmissionBlocked());
            }
            // WHICH package is on the cluster. The UI needs this because the resize box acts on the
            // CAST app, while the spinner reflects the user's next PICK — the two diverge as soon as
            // the user browses the list during a live cast. Without it the UI would key its geometry
            // (and its restore-on-select) to the spinner and reshape the cast app to another app's
            // remembered rect. Empty string when nothing is cast.
            String castPkg = di5AppProjectionSnapshot != null
                    ? di5AppProjectionSnapshot.optString("castPackage", "")
                    : com.overdrive.app.launcher.ClusterCast.getCastPackage();
            response.put("castPackage", castPkg != null ? castPkg : "");
            // Shared _0 and _1 can differ in height. The mirror can still hold the previous
            // display's size while the new session is already accepting physical window bounds.
            int pw = di5AppProjectionSnapshot != null ? di5AppProjectionSnapshot.optInt("panelW") : 0;
            int ph = di5AppProjectionSnapshot != null ? di5AppProjectionSnapshot.optInt("panelH") : 0;
            if (pw <= 1 || ph <= 1) {
                try {
                    com.overdrive.app.surveillance.ClusterViewMirrorService vm =
                            com.overdrive.app.surveillance.ClusterViewMirrorService.getInstance();
                    pw = vm.currentClusterW();
                    ph = vm.currentClusterH();
                } catch (Throwable ignored) {}
            }
            if (pw <= 1 || ph <= 1) {
                try {
                    android.content.Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
                    if (ctx != null) {
                        android.graphics.Point p =
                                com.overdrive.app.surveillance.BsNativeLayer.clusterDisplaySize(ctx);
                        pw = p.x; ph = p.y;
                    }
                } catch (Throwable ignored) {}
            }
            response.put("panelW", pw);
            response.put("panelH", ph);
        } catch (Exception e) {
            logger.warn("cluster-mirror-status failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /** Relay a tap/swipe (mirror-SURFACE px, sx/sy) into the projected app; the relay inverts
     *  the live view-mirror projection to reach the right cluster pixel. */
    private static void handleClusterTouch(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            String type = req.optString("type", "tap");
            // Coordinates are mirror-SURFACE px (sx/sy); the relay inverts them through the
            // live view-mirror projection mapping to cluster px.
            boolean ok;
            if ("swipe".equals(type)) {
                ok = com.overdrive.app.surveillance.ClusterInputRelay.swipe(
                        req.optDouble("sx", 0), req.optDouble("sy", 0),
                        req.optDouble("sx2", 0), req.optDouble("sy2", 0),
                        req.optInt("ms", 0), req.optLong("layoutGeneration", 0L));
            } else {
                ok = com.overdrive.app.surveillance.ClusterInputRelay.tap(
                        req.optDouble("sx", 0), req.optDouble("sy", 0),
                        req.optLong("layoutGeneration", 0L));
            }
            response.put("success", ok);
            if (!ok) response.put("error", "no safe cluster display target");
        } catch (Exception e) {
            logger.warn("cluster-touch failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    private static boolean isAccConfirmedOn() {
        return com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative()
                && com.overdrive.app.monitor.AccMonitor.isAccOn();
    }

    /** Live steering-wheel angle in degrees, sign as the car reports it; omitted while off. */
    private static void putLiveSteering(JSONObject response, boolean accOn) throws Exception {
        if (!accOn) return;
        int angle = BydDataCollector.getInstance().readSteeringNow();
        if (angle != BydVehicleData.UNAVAILABLE) response.put("steeringAngleDeg", angle);
    }

    /**
     * Returns current vehicle state relevant to the control page:
     * doors, windows, trunk, lock status, SOC, range.
     */
    private static void handleGetState(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        boolean diLink5Selected =
                com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
        response.put("dilink5", diLink5Selected);
        response.put("iviRebootAvailable", true);
        BydDataCollector collector = BydDataCollector.getInstance();
        BydVehicleData data = collector.getData();
        putBatteryHeatStatus(response, data, BydCloudDataProvider.getInstance().getSnapshot(),
                System.currentTimeMillis());

        if (data == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.vehicle_data_unavailable"));
            HttpResponse.sendJson(out, response.toString());
            return;
        }

        response.put("success", true);
        putLiveSteering(response, isAccConfirmedOn());

        // Door lock status: 1=locked, 2=unlocked, -1=unknown
        // Index: 0=LF, 1=RF, 2=LR, 3=RR, 4=trunk, 5=unused, 6=overall(derived)
        //
        // The BYDAutoDoorLockDevice service does not expose lock state to user-UID
        // processes on most BYD firmwares (returns INVALID(0) for every area).
        // So we overlay the BYD cloud snapshot's per-door lock fields here. If
        // both the SDK and cloud are unavailable, values stay at -1.
        // BYD bodywork SDK area numbering swaps L↔R on the FRONT axis vs the
        // physical doors: array index 0 (SDK "LEFT_FRONT") is physically
        // right-front, index 1 is left-front. The REAR axis on this car
        // matches the SDK declaration as-is — see DoorEventNotifier for the
        // open/close-event side of this mapping. The rear pair below is a
        // pre-existing assumption from this code path and has not yet been
        // field-verified for lock state; if a single-door bench test on a
        // real car shows rear lock state arriving with the same asymmetric
        // pattern, swap [2]↔[3] back to SDK order ([2]=lr, [3]=rr).
        // Lock state — three layers, in priority order:
        //
        //   1. OTA fast-path: BYDAutoOtaDevice.getLFDoorLockState(). LF only,
        //      verified live ACC=OFF on DiLink 3.0 with ~1.5s latency.
        //      Overlays SDK and cloud for the LF cell.
        //   2. Cloud snapshot: full 4-door state via MQTT (fills RF/LR/RR).
        //      Lags 1-2s vs OTA on this trim, so for LF the OTA value wins
        //      when both are available.
        //   3. Local SDK device array (data.doorLockStatus[]): typically all
        //      INVALID(0) ACC=OFF on this trim. Kept as the base layer in
        //      case some firmware exposes any door state.
        //
        // The web UI consumes 1=locked, 2=unlocked, -1=unknown. Cloud's raw
        // semantics (1=unlocked, 2=locked) are inverted via cloudLockToApi.
        // The OTA layer reports SDK semantics (1=UNLOCK, 2=LOCK) which we
        // also invert on output.
        JSONObject doors = new JSONObject();
        int sdkOverall = -1;
        if (data.doorLockStatus != null && data.doorLockStatus.length >= 7) {
            boolean diLink5 =
                    com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
            doors.put("rf", localLockToApi(data.doorLockStatus[0], diLink5));
            doors.put("lf", localLockToApi(data.doorLockStatus[1], diLink5));
            doors.put("rr", localLockToApi(data.doorLockStatus[2], diLink5));
            doors.put("lr", localLockToApi(data.doorLockStatus[3], diLink5));
            doors.put("trunk", localLockToApi(data.doorLockStatus[4], diLink5));
            doors.put("hood", localLockToApi(data.doorLockStatus[5], diLink5));
            int mappedOverall =
                    localLockToApi(data.doorLockStatus[6], diLink5);
            doors.put("overall", mappedOverall);
            if (mappedOverall == 1 || mappedOverall == 2) {
                sdkOverall = mappedOverall;
                doors.put("source", "sdk");
                doors.put("scope", "vehicle");
            }
        }

        // Track which source authoritatively set the driver door so we can derive
        // `overall` correctly when cloud is missing. -1 = no authoritative read yet.
        // BYD's front-axis labels are driver-relative (see DoorEventNotifier), so the
        // OTA "LF" getter is the DRIVER door; it is painted on the driver's side.
        int otaLf = -1;
        String driverCell = isRightHandDrive() ? "rf" : "lf";
        int cloudOverall = -1;
        boolean cloudAvailable = false;

        // PRIMARY: OTA LF fast-path — the same live SDK read the surveillance
        // lock gate trusts (CameraDaemon.readDoorLockStatus). Works ACC=OFF
        // with ~1.5s latency; this is the freshest signal we have.
        try {
            android.content.Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (ctx != null) {
                Object otaDevice = com.overdrive.app.byd.BydDeviceHelper.getPolledDevice(
                    "android.hardware.bydauto.ota.BYDAutoOtaDevice", ctx);
                if (otaDevice != null) {
                    Object v = com.overdrive.app.byd.BydDeviceHelper.callGetter(
                        otaDevice, "getLFDoorLockState");
                    if (v instanceof Number) {
                        int sdkState = ((Number) v).intValue();
                        // 1=UNLOCK, 2=LOCK in SDK convention → API: 2=unlocked, 1=locked.
                        if (sdkState == 2) otaLf = 1;       // LOCKED → API=1
                        else if (sdkState == 1) otaLf = 2;  // UNLOCKED → API=2
                    }
                }
            }
        } catch (Throwable t) {
            logger.debug("ota-lock overlay failed: " + t.getMessage());
        }

        // FALLBACK: cloud overlay (full 4-door), gated on freshness. A cloud
        // snapshot older than LOCK_STATE_MAX_AGE_MS is skipped entirely —
        // hasValidLockState() stays true forever once any door has ever
        // reported, so without the isLockStateFresh() gate an hours-old
        // snapshot kept painting all four pills AND won `overall` over the
        // live OTA read (glance showed "Locked" while the driver door was
        // open-and-unlocked). Every other lock consumer already pairs the
        // two checks (BydCloudDataProvider.isLockStateFresh, the listener
        // replay, refreshLockStateIfStale); this was the odd one out.
        try {
            com.overdrive.app.byd.cloud.BydCloudDataProvider provider =
                    com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance();
            // Trigger an on-demand REST refresh if our cached snapshot is
            // stale. The call is internally rate-limited (30s cooldown) and
            // runs asynchronously; the *current* snapshot is used to render
            // this response, but the next request will see fresh data.
            new Thread(provider::refreshLockStateIfStale, "CloudLockRefresh").start();
            com.overdrive.app.byd.cloud.VehicleCloudSnapshot cs = provider.getSnapshot();
            if (cs != null && cs.isLockStateFresh() && cs.hasValidLockState()) {
                cloudAvailable = true;
                int lf = cloudLockToApi(cs.leftFrontDoorLock);
                int rf = cloudLockToApi(cs.rightFrontDoorLock);
                int lr = cloudLockToApi(cs.leftRearDoorLock);
                int rr = cloudLockToApi(cs.rightRearDoorLock);
                if (lf != -1) doors.put("lf", lf);
                if (rf != -1) doors.put("rf", rf);
                if (lr != -1) doors.put("lr", lr);
                if (rr != -1) doors.put("rr", rr);
                if (cs.isAnyUnlocked()) cloudOverall = 2;
                else if (cs.isAllLocked()) cloudOverall = 1;
                if (cloudOverall != -1) {
                    doors.put("overall", cloudOverall);
                    doors.put("scope", "vehicle");
                }
                doors.put("source", "cloud");
            }
        } catch (Exception e) {
            logger.debug("cloud-lock overlay failed: " + e.getMessage());
        }

        // Merge: the live OTA read is the primary signal (same priority the
        // surveillance lock gate uses — OTA first, cloud secondary), so it
        // always wins the driver's cell, and an OTA "unlocked" also wins `overall`:
        // the driver door being unlocked makes the vehicle unlocked no matter
        // what the (up to 5-min-old) cloud snapshot claims. Cloud keeps
        // `overall` only for states OTA cannot see — e.g. all-locked
        // confirmation or a REAR door left unlocked while LF is locked.
        if (otaLf != -1) {
            // A cloud snapshot whose driver door disagrees with the live read predates the latest
            // lock change (it can be up to 5 min old), so its other doors are stale too: show
            // them as unknown rather than as unlocked doors on a car that was just locked.
            int cloudDriver = cloudAvailable ? doors.optInt(driverCell, -1) : -1;
            if (cloudDriver != -1 && cloudDriver != otaLf) {
                doors.put("lf", -1);
                doors.put("rf", -1);
                doors.put("lr", -1);
                doors.put("rr", -1);
            }
            doors.put(driverCell, otaLf);
            if (cloudAvailable) {
                // Derive `overall` from the MERGED per-door cells, not from
                // cloud's own unmerged view: cloud's LF cell can lag the OTA
                // read by seconds (MQTT) to minutes (REST snapshot), and
                // deriving from cloud's cells let its stale LF flip `overall`
                // to "unlocked" after the user had already locked up (payload
                // read lf=locked, overall=unlocked — self-contradictory).
                int mLf = doors.optInt("lf", -1);
                int mRf = doors.optInt("rf", -1);
                int mLr = doors.optInt("lr", -1);
                int mRr = doors.optInt("rr", -1);
                boolean anyUnlocked = mLf == 2 || mRf == 2 || mLr == 2 || mRr == 2;
                boolean allLocked = mLf == 1 && mRf == 1 && mLr == 1 && mRr == 1;
                if (anyUnlocked) {
                    // Definitive even with some cells unknown: one unlocked
                    // door makes the vehicle unlocked.
                    doors.put("overall", 2);
                    doors.put("scope", "vehicle");
                } else if (allLocked) {
                    doors.put("overall", 1);
                    doors.put("scope", "vehicle");
                } else {
                    // Some doors unknown, none unlocked: OTA still knows the
                    // driver door — publish that rather than nothing, scoped
                    // honestly so the UI never claims whole-car state.
                    doors.put("overall", otaLf);
                    doors.put("scope", "driver_door");
                }
                doors.put("source", "ota+cloud");
            } else {
                // No fresh cloud: an OTA reading describes the driver door
                // only. Keep publishing it as `overall` for compatibility
                // with the surveillance lock gate, but label the scope
                // honestly so presentation layers never call it whole-car.
                if (sdkOverall == -1) {
                    doors.put("overall", otaLf);
                    doors.put("scope", "driver_door");
                    doors.put("source", "ota");
                } else if (sdkOverall != otaLf) {
                    // The two layers disagree: OTA is the fresher read, so it wins
                    // for `overall` — but only the driver door is actually known.
                    // Keeping the SDK value under scope "vehicle" made the payload
                    // self-contradictory (lf unlocked, overall locked).
                    doors.put("overall", otaLf);
                    doors.put("scope", "driver_door");
                    doors.put("source", "sdk+ota");
                } else {
                    doors.put("scope", "vehicle");
                    doors.put("source", "sdk+ota");
                }
            }
        }
        response.put("doors", doors);

        // Door/lid OPEN state (distinct from lock state above). Live SDK/manager read that
        // works parked; each key is present only when the state is known (open/closed),
        // omitted when the trim doesn't report it — never guessed. Mirrors `windowOpen`.
        JSONObject doorOpen = new JSONObject();
        try {
            int[] ds = collector.readAllDoorOpenStates();
            String[] doorOpenKeys = {"lf", "rf", "lr", "rr", "hood", "trunk", "fuelCap"};
            for (int i = 0; i < doorOpenKeys.length && i < ds.length; i++) {
                if (ds[i] == 0 || ds[i] == 1) doorOpen.put(doorOpenKeys[i], ds[i] == 1);
            }
        } catch (Exception e) {
            logger.debug("doorOpen read failed: " + e.getMessage());
        }
        response.put("doorOpen", doorOpen);

        // Exact local percentage stays authoritative. If it is unavailable, use the local
        // open/closed getter and then a fresh cloud snapshot. A coarse OPEN never becomes 100%.
        JSONObject windows = new JSONObject();
        JSONObject windowOpen = new JSONObject();
        VehicleCloudSnapshot cloudWindows = null;
        try {
            VehicleCloudSnapshot snapshot =
                    com.overdrive.app.byd.cloud.BydCloudDataProvider
                            .getInstance().getSnapshot();
            if (snapshot != null && snapshot.isWindowStateFresh()) {
                cloudWindows = snapshot;
            }
        } catch (Exception e) {
            logger.debug("window cloud overlay failed: " + e.getMessage());
        }

        String[] sideKeys = {"lf", "rf", "lr", "rr"};
        for (int i = 0; i < sideKeys.length; i++) {
            int percent = data.windowOpenPercent != null
                    && data.windowOpenPercent.length > i
                    ? data.windowOpenPercent[i] : -1;
            int localState = isValidWindowPercent(percent)
                    ? -1 : collector.readWindowOpenState(i + 1);
            int openState = resolveWindowOpenState(
                    percent, localState, cloudWindowStateAt(cloudWindows, i));
            if (!isValidWindowPercent(percent) && openState == 0) {
                percent = 0;
            }
            windows.put(sideKeys[i], percent);
            if (openState >= 0) {
                windowOpen.put(sideKeys[i], openState == 1);
            }
        }
        if (data.windowOpenPercent != null && data.windowOpenPercent.length >= 5) {
            windows.put("sunroof", data.windowOpenPercent[4]);
        }
        if (data.windowOpenPercent != null && data.windowOpenPercent.length >= 6) {
            windows.put("sunshade", data.windowOpenPercent[5]);
        }
        response.put("windows", windows);
        response.put("windowOpen", windowOpen);

        // Trunk/tailgate status from extended bodywork
        JSONObject trunk = new JSONObject();
        // Back door status from feature ID (if available in toJson)
        // We use doorLockStatus[4] for trunk lock, and check body door status flags
        if (data.doorLockStatus != null && data.doorLockStatus.length >= 5) {
            trunk.put(
                    "lockStatus",
                    com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()
                            ? cloudLockToApi(data.doorLockStatus[4])
                            : data.doorLockStatus[4]);
        }
        // Trunk OPEN state (from the same door-open read above), when known.
        if (doorOpen.has("trunk")) {
            trunk.put("open", doorOpen.getBoolean("trunk"));
        }
        response.put("trunk", trunk);

        // Sunroof
        JSONObject sunroof = new JSONObject();
        if (data.sunroofState != BydVehicleData.UNAVAILABLE) {
            sunroof.put("state", data.sunroofState);
        }
        if (data.sunroofPosition != BydVehicleData.UNAVAILABLE) {
            sunroof.put("position", data.sunroofPosition);
        }
        response.put("sunroof", sunroof);

        // Battery info for display
        JSONObject battery = new JSONObject();
        if (!Double.isNaN(data.socPercent)) battery.put("soc", data.socPercent);
        if (data.elecRangeKm != BydVehicleData.UNAVAILABLE) battery.put("rangeKm", data.elecRangeKm);
        if (data.bodyworkRangeKm != BydVehicleData.UNAVAILABLE) battery.put("bodyworkRangeKm", data.bodyworkRangeKm);
        response.put("battery", battery);

        // Odometer: lifetime total plus the EV/HEV split (DM-i). A key is omitted when
        // the vehicle doesn't report that value, so a consumer can tell "no split on
        // this vehicle" (e.g. a BEV has no hevKm) apart from a real zero.
        JSONObject odometer = new JSONObject();
        if (data.totalMileageKm != BydVehicleData.UNAVAILABLE) odometer.put("totalKm", data.totalMileageKm);
        if (data.evMileageKm != BydVehicleData.UNAVAILABLE) odometer.put("evKm", data.evMileageKm);
        if (data.hevMileageKm != BydVehicleData.UNAVAILABLE) odometer.put("hevKm", data.hevMileageKm);
        response.put("odometer", odometer);

        // Lights
        JSONObject lights = new JSONObject();
        boolean diLink5 =
                com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
        putLightState(lights, data, diLink5);
        if (!diLink5 || data.ambientColourKnown) {
            lights.put("ambientColour", data.ambientColour);
        }
        // Ambient main switch as a tri-state: true / false / omitted-when-unreadable, so a UI
        // can tell "off" apart from "this trim doesn't report it".
        if (data.ambientEnabled != BydVehicleData.UNAVAILABLE) {
            lights.put("ambientEnabled", data.ambientEnabled == 1);
        }
        if (data.readingLight != BydVehicleData.UNAVAILABLE) {
            lights.put("readingLight", data.readingLight == 1);
        }
        lights.put("ambientOptions", new JSONArray(
                diLink5 ? diLink5AmbientOptions() : LightConstants.AMBIENT_COLOURS));
        response.put("lights", lights);

        // ADAS
        JSONObject adas = new JSONObject();
        if (!diLink5 || data.speedLimitWarningKnown) {
            adas.put("speedLimitWarning", data.speedLimitWarning);
        }
        response.put("adas", adas);

        // Setting
        JSONObject setting = new JSONObject();
        if (data.childPresenceDetection >= 1
                && data.childPresenceDetection <= 3) {
            setting.put("childPresenceDetection",
                    data.childPresenceDetection == 1
                            || data.childPresenceDetection == 3);
        }
        response.put("setting", setting);

        // Seats — heating/cooling levels for driver/passenger ([0-2], 0=off)
        JSONObject seats = new JSONObject();
        if (data.seatHeat != null && data.seatHeat.length > 0) {
            JSONArray heat = new JSONArray();
            for (int v : data.seatHeat) {
                heat.put(v == BydVehicleData.UNAVAILABLE ? JSONObject.NULL : v);
            }
            seats.put("heat", heat);
        }
        if (data.seatCool != null && data.seatCool.length > 0) {
            JSONArray cool = new JSONArray();
            for (int v : data.seatCool) {
                cool.put(v == BydVehicleData.UNAVAILABLE ? JSONObject.NULL : v);
            }
            seats.put("cool", cool);
        }
        seats.put("ventilatedSupported", collector.isSeatVentilationSupported());
        if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
            JSONArray support = new JSONArray();
            for (int position = 1; position <= 2; position++) {
                Boolean supported =
                        collector.getSeatVentilationSupport(position);
                support.put(supported != null
                        ? supported : JSONObject.NULL);
            }
            seats.put("ventilatedSupportedBySeat", support);
        }
        // 3 on a seat that has a max cooling level, so the page can offer it.
        JSONArray coolTop = new JSONArray();
        // The same for heating: 3 on a seat that proved a third level, else 2.
        JSONArray heatTop = new JSONArray();
        for (int position = 1; position <= 2; position++) {
            coolTop.put(collector.getSeatCoolingTopLevel(position));
            heatTop.put(collector.getSeatHeatingTopLevel(position));
        }
        seats.put("coolTopLevel", coolTop);
        seats.put("heatTopLevel", heatTop);
        // Equipment the car says it lacks, so the page can disable those tiles. Unknown is
        // left out (seat heat as null), which keeps the control usable.
        JSONArray heatSupport = new JSONArray();
        for (int position = 1; position <= 2; position++) {
            Boolean supported = collector.getSeatHeatingSupport(position);
            heatSupport.put(supported != null ? supported : JSONObject.NULL);
        }
        seats.put("heatSupportedBySeat", heatSupport);
        // #1844: the SDK's seat positions are driver (1) / passenger (2); the page lays them out by
        // side. Only the car's own answer moves the driver to the right (DiLink 5's steering-wheel
        // setting, else DiLink 3's market as BYD's DiCar reads it): the app's driveSide defaults to
        // "rhd" and would swap the tiles on every left-hand-drive car that never set it.
        seats.put("rightHandDrive", com.overdrive.app.byd.DriveSide.rightHandDrive(false));
        Boolean wheelSupported = collector.getSteeringWheelHeatSupport();
        if (wheelSupported != null) seats.put("steeringHeatSupported", wheelSupported.booleanValue());
        android.content.Context runtime = collector.getRuntimeContext();
        if (runtime != null && com.overdrive.app.byd.BodyworkSeatProbe.seatPositionUnsupported(runtime)) {
            seats.put("memorySupported", false);
        }
        // Steering-wheel heater. Local read first (2=on/1=off), then the cloud snapshot's
        // own wire domain. The key is omitted entirely when neither source answered, so the
        // UI shows an unknown toggle rather than asserting "off".
        int wheelHeat = data.steeringWheelHeat;
        if (wheelHeat == 1 || wheelHeat == 2) {
            seats.put("steeringHeat", wheelHeat == 2);
        } else {
            try {
                com.overdrive.app.byd.cloud.VehicleCloudSnapshot cs =
                        com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance().getSnapshot();
                if (cs != null && cs.isTelemetryFresh() && cs.hasSteeringWheelHeatState()) {
                    // steeringWheelHeatWireState(): 1=on, 3=off.
                    seats.put("steeringHeat", cs.steeringWheelHeatWireState() == 1);
                }
            } catch (Exception e) {
                logger.debug("steering-heat cloud overlay failed: " + e.getMessage());
            }
        }
        response.put("seats", seats);

        // Legacy snapshots need the power-level gate to suppress stale AC state.
        // DiLink 5 refreshes these fields directly and may not expose powerLevel.
        JSONObject climate = new JSONObject();
        boolean vehiclePoweredOn = (data.powerLevel != BydVehicleData.UNAVAILABLE && data.powerLevel >= 2);
        if (data.acStartState != BydVehicleData.UNAVAILABLE) {
            climate.put("acOn",
                    (diLink5 || vehiclePoweredOn) && data.acStartState == 1);
        }
        if (data.hasFreshCabinTemperature() && !Double.isNaN(data.insideTempC)) {
            climate.put("insideTempC", data.insideTempC);
        }
        if (data.acWindMode != BydVehicleData.UNAVAILABLE) climate.put("windMode", data.acWindMode);
        if (data.acFanLevel != BydVehicleData.UNAVAILABLE
                && (diLink5 || vehiclePoweredOn)) {
            climate.put("fanLevel", data.acFanLevel);
        }
        if (data.tempUnit != BydVehicleData.UNAVAILABLE) {
            climate.put("tempUnit", data.tempUnit);
        }
        if (data.acSetpointDriver != BydVehicleData.UNAVAILABLE
                && (diLink5 || vehiclePoweredOn)) {
            climate.put("setpointDriver",
                    climateSetpointToCelsius(data.acSetpointDriver));
        }
        if (data.acSetpointPassenger != BydVehicleData.UNAVAILABLE
                && (diLink5 || vehiclePoweredOn)) {
            climate.put("setpointPassenger",
                    climateSetpointToCelsius(data.acSetpointPassenger));
        }
        Boolean remoteClimateActive = remoteClimateActive();
        if (remoteClimateActive != null) {
            climate.put("remoteClimateActive", remoteClimateActive.booleanValue());
        }
        // DiLink 3 only, while powered (same staleness rule as the setpoints above). A key is
        // omitted when its read did not answer.
        if (!diLink5 && vehiclePoweredOn) {
            String windModeName = com.overdrive.app.byd.AcVentControl.windModeName(data.acWindMode);
            if (windModeName != null) climate.put("windModeName", windModeName);
            if (data.acCycleMode == 0 || data.acCycleMode == 1) {
                climate.put("recirculation", data.acCycleMode == 1);
            }
            JSONObject live = climateLiveReadbacks(collector);
            java.util.Iterator<String> keys = live.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                climate.put(key, live.get(key));
            }
        }
        response.put("climate", climate);

        // Tyres — per-corner pressure (kPa + PSI), temperature, and the three
        // independent state enums (pressure under/over, slow/fast leak, signal
        // lost). Indexed [FL, FR, RL, RR]. The web UI's tyre callouts read this
        // block directly; if any required source is missing the corner falls
        // back to {available:false} so the UI shows a grey "no signal" state.
        JSONObject tyres = new JSONObject();
        boolean anyTyrePressure = false;
        if (data.tyrePressure != null) {
            for (int pressure : data.tyrePressure) {
                if (pressure > 0 && pressure != BydVehicleData.UNAVAILABLE) {
                    anyTyrePressure = true;
                    break;
                }
            }
        }
        if (data.tyrePressure != null
                || data.tyrePressureState != null
                || data.tyreAirLeakState != null
                || data.tyreSignalState != null
                || data.tyreTemperature != null) {
            String[] keys = { "fl", "fr", "rl", "rr" };
            for (int i = 0; i < keys.length; i++) {
                JSONObject t = new JSONObject();
                int kPa = (data.tyrePressure != null && i < data.tyrePressure.length)
                        ? data.tyrePressure[i] : BydVehicleData.UNAVAILABLE;
                if (kPa != BydVehicleData.UNAVAILABLE && kPa > 0) {
                    t.put("kPa", kPa);
                    // PSI = kPa * 0.1450377 (matches the OEM vehicle-control app
                    // UnitFormatter conversion). One decimal place is
                    // enough to distinguish ±3 kPa steps the BYD TPMS
                    // actually reports — integer rounding collapses
                    // 247/250/253 kPa all to 36 psi, hiding real change.
                    double psi = kPa * 0.1450377;
                    t.put("psi", Math.round(psi * 10.0) / 10.0);
                }
                if (data.tyreTemperature != null && i < data.tyreTemperature.length
                        && data.tyreTemperature[i] != BydVehicleData.UNAVAILABLE) {
                    t.put("temperatureC", data.tyreTemperature[i]);
                }
                if (data.tyrePressureState != null
                        && i < data.tyrePressureState.length
                        && data.tyrePressureState[i] != BydVehicleData.UNAVAILABLE) {
                    t.put("pressureState", data.tyrePressureState[i]);
                }
                if (data.tyreAirLeakState != null
                        && i < data.tyreAirLeakState.length
                        && data.tyreAirLeakState[i] != BydVehicleData.UNAVAILABLE) {
                    t.put("airLeakState", data.tyreAirLeakState[i]);
                }
                if (data.tyreSignalState != null
                        && i < data.tyreSignalState.length
                        && data.tyreSignalState[i] != BydVehicleData.UNAVAILABLE) {
                    t.put("signalState", data.tyreSignalState[i]);
                }
                // Available = we got at least one valid pressure reading.
                t.put("available", t.has("kPa"));
                tyres.put(keys[i], t);
            }
        }
        tyres.put("available", anyTyrePressure);
        // The user's configured limits ride along with the readings so the web
        // UI colours corners against the SAME numbers that drive notifications
        // instead of its own hardcoded PSI literals. Always emitted (even when
        // no tyre data is available) so the client can paint the limits in its
        // legend regardless. kPa, already clamped + invariant-checked.
        try {
            tyres.put("limits",
                    com.overdrive.app.config.UnifiedConfigManager.getTyreThresholds());
        } catch (Throwable ignored) {
            // Non-fatal: the client falls back to its built-in defaults.
        }
        response.put("tyres", tyres);

        // Engine telemetry block was removed: the BYD Auto SDK's
        // engineCoolantLevel / oilLevel / waterTempC / gearMode feeds
        // were producing unreliable values on the test PHEV
        // (cold-engine sentinels, conflicting Engine vs Setting device
        // readings, raw 28/254 oil dipstick that the OEM vehicle-control app itself
        // refuses to display). Don't reintroduce without verifying each
        // field against the cluster's own readout first.

        response.put("timestamp", data.timestamp);
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * Returns BYD Cloud connection status.
     */
    private static void handleCloudStatus(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        BydCloudConfig config = BydCloudConfig.fromUnifiedConfig();
        response.put("success", true);
        response.put("configured", config.isConfigured());
        response.put("verified", config.isVerified());
        response.put("enabled", config.enabled);
        // Whether lock / unlock / flash / find-car have a local rail when no account is set up,
        // and whether the vehicle-power tiles can be offered at all.
        response.put("localRemoteKey", com.overdrive.app.byd.RemoteKeyControl.isAvailable(
                com.overdrive.app.byd.BydDataCollector.getInstance().getRuntimeContext()));
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * Returns the cloud-derived lock state. Triggers a one-shot REST refresh
     * on the data-provider thread if MQTT data is stale or unavailable.
     * The refresh is rate-limited inside the provider to protect BYD's API.
     */
    private static void handleCloudLock(OutputStream out) throws Exception {
        com.overdrive.app.byd.cloud.BydCloudDataProvider provider =
                com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance();

        // Kick off the refresh in the background — don't block the HTTP
        // response on a BYD round-trip (REST + login can take seconds).
        // The provider applies its own staleness check + cooldown.
        new Thread(provider::refreshLockStateIfStale, "CloudLockRefresh").start();

        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("status", provider.getStatusJson());
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * Lock the car: local rail first, confirmed by the car's own local readback, cloud fallback.
     */
    private static void handleLock(OutputStream out) throws Exception {
        logLocalControlDiagnostics();
        HttpResponse.sendJson(out, routeDoorLockWithLocalConfirmation(
                new VehicleCommandRouter.LockCommand(), "lock", true).toString());
    }

    /**
     * Unlock the car: local rail first, confirmed by the car's own local readback, cloud fallback.
     */
    private static void handleUnlock(OutputStream out) throws Exception {
        logLocalControlDiagnostics();
        HttpResponse.sendJson(out, routeDoorLockWithLocalConfirmation(
                new VehicleCommandRouter.UnlockCommand(), "unlock", false).toString());
    }

    /**
     * Dashboard Lock/Unlock (P5, 17 Oct): the LOCAL leg first ({@code executeSdkOnly}, today's
     * SDK_FIRST first leg incl. the driving gate), then the car's OWN readback decides what the
     * response says — never the frame's rc=0 / router SUCCESS alone (field: Seal log_W5CFRJFW
     * reported SUCCESS in 0.5 s with no effect). Readbacks are local only — the Di5 gate ledger
     * ({@code readDiLink5GateDoorLockEvidence}) or the legacy left-front getter
     * ({@code readDoorLockState}) — through the proximity path's own loop
     * ({@code DiLink5GateActuationPolicy.confirmByDistinctReadbacks}: two distinct target readbacks,
     * 4 s typed / 8 s ota / 12 s carsvc window); cloud state never confirms anything.
     *
     * <p>Local leg accepted but unconfirmed and the {@code cloudFallback} setting on → ONE cloud
     * command through the router's cloud leg ({@code executeCloudOnly}, bounded by the command's
     * cloud timeout), then a second LOCAL window cut to the decision budget. Local leg refused →
     * the cloud leg regardless of the setting (today's SDK_FIRST behaviour, J12). The verdict comes
     * from the pure table {@code DiLink5GateActuationPolicy.manualDoorLockVerdict}; {@code success}
     * is set from that verdict only. {@code BLOCKED_DRIVING} from the local leg returns today's
     * routed response unchanged.
     *
     * <p>Legacy unlock: where BYD's cloud was needed twice in a row ({@code UnlockMethodMemory}: car on or
     * off, on Wi-Fi or not) and {@code cloudFallback} is on, that ONE cloud leg goes first and the local leg
     * follows it if the door stays locked. The door is read during the leg, so an unlock counts whatever
     * BYD's result poll says. A lock asked for since the unlock began ends it: no cloud leg after that.
     *
     * <p>DiLink 5 lock from a remote caller with the car confirmed off and a usable cloud transport
     * ({@code DiLink5GateActuationPolicy.cloudFirstLockGate}) goes cloud-first: the cloud leg, then a
     * local confirmation window. A confirmed lock reports the factory alarm reading ({@code alarmArmed})
     * polled for up to 5 s; a local-first confirmed lock reads it once. The alarm reading never
     * changes {@code success}, which stays the door verdict.
     */
    private static JSONObject routeDoorLockWithLocalConfirmation(VehicleCommand cmd, String action,
                                                                 boolean lock) throws Exception {
        long started = android.os.SystemClock.elapsedRealtime();
        long locksBefore = com.overdrive.app.byd.routing.UnlockCloudLeg.lockRequests();
        String logPrefix = lock ? "Lock: routed result=" : "Unlock: routed result=";
        int target = lock ? BydDataCollector.DOOR_STATE_LOCK : BydDataCollector.DOOR_STATE_UNLOCK;
        boolean diLink5 = com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
        BydDataCollector collector = BydDataCollector.getInstance();
        VehicleCommandRouter router = VehicleCommandRouter.getInstance();
        JSONObject remoteAccess = com.overdrive.app.remoteaccess.RemoteAccessSettings.read();
        boolean cloudFallbackOn = com.overdrive.app.remoteaccess.RemoteAccessSettings.cloudFallback(remoteAccess);
        java.util.function.Supplier<CommandResult> cloudCommand = () -> router.executeCloudOnly(cmd);
        // Null: a lock or a Di5 car, whose order never changes.
        String situation = lock || diLink5 ? null : com.overdrive.app.byd.UnlockMethodMemory.situation(collector);
        com.overdrive.app.byd.UnlockMethodMemory memory = com.overdrive.app.byd.UnlockMethodMemory.shared();
        com.overdrive.app.byd.routing.UnlockCloudLeg cloudFirst = null;
        if (situation != null && cloudFallbackOn
                && memory.leads(situation, com.overdrive.app.byd.UnlockMethodMemory.Method.CLOUD)
                && collector.readDoorLockState() == BydDataCollector.DOOR_STATE_LOCK) {
            cloudFirst = unlockByCloud(cloudCommand, cmd, collector, situation, locksBefore);
            if (cloudFirst.landed || cloudFirst.superseded) {
                com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.DoorLockVerdict verdict =
                        com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.manualDoorLockVerdict(
                                null, null, true, cloudFirst.landed ? "SUCCESS" : cloudFirst.result.outcome.name(),
                                cloudFirst.landed
                                        ? com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation.CONFIRMED : null,
                                false, "unknown");
                long latencyMs = android.os.SystemClock.elapsedRealtime() - started;
                logger.info(logPrefix + cloudFirst.result.outcome + " cloud first (" + situation + ") confirmation="
                        + verdict.confirmation() + " superseded=" + cloudFirst.superseded + " latencyMs=" + latencyMs);
                return doorLockResponse(verdict, cloudFirst.result, action, latencyMs, null, false);
            }
            boolean forgotten = memory.missed(situation, com.overdrive.app.byd.UnlockMethodMemory.Method.CLOUD);
            logger.info("Unlock: cloud first (" + situation + ") left the driver door locked; trying local"
                    + (forgotten ? "; it no longer goes first" : ""));
        }

        // DiLink 5 lock, remote caller, car confirmed off, cloud transport usable: cloud first,
        // then a local confirmation window. Anything but a confirmed lock falls through to
        // today's local leg, and the cloud leg never runs twice. Cheap inputs gate first, so
        // the ACC refresh and the cloud-config read only run for a DiLink 5 lock with fallback on.
        CommandResult cloudFirstResult = null;
        com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation cloudFirstSecond = null;
        boolean cloudFirstAttempted = false;
        if (lock && diLink5 && cloudFallbackOn) {
            HttpServer.CallerFacts facts = HttpServer.callerFacts();
            boolean remoteCaller = facts != null && !StepUpGate.fromCarScreen(facts);
            String gateWhy = null;
            boolean accConfirmedOff = false;
            boolean transportAvailable = false;
            if (!remoteCaller) {
                gateWhy = "not_remote";
            } else {
                com.overdrive.app.monitor.AccMonitor.confirmDiLink5StateForSafety();
                accConfirmedOff = DrivingSafetyGuard.isAccConfirmedOff();
                if (!accConfirmedOff) {
                    gateWhy = "acc_not_confirmed_off";
                } else {
                    transportAvailable = router.proximityCloudFallbackTransportSkipReason(cmd) == null;
                    if (!transportAvailable) gateWhy = "transport_skip";
                }
            }
            if (gateWhy != null) {
                logger.info(logPrefix + "cloud first gate=off reason=" + gateWhy);
            } else if (com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.cloudFirstLockGate(lock, diLink5,
                    cloudFallbackOn, remoteCaller, accConfirmedOff, transportAvailable)) {
                CommandResult cloud = cloudCommand.get();
                cloudFirstAttempted = true;
                cloudFirstResult = cloud;
                if (cloud.outcome == VehicleCommandRouter.Outcome.SUCCESS) {
                    com.overdrive.app.byd.DiLink5LockRail rail = dashboardActuationRail(collector, remoteAccess);
                    cloudFirstSecond = confirmDoorLockLocally(collector, diLink5, rail, target,
                            com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.cloudFallbackSecondWindowMs(
                                    rail, started, android.os.SystemClock.elapsedRealtime()));
                    if (cloudFirstSecond == com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation.CONFIRMED) {
                        com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.DoorLockVerdict verdict =
                                com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.manualDoorLockVerdict(
                                        null, null, cloudFallbackOn, "SUCCESS",
                                        com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation.CONFIRMED,
                                        false, "unknown");
                        Integer alarm = com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.pollAntiTheftStatus(
                                () -> com.overdrive.app.byd.CarSvcTelemetry.parseAntiTheftStatus(
                                        com.overdrive.app.byd.CarSvcTelemetry.INSTANCE.dumpsysText()),
                                Thread::sleep, android.os.SystemClock::elapsedRealtime,
                                com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.ANTI_THEFT_POLL_WINDOW_MS);
                        long latencyMs = android.os.SystemClock.elapsedRealtime() - started;
                        logger.info(logPrefix + cloud.outcome + " cloud first confirmation=local outcome="
                                + verdict.outcome + " latencyMs=" + latencyMs + " alarmArmed="
                                + (alarm == null ? "null"
                                    : alarm == com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.ANTI_THEFT_ARMED ? "true"
                                    : alarm == 0 ? "false" : "unknown"));
                        return doorLockResponse(verdict, cloud, action, latencyMs, alarm, true);
                    }
                }
            }
        }

        CommandResult sdk = router.executeSdkOnly(cmd);
        // #1860: D50F ignores the local unlock while the head unit is on Wi-Fi; log the state per command,
        // off this thread so its shell read never delays the confirmation or the reply.
        String wifiLine = (lock ? "Lock" : "Unlock") + ": head unit ";
        String sdkOutcome = " sdk=" + sdk.outcome;
        com.overdrive.app.monitor.WifiStateProbe.describeAsync(state -> logger.info(wifiLine + state + sdkOutcome));
        if (sdk.outcome == VehicleCommandRouter.Outcome.BLOCKED_DRIVING) {
            logger.info(logPrefix + sdk.outcome + " path=" + sdk.path
                    + " confirmation=none outcome=blocked_driving");
            return routedResponse(sdk, action);
        }
        boolean sdkAccepted = sdk.outcome == VehicleCommandRouter.Outcome.SUCCESS;
        // The rail the car is read back on: Di5 → the proximity path's actuation-rail rule over the
        // gate ledger (carsvc when the ledger holds nothing fresh but that rail is enabled, so its
        // dump burst runs); non-Di5 → none (typed 4 s window over the legacy getter).
        com.overdrive.app.byd.DiLink5LockRail rail = diLink5 ? dashboardActuationRail(collector, remoteAccess) : null;
        com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation first = null;
        if (sdkAccepted) {
            first = confirmDoorLockLocally(collector, diLink5, rail, target,
                    com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.confirmationWindowMs(rail));
            if (situation != null
                    && first == com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation.CONFIRMED) {
                memory.localWorked(situation);
            }
        }
        // ONE cloud leg, unless it already went first: after a refused local leg always (today's
        // SDK_FIRST), after an accepted but unconfirmed one only with the switch on; never after a
        // local confirmation.
        boolean cloudLegDue = cloudFirst == null && !cloudFirstAttempted && (!sdkAccepted || (cloudFallbackOn
                && first != com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation.CONFIRMED));
        if (cloudLegDue && situation != null
                && com.overdrive.app.byd.routing.UnlockCloudLeg.lockRequests() != locksBefore) {
            logger.info("Unlock: a lock was asked for meanwhile, no cloud command");
            cloudLegDue = false;
        }
        CommandResult cloud = cloudFirstAttempted ? cloudFirstResult
                : cloudFirst == null ? null : cloudFirst.result;
        boolean cloudLanded = false;
        com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation second = cloudFirstSecond;
        if (cloudLegDue && situation != null
                && collector.readDoorLockState() == BydDataCollector.DOOR_STATE_LOCK) {
            com.overdrive.app.byd.routing.UnlockCloudLeg leg =
                    unlockByCloud(cloudCommand, cmd, collector, situation, locksBefore);
            cloud = leg.result;
            cloudLanded = leg.landed;
            second = leg.landed ? com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation.CONFIRMED
                    : com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation.UNCONFIRMED;
        } else if (cloudLegDue) {
            cloud = cloudCommand.get();
            if (cloud.outcome == VehicleCommandRouter.Outcome.SUCCESS) {
                second = confirmDoorLockLocally(collector, diLink5, rail, target,
                        com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.cloudFallbackSecondWindowMs(
                                rail, started, android.os.SystemClock.elapsedRealtime()));
            }
        }
        com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.DoorLockVerdict verdict =
                com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.manualDoorLockVerdict(
                        sdk.outcome.name(), first, cloudFallbackOn,
                        cloud == null ? null : cloudLanded ? "SUCCESS" : cloud.outcome.name(), second,
                        cloud != null && cloud.error instanceof java.util.concurrent.TimeoutException,
                        cloud != null && cloud.outcome != VehicleCommandRouter.Outcome.SUCCESS
                                ? cloudOnlineStateLabel() : "unknown");
        long latencyMs = android.os.SystemClock.elapsedRealtime() - started;
        CommandResult lastLeg = cloud != null ? cloud : sdk;
        // A confirmed DiLink 5 lock (local-first, or a cloud-first lock that fell through):
        // report the factory alarm once. It never changes the door verdict.
        Integer alarmArmed = null;
        boolean alarmChecked = lock && diLink5 && verdict.success;
        if (alarmChecked) {
            // Cached dump first (no spawn); spawn only for remote callers, so car-screen
            // taps and the launcher queue are not delayed by a dumpsys.
            alarmArmed = com.overdrive.app.byd.CarSvcTelemetry.cachedAntiTheftStatus();
            HttpServer.CallerFacts af = HttpServer.callerFacts();
            if (alarmArmed == null && af != null && !StepUpGate.fromCarScreen(af)) {
                alarmArmed = com.overdrive.app.byd.CarSvcTelemetry.parseAntiTheftStatus(
                        com.overdrive.app.byd.CarSvcTelemetry.INSTANCE.dumpsysText());
            }
        }
        JSONObject response = doorLockResponse(verdict, lastLeg, action, latencyMs, alarmArmed, alarmChecked);
        logger.info(logPrefix + lastLeg.outcome + " path=" + response.optString("path")
                + " confirmation=" + verdict.confirmation() + " outcome=" + verdict.outcome
                + " latencyMs=" + latencyMs + " sdk=" + sdk.outcome
                + " firstReadback=" + (first == null ? "none" : first.name())
                + " cloud=" + (cloud == null ? "not_run" : cloud.outcome.name())
                + " secondReadback=" + (second == null ? "none" : second.name())
                + " cloudFirst=" + cloudFirstAttempted
                + " alarmArmed=" + (alarmArmed == null ? "null"
                        : alarmArmed == com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.ANTI_THEFT_ARMED ? "true"
                        : alarmArmed == 0 ? "false" : "unknown")
                + (rail == null ? "" : " rail=" + rail.tag()));
        return response;
    }

    /** The cloud leg for a locked legacy door, judged by that door; an unlock it caused is remembered. */
    private static com.overdrive.app.byd.routing.UnlockCloudLeg unlockByCloud(
            java.util.function.Supplier<CommandResult> cloudCommand, VehicleCommand cmd, BydDataCollector collector,
            String situation, long locksBefore) throws InterruptedException {
        com.overdrive.app.byd.routing.UnlockCloudLeg leg = com.overdrive.app.byd.routing.UnlockCloudLeg.run(
                cloudCommand,
                () -> cmd instanceof VehicleCommandRouter.UnlockCommand
                        && ((VehicleCommandRouter.UnlockCommand) cmd).cloudRefused(),
                collector::readDoorLockState, locksBefore);
        if (leg.landed && leg.sent()
                && !com.overdrive.app.byd.UnlockMethodMemory.shared().cloudWorked(situation)) {
            logger.info("Unlock: only the cloud worked (" + situation + "); it goes first if that happens again");
        }
        // The router does this only for an acknowledged command.
        if (leg.landed && leg.result.outcome != VehicleCommandRouter.Outcome.SUCCESS) {
            collector.confirmLockStateAfterCommand(false);
        }
        return leg;
    }

    /**
     * Di5: the rail the dashboard confirms on — the proximity path's rule ({@code ota} when it holds
     * fresh valid evidence, else the gate's selected rail); {@code carsvc} when the ledger holds
     * nothing fresh right now but that rail is enabled (its dumps need the burst to flow); null
     * (typed window) otherwise.
     */
    private static com.overdrive.app.byd.DiLink5LockRail dashboardActuationRail(BydDataCollector collector,
                                                                                JSONObject remoteAccess) {
        com.overdrive.app.byd.DiLink5LockRail rail =
                com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.preferredActuationRail(
                        collector.readDiLink5GateDoorLockEvidence(),
                        collector.readDiLink5GateDoorLockEvidenceFor(com.overdrive.app.byd.DiLink5LockRail.OTA));
        if (rail == null && com.overdrive.app.remoteaccess.RemoteAccessSettings.di5LockRails(remoteAccess)
                .contains(com.overdrive.app.byd.DiLink5LockRail.CARSVC)) {
            rail = com.overdrive.app.byd.DiLink5LockRail.CARSVC;
        }
        return rail;
    }

    /**
     * One LOCAL confirmation window of the dashboard path — the proximity loop reused, not copied:
     * two distinct target readbacks within {@code windowMs} confirm (350 ms poll). Di5 reads the gate
     * ledger (carsvc gets a dump burst for the window); non-Di5 reads today's legacy getter stamped
     * with its read time. Never cloud state. A window of 0 or less is UNCONFIRMED without a read.
     */
    private static com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation confirmDoorLockLocally(
            BydDataCollector collector, boolean diLink5, com.overdrive.app.byd.DiLink5LockRail rail, int target,
            long windowMs) throws InterruptedException {
        if (windowMs <= 0L) return com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.Confirmation.UNCONFIRMED;
        if (rail == com.overdrive.app.byd.DiLink5LockRail.CARSVC) collector.requestDiLink5CarSvcLockBurst(windowMs);
        return com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.confirmByDistinctReadbacks(
                diLink5 ? collector::readDiLink5GateDoorLockEvidence
                        : () -> com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.legacyReadback(
                                collector.readDoorLockState(), android.os.SystemClock.elapsedRealtime()),
                target, windowMs, android.os.SystemClock::elapsedRealtime, Thread::sleep);
    }

    /** The BYD cloud's reported {@code onlineState} for the failure label only; never gates or confirms. */
    private static String cloudOnlineStateLabel() {
        try {
            return com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance().getStatusJson()
                    .optString("onlineState", "unknown");
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    /**
     * Response of the dashboard Lock/Unlock: the {@link #routedResponse} keys ({@code success},
     * {@code commandSuccess}, {@code path}, {@code latencyMs}, {@code message}, {@code outcome},
     * {@code action}, {@code error} when not successful) plus {@code confirmation}
     * ({@code local} | {@code none}). {@code success} comes from the verdict alone. A pass-through
     * verdict ({@code rate_limited}, {@code blocked_driving}) reports the producing leg's router
     * result exactly as today, with {@code confirmation=none} and the total latency.
     */
    private static JSONObject doorLockResponse(
            com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.DoorLockVerdict verdict,
            CommandResult lastLeg, String action, long latencyMs, Integer alarmArmed, boolean alarmChecked) {
        JSONObject resp;
        if (verdict.passThrough()) {
            resp = routedResponse(lastLeg, action);
        } else {
            resp = new JSONObject();
            String message = Messages.get("vehicle_control." + verdict.baseKey) + (verdict.suffixKey == null
                    ? "" : " · " + Messages.get("vehicle_control." + verdict.suffixKey));
            // Only report the alarm when there is a reading; a null reading adds no suffix.
            if (alarmChecked && alarmArmed != null) {
                message += " · " + Messages.get("vehicle_control." + com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.alarmSuffixKey(alarmArmed));
            }
            try {
                resp.put("success", verdict.success);
                resp.put("commandSuccess", verdict.success);
                resp.put("path", verdict.path);
                resp.put("message", message);
                resp.put("outcome", verdict.outcome);
                resp.put("action", action);
                if (!verdict.success) resp.put("error", message);
            } catch (Exception ignored) {}
        }
        try {
            resp.put("latencyMs", latencyMs);
            resp.put("confirmation", verdict.confirmation());
            if (alarmChecked) {
                // 2 = armed, 0 = unarmed, anything else (including null) = unknown.
                resp.put("alarmArmed", alarmArmed == com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy.ANTI_THEFT_ARMED
                        ? Boolean.TRUE
                        : alarmArmed != null && alarmArmed == 0 ? Boolean.FALSE : JSONObject.NULL);
            }
        } catch (Exception ignored) {}
        return resp;
    }

    /**
     * Find car (horn + lights) — local rail first, cloud fallback. Refused while moving.
     */
    private static void handleFindCar(OutputStream out) throws Exception {
        CommandResult r = VehicleCommandRouter.getInstance()
                .execute(new VehicleCommandRouter.FindCarCommand());
        logger.info("FindCar: routed result=" + r.outcome + " path=" + r.path);
        HttpResponse.sendJson(out, routedResponse(r, "find-car").toString());
    }

    private static void handleVehiclePower(OutputStream out, boolean on) throws Exception {
        logLocalControlDiagnostics();
        long started = android.os.SystemClock.elapsedRealtime();
        BydDataCollector collector = BydDataCollector.getInstance();
        String generation = com.overdrive.app.camera.dilink5.DiLink5Platform
                .currentActiveModeGeneration();
        int before = collector.readPowerLevelNow();
        CommandResult r = VehicleCommandRouter.getInstance().execute(on
                ? new VehicleCommandRouter.VehiclePowerOnCommand()
                : new VehicleCommandRouter.VehiclePowerOffCommand());
        JSONObject response = routedResponse(r, on ? "power-on" : "power-off");
        boolean confirmed = false;
        int after = before;
        if (r.outcome == VehicleCommandRouter.Outcome.SUCCESS) {
            VehiclePowerConfirmation.Result readback = VehiclePowerConfirmation.await(on, 5_000L,
                    collector::readPowerLevelNow,
                    () -> com.overdrive.app.camera.dilink5.DiLink5Platform
                            .matchesActiveModeGeneration(generation),
                    android.os.SystemClock::elapsedRealtime, Thread::sleep);
            confirmed = readback.confirmed;
            after = readback.readback;
            response.put("success", confirmed).put("commandSuccess", confirmed)
                    .put("confirmation", confirmed ? "local" : "none")
                    .put("outcome", confirmed ? "success" : "unconfirmed");
            String message = r.displayMessage + " · " + Messages.get(confirmed
                    ? "vehicle_control.power_confirmed_by_car"
                    : "vehicle_control.power_not_confirmed_by_car");
            response.put("message", message);
            if (!confirmed) response.put("error", message);
        }
        response.put("powerBefore", before).put("powerAfter", after)
                .put("latencyMs", android.os.SystemClock.elapsedRealtime() - started);
        String carReports = "";
        if (on && r.outcome == VehicleCommandRouter.Outcome.SUCCESS && !confirmed) {
            // Accepted but ignored: include the car's own reason, read-only.
            JSONObject diagnostics = collector.readPowerOnRefusal()
                    .put("frameFormat", com.overdrive.app.byd.RemoteKeyControl.frameFormat());
            response.put("powerOnDiagnostics", diagnostics);
            carReports = " car=" + diagnostics;
        }
        logger.info("VehiclePower: on=" + on + " result=" + r.outcome + " path=" + r.path
                + " confirmation=" + (confirmed ? "local" : "none")
                + " outcome=" + response.optString("outcome")
                + " before=" + before + " after=" + after + carReports);
        HttpResponse.sendJson(out, response.toString());
    }

    private static void logLocalControlDiagnostics() {
        int sdk = android.os.Build.VERSION.SDK_INT;
        if (sdk < 31 || sdk > 34) return;
        try {
            logger.info("LocalControlCapabilities: "
                    + BydDataCollector.getInstance().getLocalControlDiagnostics());
        } catch (RuntimeException | LinkageError unavailable) {
            logger.info("LocalControlCapabilities: unavailable ("
                    + unavailable.getClass().getSimpleName() + ")");
        }
    }

    /** Whether the traction battery is being preheated, as the vehicle page shows it; null when nothing fresh says. */
    public static Boolean batteryHeating(BydVehicleData data, VehicleCloudSnapshot cloud, long nowMs) {
        try {
            JSONObject status = new JSONObject();
            putBatteryHeatStatus(status, data, cloud, nowMs);
            return status.has("batteryHeat") ? (Boolean) status.getBoolean("batteryHeat") : null;
        } catch (org.json.JSONException e) {
            return null;
        }
    }

    static void putBatteryHeatStatus(JSONObject response, BydVehicleData data,
                                     VehicleCloudSnapshot cloud, long nowMs) throws org.json.JSONException {
        String status = "unknown";
        String source = "unknown";
        long observedAt = 0L;
        if (data != null && data.hasFreshBatteryPreheat(nowMs)) {
            switch (data.batteryPreheatState) {
                case 0: status = "off"; break;
                case 1: status = "on"; break;
                case 2: status = "completed"; break;
                default: throw new IllegalStateException("Invalid battery preheat state");
            }
            source = "local";
            observedAt = data.batteryPreheatObservedAtMs;
        } else if (cloud != null && cloud.hasBatteryHeatState() && cloud.batteryHeatObservedAtMs > 0L
                && nowMs >= cloud.batteryHeatObservedAtMs
                && nowMs - cloud.batteryHeatObservedAtMs < VehicleCloudSnapshot.TELEMETRY_MAX_AGE_MS) {
            status = cloud.batteryHeatState > 0 ? "on" : "off";
            source = "cloud";
            observedAt = cloud.batteryHeatObservedAtMs;
        }
        response.put("batteryHeatStatus", status);
        response.put("batteryHeatSource", source);
        response.put("batteryHeatObservedAtMs", observedAt);
        if (observedAt > 0L) response.put("batteryHeat", "on".equals(status));
    }

    /** Dispatch the manual preheating request: the head unit's own switch while awake, else BYD Cloud. */
    private static void handleBatteryHeat(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            Boolean enabled = jsonBoolean(req, "enabled");
            if (enabled == null) {
                response.put("success", false);
                response.put("error", "enabled must be boolean");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            long requestedAtMs = System.currentTimeMillis();
            CommandResult r = VehicleCommandRouter.getInstance()
                    .execute(new VehicleCommandRouter.BatteryHeatCommand(enabled.booleanValue()));
            logger.info("BatteryHeat: routed result=" + r.outcome + " enabled=" + enabled);
            JSONObject resp = routedResponse(r, "battery-heat");
            resp.put("requestedAtMs", requestedAtMs);
            resp.put("enabled", enabled.booleanValue());
            HttpResponse.sendJson(out, resp.toString());
        } catch (Exception e) {
            logger.warn("BatteryHeat command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Trunk control routed via the command router.
     * Open: cloud unlock → SDK tailgate (router enforces the safety: motor only fires on unlock SUCCESS).
     * Close / stop: SDK direct.
     * Body: { "action": "open" | "close" | "stop" }
     */
    private static void handleTrunk(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        if (body == null || body.isEmpty()) {
            response.put("success", false);
            response.put("error", "trunk action is required");
            HttpResponse.sendJson(out, response.toString());
            return;
        }
        String action;
        try {
            JSONObject req = new JSONObject(body);
            if (!req.has("action") || req.isNull("action")) {
                response.put("success", false);
                response.put("error", "trunk action is required");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            action = req.getString("action").trim().toLowerCase();
        } catch (Exception e) {
            response.put("success", false);
            response.put("error", "invalid trunk request");
            HttpResponse.sendJson(out, response.toString());
            return;
        }
        VehicleCommand cmd;
        if ("close".equals(action)) cmd = new VehicleCommandRouter.TrunkCloseCommand();
        else if ("stop".equals(action)) cmd = new VehicleCommandRouter.TrunkStopCommand();
        else if ("open".equals(action)) cmd = new VehicleCommandRouter.TrunkOpenCommand();
        else {
            response.put("success", false);
            response.put("error", "unknown trunk action: " + action);
            HttpResponse.sendJson(out, response.toString());
            return;
        }
        if ("open".equals(action) && !StepUpGate.require(StepUpGate.TRUNK_OPEN, out)) return;

        CommandResult r = VehicleCommandRouter.getInstance().execute(cmd);
        logger.info("Trunk: action=" + action + " routed result=" + r.outcome + " path=" + r.path);
        JSONObject resp = routedResponse(r, action);
        HttpResponse.sendJson(out, resp.toString());
    }

    /**
     * Window control routed through the command router.
     * Body: one of:
     *   { "action": "vent" }                         hybrid 15%/cloud ventilation crack
     *   { "area": 1-4 (LF/RF/LR/RR) or 0 for all, "command": 1=open, 2=close, 3=stop }
     *   { "area": 1-4,                              "targetPercent": 0..100 }
     *   { "area": 5-6, (Sunroof and Sunshade),      "targetPercent": 0..100 }
     *
     * Full opening stays SDK-only. Vent is exposed separately so local 15%
     * positioning and the cloud's OPENWINDOW crack are never reported as full open.
     */
    private static void handleWindow(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            if (req.has("action")) {
                String action = jsonString(req, "action");
                if ("rain_close_on".equals(action) || "rain_close_off".equals(action)) {
                    CommandResult rr = VehicleCommandRouter.getInstance().execute(
                            new VehicleCommandRouter.RainCloseWindowCommand(
                                    "rain_close_on".equals(action)));
                    logger.info("Window: " + action + " " + rr.outcome + " path=" + rr.path);
                    HttpResponse.sendJson(out, routedResponse(rr, action).toString());
                    return;
                }
                if (!"vent".equals(action)) {
                    response.put("success", false);
                    response.put("error", "window action must be vent, rain_close_on or rain_close_off");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                CommandResult r = VehicleCommandRouter.getInstance()
                        .execute(new VehicleCommandRouter.VentAllWindowsCommand());
                logger.info("Window: vent " + r.outcome + " path=" + r.path);
                HttpResponse.sendJson(out, routedResponse(r, "window-vent").toString());
                return;
            }
            if (!req.has("area") || req.isNull("area")) {
                response.put("success", false);
                response.put("error", "window area is required");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            Integer areaValue = jsonInteger(req, "area");
            if (areaValue == null) {
                response.put("success", false);
                response.put("error", "window area must be an integer");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            int area = areaValue.intValue();
            if (area < 0 || area > 6) {
                response.put("success", false);
                response.put("error", "window area out of range (0-6): " + area);
                HttpResponse.sendJson(out, response.toString());
                return;
            }

            // targetPercent → SDK closed-loop positioning
            if (req.has("targetPercent")) {
                if (area < 1 || area > 6) {
                    response.put("success", false);
                    response.put("error", Messages.get("errors.vehicle_window_target_requires_area"));
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                Integer targetValue = jsonInteger(req, "targetPercent");
                if (targetValue == null) {
                    response.put("success", false);
                    response.put("error", "targetPercent must be an integer");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                int target = targetValue.intValue();
                if (target < 0 || target > 100) {
                    response.put("success", false);
                    response.put("error", "targetPercent out of range (0-100): " + target);
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                CommandResult r = VehicleCommandRouter.getInstance()
                        .execute(new VehicleCommandRouter.WindowMoveCommand(area, 0, target));
                logger.info("Window: area=" + areaName(area) + " target=" + target + "% " + r.outcome);
                JSONObject resp = routedResponse(r, "window-target");
                resp.put("area", area);
                resp.put("targetPercent", target);
                if (r.outcome == VehicleCommandRouter.Outcome.SUCCESS
                        && area == 6 && !HttpServer.isAutomationRequest()) {
                    if (target <= 5) {
                        GenAiRoutineLearner.setSunshade("close");
                    } else if (target >= 95) {
                        GenAiRoutineLearner.setSunshade("open");
                    }
                }
                HttpResponse.sendJson(out, resp.toString());
                return;
            }

            if (!req.has("command") || req.isNull("command")) {
                response.put("success", false);
                response.put("error", "window command is required");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            Integer commandValue = jsonInteger(req, "command");
            if (commandValue == null) {
                response.put("success", false);
                response.put("error", "window command must be an integer");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            int command = commandValue.intValue();
            // 1=open, 2=close, 3=stop. Nothing downstream bounds this: WindowMoveCommand does not
            // validate and setAllWindowsCommand has no range check, so command=0 wrote the HAL's own
            // "no command for this area" filler — a guaranteed no-op that still answered
            // success:true — and an arbitrary int reached the 4-window write undefined.
            if (command < 1 || command > 3) {
                response.put("success", false);
                response.put("error", "window command out of range (1=open, 2=close, 3=stop): " + command);
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            VehicleCommand cmd;
            if (area == 0 && command == 1) {
                cmd = new VehicleCommandRouter.OpenAllWindowsCommand();
            } else if (area == 0 && command == 2) {
                cmd = new VehicleCommandRouter.CloseAllWindowsCommand();
            } else {
                cmd = new VehicleCommandRouter.WindowMoveCommand(area, command, null);
            }
            CommandResult r = VehicleCommandRouter.getInstance().execute(cmd);
            logger.info("Window: area=" + areaName(area) + " cmd=" + windowCmdName(command) + " " + r.outcome);
            JSONObject resp = routedResponse(r, "window");
            resp.put("area", area);
            resp.put("command", command);
            if (r.outcome == VehicleCommandRouter.Outcome.SUCCESS
                    && area == 6 && !HttpServer.isAutomationRequest()) {
                if (command == 1) {
                    GenAiRoutineLearner.setSunshade("open");
                } else if (command == 2) {
                    GenAiRoutineLearner.setSunshade("close");
                }
            }
            HttpResponse.sendJson(out, resp.toString());
        } catch (Exception e) {
            logger.warn("Window command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Flash lights routed via the router.
     */
    private static void handleFlash(OutputStream out) throws Exception {
        CommandResult r = VehicleCommandRouter.getInstance()
                .execute(new VehicleCommandRouter.FlashLightsCommand());
        logger.info("Flash: routed result=" + r.outcome + " path=" + r.path);
        HttpResponse.sendJson(out, routedResponse(r, "flash").toString());
    }

    /**
     * Run a saved dashboard climate preset as one command. The climate start is the
     * required operation; airflow and seat heating are optional follow-up settings.
     * Optional failures are reported as a partial result instead of making a successful
     * remote preconditioning start look like a failed button press.
     */
    private static void handleClimatePreset(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        JSONObject req;
        try {
            req = new JSONObject(body == null ? "{}" : body);
        } catch (Exception e) {
            logger.info("Climate preset rejected: the request body is not valid JSON");
            HttpResponse.sendJsonError(out, "Invalid JSON");
            return;
        }

        Double suppliedTemp = jsonNumber(req, "temp");
        if (suppliedTemp == null || !isValidClimateStartTemperature(suppliedTemp.doubleValue())
                || suppliedTemp.doubleValue() < 17D || suppliedTemp.doubleValue() > 31D) {
            sendClimateInputError(out, response,
                    "temp must be a whole number from 17 to 31 C for local and remote preconditioning");
            return;
        }
        if (suppliedTemp.doubleValue() != Math.rint(suppliedTemp.doubleValue())) {
            sendClimateInputError(out, response, "temp must be a whole number");
            return;
        }
        Integer duration = jsonInteger(req, "durationMinutes");
        if (duration == null || !isValidRemoteClimateDuration(duration.intValue())) {
            sendClimateInputError(out, response,
                    "durationMinutes must be 10, 15, 20, 25 or 30");
            return;
        }

        Integer airflowMode = null;
        if (req.has("airflowMode") && !req.isNull("airflowMode")) {
            airflowMode = jsonInteger(req, "airflowMode");
            if (airflowMode == null || airflowMode.intValue() < 1 || airflowMode.intValue() > 7) {
                sendClimateInputError(out, response, "airflowMode must be an integer from 1 to 7");
                return;
            }
        }
        Integer fanLevel = null;
        if (req.has("fanLevel") && !req.isNull("fanLevel")) {
            fanLevel = jsonInteger(req, "fanLevel");
            if (fanLevel == null || fanLevel.intValue() < 1 || fanLevel.intValue() > 7) {
                sendClimateInputError(out, response, "fanLevel must be an integer from 1 to 7");
                return;
            }
        }
        String driverHeat = req.optString("driverHeat", "keep").trim()
                .toLowerCase(java.util.Locale.ROOT);
        String passengerHeat = req.optString("passengerHeat", "keep").trim()
                .toLowerCase(java.util.Locale.ROOT);
        if (!isValidClimatePresetSeatHeat(driverHeat)
                || !isValidClimatePresetSeatHeat(passengerHeat)) {
            sendClimateInputError(out, response,
                    "driverHeat and passengerHeat must be keep, off, low or high");
            return;
        }
        // #1483: on some Seals the first driver-seat heat request turns the steering wheel on;
        // steeringHeat runs last so one call can leave only the seat heating.
        String steeringHeat = req.optString("steeringHeat", "keep").trim()
                .toLowerCase(java.util.Locale.ROOT);
        if (!isValidClimatePresetSteeringHeat(steeringHeat)) {
            sendClimateInputError(out, response, "steeringHeat must be keep, on or off");
            return;
        }

        if (!StepUpGate.require(StepUpGate.POWER_ON, out)) {
            logger.info("Climate preset rejected: the Face ID / fingerprint lock for power-on is on");
            return;
        }

        VehicleCommandRouter router = VehicleCommandRouter.getInstance();
        CommandResult climateResult;
        try {
            climateResult = router.execute(new VehicleCommandRouter.ClimateOnCommand(
                    suppliedTemp.doubleValue(), duration.intValue(), true));
        } catch (Exception e) {
            logger.warn("Climate preset start failed: " + e.getMessage());
            HttpResponse.sendJsonError(out, e.getMessage() == null ? "Climate start failed" : e.getMessage());
            return;
        }
        logger.info("Climate preset: start temp=" + suppliedTemp + "C duration=" + duration
                + "m " + climateResult.outcome + " path=" + climateResult.pathString());
        JSONObject result = routedResponse(climateResult, "climate-preset");
        if (climateResult.outcome != VehicleCommandRouter.Outcome.SUCCESS) {
            HttpResponse.sendJson(out, result.toString());
            return;
        }

        JSONArray optionalResults = new JSONArray();
        java.util.List<String> warnings = new java.util.ArrayList<>();
        boolean timerArmed = false;
        try {
            timerArmed = com.overdrive.app.byd.AcAutoOffTimer.arm(duration.intValue());
        } catch (Exception e) {
            logger.warn("Climate preset auto-off timer failed: " + e.getMessage());
        }
        addClimatePresetOptionalResult(optionalResults, warnings,
                new JSONObject().put("setting", "automatic shutoff").put("success", timerArmed),
                Messages.get("vehicle_control.climate_preset_auto_off_timer"));
        invalidateClimateLiveReadbacks();

        // A start through BYD's cloud leaves the head unit asleep: nothing to read back, so each setting is sent once.
        ClimatePresetSteps steps = climateResult.path == VehicleCommandRouter.Path.SDK ? new ClimatePresetSteps(CLIMATE_PRESET_CLOCK) : null;
        if (steps != null) {
            addClimatePresetOptionalResult(optionalResults, warnings,
                    climatePresetTemperatureResult(steps, suppliedTemp.doubleValue()),
                    Messages.get("vehicle_control.climate_preset_temperature"));
        }

        if (airflowMode != null) {
            addClimatePresetOptionalResult(optionalResults, warnings,
                    climatePresetAirflowResult(airflowMode.intValue()),
                    Messages.get("vehicle_control.climate_preset_airflow"));
        }
        if (fanLevel != null) {
            addClimatePresetOptionalResult(optionalResults, warnings,
                    climatePresetFanSpeedResult(fanLevel.intValue()),
                    Messages.get("vehicle_control.climate_preset_fan_speed"));
        }
        if (!"keep".equals(driverHeat)) {
            addClimatePresetOptionalResult(optionalResults, warnings,
                    climatePresetSeatHeatResult(steps, 1, driverHeat),
                    Messages.get("vehicle_control.climate_preset_driver_seat_heat"));
        }
        if (!"keep".equals(passengerHeat)) {
            addClimatePresetOptionalResult(optionalResults, warnings,
                    climatePresetSeatHeatResult(steps, 2, passengerHeat),
                    Messages.get("vehicle_control.climate_preset_passenger_seat_heat"));
        }
        if (!"keep".equals(steeringHeat)) {
            addClimatePresetOptionalResult(optionalResults, warnings,
                    climatePresetSteeringHeatResult(steps, "on".equals(steeringHeat)),
                    Messages.get("vehicle_control.climate_preset_steering_heat"));
        }

        result.put("temp", suppliedTemp.doubleValue());
        result.put("durationMinutes", duration.intValue());
        result.put("optionalResults", optionalResults);
        result.put("partial", !warnings.isEmpty());
        if (!warnings.isEmpty()) {
            result.put("message", Messages.get("vehicle_control.climate_preset_partial",
                    String.join(", ", warnings)));
        }
        HttpResponse.sendJson(out, result.toString());
    }

    private static void addClimatePresetOptionalResult(JSONArray results,
            java.util.List<String> warnings, JSONObject stepResult, String warning) throws Exception {
        results.put(stepResult);
        if (!stepResult.optBoolean("success", false)) warnings.add(warning);
    }

    private static JSONObject climatePresetAirflowResult(int mode) throws Exception {
        try {
            int modeCount = BydDataCollector.getInstance().readAcWindModeCountNow();
            if (!com.overdrive.app.byd.AcVentControl.isValidWindMode(mode, modeCount)) {
                return new JSONObject().put("setting", "airflow").put("success", false)
                        .put("error", Messages.get("vehicle_control.airflow_mode_unsupported"));
            }
            CommandResult result = VehicleCommandRouter.getInstance().execute(
                    new VehicleCommandRouter.AcAirflowCommand(mode));
            invalidateClimateLiveReadbacks();
            return routedResponse(result, "airflow").put("setting", "airflow");
        } catch (Exception e) {
            logger.warn("Climate preset airflow failed: " + e.getMessage());
            return new JSONObject().put("setting", "airflow").put("success", false)
                    .put("error", e.getMessage());
        }
    }

    private static JSONObject climatePresetFanSpeedResult(int level) throws Exception {
        try {
            CommandResult result = VehicleCommandRouter.getInstance().execute(
                    new VehicleCommandRouter.ClimateSetFanCommand(level));
            invalidateClimateLiveReadbacks();
            return routedResponse(result, "fan").put("setting", "fan speed");
        } catch (Exception e) {
            logger.warn("Climate preset fan speed failed: " + e.getMessage());
            return new JSONObject().put("setting", "fan speed").put("success", false)
                    .put("error", e.getMessage());
        }
    }

    private static final ClimatePresetSteps.Clock CLIMATE_PRESET_CLOCK = new ClimatePresetSteps.Clock() {
        @Override public long now() {
            return android.os.SystemClock.elapsedRealtime();
        }

        @Override public void sleep(long ms) throws InterruptedException {
            Thread.sleep(ms);
        }
    };

    private interface ClimatePresetCommand {
        CommandResult run() throws Exception;
    }

    /** Sends the command until {@code holds} says the car has it; once, without a look, when {@code steps} is null. */
    private static JSONObject climatePresetStep(ClimatePresetSteps steps, String setting, String wanted, String name, boolean sent,
            ClimatePresetCommand command, java.util.function.Supplier<Boolean> holds) throws Exception {
        CommandResult[] last = new CommandResult[1];
        int[] sends = new int[1];
        ClimatePresetSteps.Step step = new ClimatePresetSteps.Step() {
            @Override public boolean send() {
                sends[0]++;
                try {
                    last[0] = command.run();
                    return last[0].outcome == VehicleCommandRouter.Outcome.SUCCESS;
                } catch (Exception e) {
                    logger.warn("Climate preset " + setting + " failed: " + e.getMessage());
                    last[0] = null;
                    return false;
                }
            }

            @Override public Boolean holds() {
                return holds.get();
            }
        };
        boolean took = steps == null ? step.send() : sent ? steps.confirm(step) : steps.run(step);
        logger.info("Climate preset: " + setting + " " + wanted + " " + (last[0] == null ? "" : last[0].outcome + " ")
                + (took ? "done" : "did not take") + " sends=" + sends[0] + " holds=" + (steps == null ? "not read" : step.holds()));
        JSONObject out = last[0] == null ? new JSONObject() : routedResponse(last[0], name);
        // The car's answer to the write is not enough: what it reads afterwards decides.
        return out.put("setting", setting).put("success", took);
    }

    /** The start wrote the temperature right before the climate power, and that write can be lost. */
    private static JSONObject climatePresetTemperatureResult(ClimatePresetSteps steps, double celsius) throws Exception {
        return climatePresetStep(steps, "temperature", celsius + "C", "temperature", true,
                () -> VehicleCommandRouter.getInstance().execute(new VehicleCommandRouter.ClimateSetTempCommand(0, celsius)),
                () -> BydDataCollector.getInstance().acSetpointIs(celsius));
    }

    private static JSONObject climatePresetSeatHeatResult(ClimatePresetSteps steps, int position, String level) throws Exception {
        String setting = position == 1 ? "driver seat heating" : "passenger seat heating";
        int wanted = climatePresetSeatLevel(level);
        try {
            return climatePresetStep(steps, setting, level, position == 1 ? "driver-seat-heating" : "passenger-seat-heating", false,
                    () -> runClimatePresetSeatHeat(position, wanted), () -> {
                        int now = BydDataCollector.getInstance().readSeatClimateNow(true, position);
                        return now == BydVehicleData.UNAVAILABLE ? null : now == wanted;
                    });
        } catch (Exception e) {
            logger.warn("Climate preset " + setting + " failed: " + e.getMessage());
            return new JSONObject().put("setting", setting).put("success", false)
                    .put("error", e.getMessage());
        }
    }

    static boolean isValidClimatePresetSteeringHeat(String value) {
        return "keep".equals(value) || "on".equals(value) || "off".equals(value);
    }

    private static JSONObject climatePresetSteeringHeatResult(ClimatePresetSteps steps, boolean on) throws Exception {
        String setting = "steering wheel heating";
        try {
            return climatePresetStep(steps, setting, on ? "on" : "off", "steering-heat", false,
                    () -> VehicleCommandRouter.getInstance().execute(new VehicleCommandRouter.SteeringWheelHeatCommand(on)), () -> {
                        int now = BydDataCollector.getInstance().getSteeringWheelHeatingState();
                        return now == BydVehicleData.UNAVAILABLE ? null : (now == 2) == on;
                    });
        } catch (Exception e) {
            logger.warn("Climate preset " + setting + " failed: " + e.getMessage());
            return new JSONObject().put("setting", setting).put("success", false)
                    .put("error", e.getMessage());
        }
    }

    private static boolean isValidClimatePresetSeatHeat(String value) {
        return "keep".equals(value) || "off".equals(value)
                || "low".equals(value) || "high".equals(value);
    }

    private static int climatePresetSeatLevel(String value) {
        if ("off".equals(value)) return 0;
        if ("low".equals(value)) return 1;
        return 2;
    }

    private static CommandResult runClimatePresetSeatHeat(int position, int level) {
        BydVehicleData snapshot = BydDataCollector.getInstance().getData();
        boolean fresh = hasFreshCompleteSeatState(snapshot);
        int[] cloudState = fresh
                ? seatStateWithTarget(snapshot.seatHeat, snapshot.seatCool, false, position, level)
                : new int[] { 0, 0, 0, 0 };
        VehicleCommandRouter.SeatHeatCommand command = new VehicleCommandRouter.SeatHeatCommand(
                position, level, cloudState[0], cloudState[1], cloudState[2], cloudState[3],
                true, fresh ? snapshot.seatClimateAtMs : 0L);
        return VehicleCommandRouter.getInstance().execute(command);
    }

    /**
     * Climate control routed through the command router.
     * power_on / power_off → SDK_FIRST (local HVAC, then OPENAIR / CLOSEAIR fallback).
     * set_temp / set_fan   → SDK_ONLY (no granular cloud command exposed).
     * Body: { "action": "power_on"|"power_off"|"set_temp"|"set_fan",
     *         "zone": 0|1|2, "temp": 15-33, "remoteDurationMinutes": 10|15|20|25|30,
     *         "fan": 1-7 }
     */
    private static void handleClimate(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            String action = jsonString(req, "action");
            if (action == null) action = "";
            VehicleCommand cmd;
            Integer powerOnAutoOffMinutes = null;
            switch (action) {
                case "power_on": {
                    double t = 22;
                    if (req.has("temp")) {
                        Double suppliedTemp = jsonNumber(req, "temp");
                        if (suppliedTemp == null
                                || !isValidClimateStartTemperature(suppliedTemp.doubleValue())) {
                            sendClimateInputError(out, response,
                                    "temp must be a number in range 15..33 C");
                            return;
                        }
                        t = suppliedTemp.doubleValue();
                    }
                    Integer remoteDuration = req.has("remoteDurationMinutes")
                            ? jsonInteger(req, "remoteDurationMinutes") : Integer.valueOf(20);
                    if (remoteDuration == null
                            || !isValidRemoteClimateDuration(remoteDuration.intValue())) {
                        sendClimateInputError(out, response,
                                "remoteDurationMinutes must be 10, 15, 20, 25, or 30");
                        return;
                    }
                    powerOnAutoOffMinutes = optionalAutoOffMinutes(req);
                    if (req.has("autoOffMinutes") && powerOnAutoOffMinutes == null) {
                        sendClimateInputError(out, response, "autoOffMinutes must be an integer from 0 to "
                                + com.overdrive.app.byd.AcAutoOffTimer.MAX_MINUTES);
                        return;
                    }
                    cmd = new VehicleCommandRouter.ClimateOnCommand(t, remoteDuration.intValue());
                    break;
                }
                case "power_off":
                    cmd = new VehicleCommandRouter.ClimateOffCommand();
                    break;
                // climate-parity: the climate on with the car's last settings, as BYD's own power key (the launcher's bar
                // and climate panel): no setpoint is written, where power_on writes one (22 C when none is given)
                case "resume":
                    cmd = new VehicleCommandRouter.ClimateResumeCommand();
                    break;
                // Arm/cancel the "run for N minutes then switch off" timer WITHOUT touching
                // the AC's current power state, so it can be set independently of the on
                // command (from the UI, HA, or a second automation step). Zero cancels; positive
                // values arm a timer. See AcAutoOffTimer for the single-timer / last-write-wins rules.
                case "auto_off_timer": {
                    Integer minutesValue = optionalAutoOffMinutes(req);
                    if (minutesValue == null) {
                        sendClimateInputError(out, response, "autoOffMinutes must be an integer from 0 to "
                                + com.overdrive.app.byd.AcAutoOffTimer.MAX_MINUTES);
                        return;
                    }
                    int minutes = minutesValue.intValue();
                    boolean armed = com.overdrive.app.byd.AcAutoOffTimer.arm(minutes);
                    // Log like every other climate action — this branch returns early and so
                    // never reaches the shared log line below, which previously left a
                    // "cancel when nothing was armed" call with no record at all.
                    logger.info("Climate: action=auto_off_timer minutes=" + minutes
                            + " armed=" + armed);
                    JSONObject timerResp = new JSONObject();
                    timerResp.put("success", true);
                    timerResp.put("armed", armed);
                    // Report the countdown ONLY for an actually-armed timer, so the two fields
                    // can never contradict each other (a failed arm used to be able to answer
                    // armed=false alongside a positive secondsRemaining).
                    timerResp.put("secondsRemaining",
                            armed ? com.overdrive.app.byd.AcAutoOffTimer.secondsRemaining() : -1);
                    HttpResponse.sendJson(out, timerResp.toString());
                    return;
                }
                case "set_temp": {
                    Integer zoneValue = jsonInteger(req, "zone");
                    if (zoneValue == null || zoneValue.intValue() < 0 || zoneValue.intValue() > 2) {
                        sendClimateInputError(out, response, "zone must be an integer from 0 to 2");
                        return;
                    }
                    Double suppliedTemp = jsonNumber(req, "temp");
                    if (suppliedTemp == null) {
                        sendClimateInputError(out, response, "temp must be a number in range "
                                + com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MIN_C + ".."
                                + com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MAX_C + " C");
                        return;
                    }
                    int zone = zoneValue.intValue();
                    double t = suppliedTemp.doubleValue();
                    // Reject an out-of-range request rather than clamping it. setAcTemperature
                    // now clamps (it must, so a °F conversion lands in-band), which on this
                    // endpoint would turn "set 40" into a SUCCESS that actually set 33 — a
                    // silent wrong answer. The old code failed such a request, so keeping the
                    // rejection here also preserves that contract for existing callers.
                    //
                    // NaN is checked EXPLICITLY: optDouble coerces "NaN" (and any unparseable
                    // string) to Double.NaN, and every NaN comparison is false — so a bare
                    // range test passes it through, Math.round(NaN) yields 0, and the clamp
                    // turns that into "AC set to minimum, success". Comparisons alone cannot
                    // catch this; only isNaN can.
                    if (!isValidClimateTemperature(t)) {
                        sendClimateInputError(out, response, "temp must be a number in range "
                                + com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MIN_C + ".."
                                + com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MAX_C + " C");
                        return;
                    }
                    cmd = new VehicleCommandRouter.ClimateSetTempCommand(zone, t);
                    break;
                }
                // RELATIVE step: "delta" dial notches (±1 = one degree in whatever unit the
                // head unit displays). Answers with the new setpoint so a caller can show it.
                // "area" selects which dial is READ (1=driver, 2=passenger); "zone" is the
                // write target (0 = both dials, matching the OEM's own step).
                case "step_temp": {
                    Integer zoneValue = req.has("zone") ? jsonInteger(req, "zone") : Integer.valueOf(0);
                    if (zoneValue == null || zoneValue.intValue() < 0 || zoneValue.intValue() > 2) {
                        sendClimateInputError(out, response, "zone must be an integer from 0 to 2");
                        return;
                    }
                    int zone = zoneValue.intValue();
                    // "area" is which dial to READ, and must be a real dial (1 or 2) — a step
                    // reads the current setpoint before adding the delta. Default it from the
                    // write zone: passenger writes read the passenger dial, and both driver and
                    // "both" (zone 0) read the driver dial (the OEM's own choice). An explicitly
                    // supplied area must still name a real dial, so invalid payloads never become
                    // a write using a silently substituted source value.
                    int areaDefault = (zone == 2)
                            ? com.overdrive.app.byd.BydDataCollector.AC_TEMP_AREA_PASSENGER
                            : com.overdrive.app.byd.BydDataCollector.AC_TEMP_AREA_DRIVER;
                    Integer areaValue = req.has("area") ? jsonInteger(req, "area")
                            : Integer.valueOf(areaDefault);
                    if (areaValue == null
                            || (areaValue.intValue() != com.overdrive.app.byd.BydDataCollector.AC_TEMP_AREA_DRIVER
                            && areaValue.intValue() != com.overdrive.app.byd.BydDataCollector.AC_TEMP_AREA_PASSENGER)) {
                        sendClimateInputError(out, response, "area must be an integer from 1 to 2");
                        return;
                    }
                    int area = areaValue.intValue();
                    Integer deltaValue = jsonInteger(req, "delta");
                    if (deltaValue == null) {
                        sendClimateInputError(out, response, "delta must be a non-zero integer");
                        return;
                    }
                    int delta = deltaValue.intValue();
                    if (delta == 0) {
                        response.put("success", false);
                        response.put("error", "delta must be non-zero");
                        HttpResponse.sendJson(out, response.toString());
                        return;
                    }
                    // Bound the step so a hand-crafted request can't sweep beyond one full range
                    // in a single call. Derived from the WIDER band (Fahrenheit spans 27 notches,
                    // 64..91, vs Celsius' 16) so the limit doesn't silently truncate a legitimate
                    // full-range step on a °F car; the clamp still stops it at the real end.
                    final int maxDelta = com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MAX_F
                            - com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MIN_F;
                    if (delta < -maxDelta || delta > maxDelta) {
                        response.put("success", false);
                        response.put("error", "delta out of range (-" + maxDelta + ".." + maxDelta + ")");
                        HttpResponse.sendJson(out, response.toString());
                        return;
                    }
                    VehicleCommandRouter.ClimateStepTempCommand step =
                            new VehicleCommandRouter.ClimateStepTempCommand(zone, area, delta);
                    CommandResult sr = VehicleCommandRouter.getInstance().execute(step);
                    logger.info("Climate: action=step_temp delta=" + delta + " " + sr.outcome
                            + " path=" + sr.path + " setpoint=" + step.resultSetpoint);
                    JSONObject stepResp = routedResponse(sr, "climate");
                    if (step.resultSetpoint != com.overdrive.app.byd.BydVehicleData.UNAVAILABLE) {
                        stepResp.put("setpoint", step.resultSetpoint);
                    }
                    HttpResponse.sendJson(out, stepResp.toString());
                    return;
                }
                case "set_fan": {
                    Integer fanValue = jsonInteger(req, "fan");
                    if (fanValue == null || fanValue.intValue() < 1 || fanValue.intValue() > 7) {
                        sendClimateInputError(out, response, "fan must be an integer from 1 to 7");
                        return;
                    }
                    int fan = fanValue.intValue();
                    cmd = new VehicleCommandRouter.ClimateSetFanCommand(fan);
                    break;
                }
                // RELATIVE step: "delta" fan levels from wherever the fan is now. Refused while
                // the AC is off; at 1 / 7 it succeeds without a write. Answers with the new level.
                case "step_fan": {
                    Integer deltaValue = jsonInteger(req, "delta");
                    if (deltaValue == null) {
                        sendClimateInputError(out, response, "delta must be a non-zero integer");
                        return;
                    }
                    int delta = deltaValue.intValue();
                    if (delta == 0) {
                        response.put("success", false);
                        response.put("error", "delta must be non-zero");
                        HttpResponse.sendJson(out, response.toString());
                        return;
                    }
                    // One full range per call at most (1..7 spans 6 levels); the clamp still
                    // stops a legal step at the real end.
                    final int maxDelta = com.overdrive.app.byd.BydDataCollector.AC_FAN_LEVEL_MAX
                            - com.overdrive.app.byd.BydDataCollector.AC_FAN_LEVEL_MIN;
                    if (delta < -maxDelta || delta > maxDelta) {
                        response.put("success", false);
                        response.put("error", "delta out of range (-" + maxDelta + ".." + maxDelta + ")");
                        HttpResponse.sendJson(out, response.toString());
                        return;
                    }
                    VehicleCommandRouter.ClimateStepFanCommand step =
                            new VehicleCommandRouter.ClimateStepFanCommand(delta);
                    CommandResult sr = VehicleCommandRouter.getInstance().execute(step);
                    logger.info("Climate: action=step_fan delta=" + delta + " " + sr.outcome
                            + " path=" + sr.path + " level=" + step.resultLevel);
                    JSONObject stepResp = routedResponse(sr, "climate");
                    if (step.resultLevel != com.overdrive.app.byd.BydVehicleData.UNAVAILABLE) {
                        stepResp.put("fanLevel", step.resultLevel);
                    }
                    HttpResponse.sendJson(out, stepResp.toString());
                    return;
                }
                case "auto_on":  cmd = new VehicleCommandRouter.AcAutoModeCommand(true);  break;
                case "auto_off": cmd = new VehicleCommandRouter.AcAutoModeCommand(false); break;
                case "sync_on":  cmd = new VehicleCommandRouter.AcTemperatureSyncCommand(true);  break;
                case "sync_off": cmd = new VehicleCommandRouter.AcTemperatureSyncCommand(false); break;
                case "fan_only_on":  cmd = new VehicleCommandRouter.FanOnlyModeCommand(true);  break;
                case "fan_only_off": cmd = new VehicleCommandRouter.FanOnlyModeCommand(false); break;
                case "max_cool_on":  cmd = new VehicleCommandRouter.AcMaxCoolingCommand(true);  break;
                case "max_cool_off": cmd = new VehicleCommandRouter.AcMaxCoolingCommand(false); break;
                case "purify_on":  cmd = new VehicleCommandRouter.AirPurifyCommand(true);  break;
                case "purify_off": cmd = new VehicleCommandRouter.AirPurifyCommand(false); break;
                case "steering_heat_on":  cmd = new VehicleCommandRouter.SteeringWheelHeatCommand(true);  break;
                case "steering_heat_off": cmd = new VehicleCommandRouter.SteeringWheelHeatCommand(false); break;
                // DiLink 5: the heated wheel on at strength 1 low, 2 medium or 3 high.
                case "steering_heat_level": {
                    Integer level = jsonInteger(req, "level");
                    if (!com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()
                            || level == null || level < 1 || level > 3) {
                        sendClimateInputError(out, response, "level must be 1, 2 or 3 (DiLink 5 only)");
                        return;
                    }
                    cmd = new VehicleCommandRouter.SteeringWheelHeatLevelCommand(level.intValue());
                    break;
                }
                // Airflow mode: OEM AC_WINDMODE 1..7, or its name (face, face_foot, foot,
                // foot_defrost, defrost, face_foot_defrost, face_defrost). Cars that offer
                // only 5 modes (AC_WIND_MODE_NUM) refuse 6 and 7.
                case "set_airflow": {
                    Integer modeValue = req.opt("mode") instanceof String
                            ? Integer.valueOf(com.overdrive.app.byd.AcVentControl
                                    .windModeFromName(req.optString("mode")))
                            : jsonInteger(req, "mode");
                    int mode = modeValue == null ? -1 : modeValue.intValue();
                    int count = BydDataCollector.getInstance().readAcWindModeCountNow();
                    if (!com.overdrive.app.byd.AcVentControl.isValidWindMode(mode, count)) {
                        sendClimateInputError(out, response, "mode must be 1.." + (count == 5 ? 5 : 7)
                                + " or one of face, face_foot, foot, foot_defrost, defrost"
                                + (count == 5 ? "" : ", face_foot_defrost, face_defrost"));
                        return;
                    }
                    cmd = new VehicleCommandRouter.AcAirflowCommand(mode);
                    break;
                }
                case "recirculate_on":  cmd = new VehicleCommandRouter.AcRecirculationCommand(true);  break;   // recirculation
                case "recirculate_off": cmd = new VehicleCommandRouter.AcRecirculationCommand(false); break;   // fresh air
                case "defrost_front_on":  cmd = new VehicleCommandRouter.FrontDefrostCommand(true);  break;
                case "defrost_front_off": cmd = new VehicleCommandRouter.FrontDefrostCommand(false); break;
                case "defrost_rear_on":  cmd = new VehicleCommandRouter.RearDefrostCommand(true);  break;
                case "defrost_rear_off": cmd = new VehicleCommandRouter.RearDefrostCommand(false); break;
                // Rear cabin (separate from the front-zone climate entities above), on a
                // car that has a rear A/C; the router refuses otherwise.
                case "rear_power_on":  cmd = new VehicleCommandRouter.RearAcPowerCommand(true);  break;
                case "rear_power_off": cmd = new VehicleCommandRouter.RearAcPowerCommand(false); break;
                case "set_rear_fan": {
                    Integer rearFanValue = jsonInteger(req, "fan");
                    int rearTop = BydDataCollector.getInstance().rearAcFanTop();
                    if (rearFanValue == null || rearFanValue.intValue() < 1 || rearFanValue.intValue() > rearTop) {
                        sendClimateInputError(out, response, "fan must be an integer from 1 to " + rearTop);
                        return;
                    }
                    cmd = new VehicleCommandRouter.RearAcFanCommand(rearFanValue.intValue());
                    break;
                }
                case "rear_lock_on":  cmd = new VehicleCommandRouter.RearAcLockCommand(true);  break;
                case "rear_lock_off": cmd = new VehicleCommandRouter.RearAcLockCommand(false); break;
                // Front vent mode per side: { side: driver|passenger, mode: free|focus|avoid|swing|off }.
                case "vent_mode": {
                    int side = climateSide(req);
                    String mode = jsonString(req, "mode");
                    if (side < 0) {
                        sendClimateInputError(out, response, "side must be driver or passenger");
                        return;
                    }
                    if (!com.overdrive.app.byd.AcVentControl.isValidMode(mode)) {
                        sendClimateInputError(out, response,
                                "mode must be one of free, focus, avoid, swing, off");
                        return;
                    }
                    cmd = new VehicleCommandRouter.AcVentModeCommand(side, mode);
                    break;
                }
                // One front vent's direction: { vent: driver_left|driver_right|passenger_left|
                // passenger_right, h, v } in whole degrees from straight ahead, clamped to the
                // vent's range. Answers with the values actually sent.
                case "vent_direction": {
                    int vent = com.overdrive.app.byd.AcVentControl.ventIndex(jsonString(req, "vent"));
                    Integer h = jsonInteger(req, "h");
                    Integer v = jsonInteger(req, "v");
                    if (vent < 0) {
                        sendClimateInputError(out, response,
                                "vent must be driver_left, driver_right, passenger_left or passenger_right");
                        return;
                    }
                    if (h == null || v == null || Math.abs(h.intValue()) > 90 || Math.abs(v.intValue()) > 90) {
                        sendClimateInputError(out, response, "h and v must be integers from -90 to 90");
                        return;
                    }
                    VehicleCommandRouter.AcVentDirectionCommand dir =
                            new VehicleCommandRouter.AcVentDirectionCommand(
                                    vent, h.intValue(), v.intValue(), ventsRightHandDrive());
                    CommandResult dr = VehicleCommandRouter.getInstance().execute(dir);
                    invalidateClimateLiveReadbacks();
                    logger.info("Climate: action=vent_direction vent=" + vent + " h=" + h + " v=" + v
                            + " " + dr.outcome + " path=" + dr.path);
                    JSONObject dirResp = routedResponse(dr, action);
                    int[] sent = dir.sent;
                    if (sent != null) {
                        dirResp.put("h", sent[0]);
                        dirResp.put("v", sent[1]);
                    }
                    HttpResponse.sendJson(out, dirResp.toString());
                    return;
                }
                default:
                    logger.warn("Climate: unknown action '" + action + "'");
                    response.put("success", false);
                    response.put("error", Messages.get("errors.vehicle_unknown_action_with_action", action));
                    HttpResponse.sendJson(out, response.toString());
                    return;
            }
            // A climate start or absolute setpoint can switch an off car on (router wake).
            if (("power_on".equals(action) || cmd.wakeVehicleIfOff())
                    && !StepUpGate.require(StepUpGate.POWER_ON, out)) return;
            // An off car answers a climate start with success and stays off; tell the owner when
            // it can be woken instead. Automations keep the existing routing.
            if ("power_on".equals(action) && !HttpServer.isAutomationRequest()) {
                long holdMs = VehicleCommandRouter.getInstance().climateWakeHoldOffMs(cmd);
                if (holdMs > 0L) {
                    long seconds = (holdMs + 999L) / 1000L;
                    logger.info("Climate: action=power_on held: switched off "
                            + "too recently to wake, retry in " + seconds + " s");
                    JSONObject held = routedResponse(CommandResult.failed(
                            VehicleCommandRouter.Path.NONE,
                            Messages.get("vehicle_control.climate_wake_after_off", seconds),
                            0L, null), action);
                    held.put("retryAfterSeconds", seconds);
                    HttpResponse.sendJson(out, held.toString());
                    return;
                }
            }
            CommandResult r = VehicleCommandRouter.getInstance().execute(cmd);
            invalidateClimateLiveReadbacks();
            logger.info("Climate: action=" + action + " " + r.outcome + " path=" + r.path);
            // Auto-off timer bookkeeping, applied only when the command actually took effect
            // so a refused/failed write never leaves a timer that would switch off an AC this
            // request never managed to switch on.
            if (r.outcome == VehicleCommandRouter.Outcome.SUCCESS) {
                if ("set_temp".equals(action)
                        && !HttpServer.isAutomationRequest()) {
                    GenAiRoutineLearner.recordClimate(
                            req.optInt("zone", 0),
                            req.optDouble("temp"));
                }
                if ("power_on".equals(action)) {
                    // "on for N minutes". Only a POSITIVE value acts; 0 deliberately leaves any
                    // pending window untouched rather than cancelling it.
                    //
                    // It is tempting to treat an explicit 0 as "Stay on → cancel" (so this agrees
                    // with the standalone timer action, where 0 does cancel), but it must NOT:
                    // the setAc template ALWAYS emits this key, and an automation saved before
                    // the field existed gets the retrofit default 0. So a legacy "when unlocked →
                    // AC on" rule would silently cancel a 30-minute window the user had just
                    // armed from the UI. `req.has()` cannot tell "the user chose Stay on" from
                    // "this row defaulted to 0" — both arrive as 0. Use the dedicated
                    // AC Switch-off Timer action (or auto_off_timer with 0) to cancel.
                    if (powerOnAutoOffMinutes != null && powerOnAutoOffMinutes.intValue() > 0) {
                        com.overdrive.app.byd.AcAutoOffTimer.arm(powerOnAutoOffMinutes.intValue());
                    }
                }
                // NOTE: power_off does NOT need to cancel the window here — VehicleCommandRouter
                // retires it centrally on any successful ClimateOffCommand, so every surface (this
                // endpoint, Home Assistant/MQTT, key mapping) behaves identically.
            }
            JSONObject resp = routedResponse(r, action);
            HttpResponse.sendJson(out, resp.toString());
        } catch (Exception e) {
            logger.warn("Climate command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Schedule remote preconditioning through BYD cloud's BOOKINGAIR command.
     *
     * <p>Body: {@code { action: "create"|"update"|"delete", bookingId?,
     * bookingTime?, temp?, durationMinutes? }}. Times are epoch seconds. Create/update require a
     * future booking time, 15..31 C whole-degree temperature, and one of the OEM's duration
     * values (10/15/20/25/30 minutes); delete requires only the booking id.
     */
    private static void handleClimateSchedule(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            String action = jsonString(req, "action");
            if (!"create".equals(action) && !"update".equals(action) && !"delete".equals(action)) {
                response.put("success", false);
                response.put("error", "action must be create, update, or delete");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            // A booked climate start can switch the car on later.
            if (!"delete".equals(action) && !StepUpGate.require(StepUpGate.POWER_ON, out)) return;

            Long bookingId = req.has("bookingId") ? jsonLong(req, "bookingId") : null;
            if (("update".equals(action) || "delete".equals(action))
                    && (bookingId == null || bookingId.longValue() <= 0L)) {
                response.put("success", false);
                response.put("error", "bookingId must be a positive integer for update or delete");
                HttpResponse.sendJson(out, response.toString());
                return;
            }

            Long bookingTime = null;
            Double temp = null;
            Integer duration = null;
            if (!"delete".equals(action)) {
                bookingTime = jsonLong(req, "bookingTime");
                long nowSeconds = System.currentTimeMillis() / 1000L;
                if (bookingTime == null || bookingTime.longValue() <= nowSeconds + 30L) {
                    response.put("success", false);
                    response.put("error", "bookingTime must be an epoch-second time at least 30 seconds in the future");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                temp = req.has("temp") ? jsonNumber(req, "temp") : Double.valueOf(22D);
                if (temp == null || temp.doubleValue() != Math.rint(temp.doubleValue())
                        || temp.doubleValue() < 15D || temp.doubleValue() > 31D) {
                    response.put("success", false);
                    response.put("error", "temp must be a whole number from 15 to 31 C");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                duration = req.has("durationMinutes") ? jsonInteger(req, "durationMinutes")
                        : Integer.valueOf(20);
                if (duration == null || !isValidRemoteClimateDuration(duration.intValue())) {
                    response.put("success", false);
                    response.put("error", "durationMinutes must be 10, 15, 20, 25, or 30");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
            }

            int mode = "create".equals(action) ? VehicleCommandRouter.ClimateScheduleCommand.CREATE
                    : "update".equals(action) ? VehicleCommandRouter.ClimateScheduleCommand.MODIFY
                    : VehicleCommandRouter.ClimateScheduleCommand.REMOVE;
            CommandResult result = VehicleCommandRouter.getInstance().execute(
                    new VehicleCommandRouter.ClimateScheduleCommand(
                            mode, bookingId, bookingTime, temp, duration));
            logger.info("ClimateSchedule: action=" + action + " bookingId=" + bookingId
                    + " result=" + result.outcome + " path=" + result.path);
            JSONObject resp = routedResponse(result, "climate-schedule-" + action);
            if (result.outcome == VehicleCommandRouter.Outcome.SUCCESS) {
                // Cloud booking IDs exceed JavaScript's precise integer range. Keep them
                // decimal text on every response path so callers can safely reuse them.
                if (bookingId != null) resp.put("bookingId", String.valueOf(bookingId.longValue()));
                if (bookingTime != null) resp.put("bookingTime", bookingTime.longValue());
                if (temp != null) resp.put("temp", temp.doubleValue());
                if (duration != null) resp.put("durationMinutes", duration.intValue());
            } else {
                resp.put("requestedAction", action);
                if (bookingId != null) {
                    resp.put("requestedBookingId", String.valueOf(bookingId.longValue()));
                }
                if (bookingTime != null) resp.put("requestedBookingTime", bookingTime.longValue());
            }
            HttpResponse.sendJson(out, resp.toString());
        } catch (Exception e) {
            logger.warn("ClimateSchedule command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /** Cloud-reported BOOKINGAIR schedules. An empty list is explicitly not a deletion proof. */
    private static void handleGetClimateSchedule(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        try {
            com.overdrive.app.byd.cloud.BydCloudConfig cfg =
                    com.overdrive.app.byd.cloud.BydCloudConfig.fromUnifiedConfig();
            if (!cfg.isConfigured() || cfg.vin == null || cfg.vin.isEmpty()) {
                response.put("success", true);
                response.put("supported", false);
                response.put("reason", "cloud_not_configured");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            com.overdrive.app.byd.cloud.BydCloudClient client =
                    com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance().getSharedClient();
            if (client == null) {
                response.put("success", true);
                response.put("supported", false);
                response.put("reason", "cloud_client_unavailable");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            // Capability is decided by CONFIGURATION, not by this read succeeding. The list
            // call needs the car reachable, so an asleep vehicle, a rate-limit or a network
            // blip used to return success=false and leave the caller unable to tell
            // "feature absent" from "couldn't ask right now" — which hid the scheduling UI
            // outright. Report supported=true first, then attach the bookings if we got them.
            response.put("success", true);
            response.put("supported", true);
            response.put("source", "cloud");
            try {
                JSONObject bookings = client.fetchClimateBookingList(cfg.vin);
                response.put("bookings", bookingIdsAsDecimalStrings(bookings));
                response.put("emptyBookingsMayBeStale", true);
            } catch (Exception readFailed) {
                // No booking list this time. Omit `bookings` entirely rather than sending an
                // empty one, and keep the stale flag set so an absent list is never read as
                // proof that no schedule exists.
                logger.warn("ClimateSchedule list read failed: " + readFailed.getMessage());
                response.put("bookingsUnavailable", true);
                response.put("emptyBookingsMayBeStale", true);
                response.put("reason", "vehicle_unreachable");
            }
        } catch (Exception e) {
            logger.warn("ClimateSchedule read failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * BYD booking IDs are 64-bit and commonly exceed JavaScript's exact-integer range. Return
     * them as decimal text so a list response can be fed straight back into update/delete without
     * losing low bits in a browser, Home Assistant template, or other JSON client.
     */
    private static JSONObject bookingIdsAsDecimalStrings(JSONObject bookings) {
        if (bookings == null) return new JSONObject();
        try {
            JSONObject safe = new JSONObject(bookings.toString());
            org.json.JSONArray entries = safe.optJSONArray("listInfo");
            if (entries == null) return safe;
            for (int i = 0; i < entries.length(); i++) {
                Object entry = entries.opt(i);
                if (!(entry instanceof JSONObject)) continue;
                JSONObject booking = (JSONObject) entry;
                Long bookingId = jsonLong(booking, "bookingId");
                if (bookingId != null && bookingId.longValue() > 0L) {
                    booking.put("bookingId", String.valueOf(bookingId.longValue()));
                }
            }
            return safe;
        } catch (Exception ignored) {
            // Preserve the cloud payload if it is not in the expected list shape.
            return bookings;
        }
    }

    /**
     * Seat heating / ventilation / memory-recall — SDK-first. The optional cloud
     * fallback is stateful. The router dispatches it only after obtaining a
     * fresh complete driver/passenger state from local telemetry or BYD cloud.
     *
     * Body: { "action": "heating"|"ventilation"|"position"|"save",
     *         "position": 1|2, "level": 0-2 (0-3 on a seat with a third level),
     *         "driverHeat": 0-2, "driverVent": 0-3,
     *         "passengerHeat": 0-2, "passengerVent": 0-3 }
     *
     * <p>{@code level} is 0=off / 1=low / 2=high, and 3 on a seat that proved a third level
     * ({@code coolTopLevel} / {@code heatTopLevel} 3). A 3 used to be accepted, silently collapsed
     * to 2, and echoed back as 3, so a caller was told a level the seat never reached; a level above
     * the seat's top is refused.
     *
     * <p>"position" recalls a stored driver-seat memory slot (1-2); "save" stores
     * the seat's current physical position into that slot. Both are driver-only,
     * SDK-only (no BYD cloud equivalent for seat memory). One held back on purpose
     * fails with a {@code reason}: seat_memory_moving, seat_memory_just_sent,
     * seat_memory_unreadable (Sealion 7, #2018), seat_memory_busy, or
     * seat_memory_car_off (a DiLink 5 recall while the car isn't on).
     */
    private static void handleSeat(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            Object actionValue = req.opt("action");
            String action = actionValue instanceof String
                    ? ((String) actionValue).trim().toLowerCase() : "";
            if (!"heating".equals(action) && !"ventilation".equals(action)
                    && !"position".equals(action) && !"save".equals(action)) {
                response.put("success", false);
                response.put("error", "seat action must be heating, ventilation, position, or save");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            // Service Mode's Seat Positions pause covers the car's own seat memory too: a recall moves the seat and a
            // save rewrites its slot. The router refuses them on every other route.
            if (("position".equals(action) || "save".equals(action))
                    && ServiceModeFeatureGate.isPaused("seat_positions")) {
                response.put("success", false);
                response.put("error", Messages.get("errors.seatpos_paused_by_service_mode"));
                HttpResponse.sendJson(out, 423, response.toString());
                return;
            }
            Integer positionValue = jsonInteger(req, "position");
            if (positionValue == null || positionValue.intValue() < 1 || positionValue.intValue() > 2) {
                response.put("success", false);
                response.put("error", "seat position must be 1 or 2");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            int position = positionValue.intValue();
            VehicleCommand cmd;
            Integer levelValue = jsonInteger(req, "level");
            Integer driverHeat = optionalSeatLevel(req, "driverHeat");
            Integer driverVent = optionalSeatLevel(req, "driverVent");
            Integer passengerHeat = optionalSeatLevel(req, "passengerHeat");
            Integer passengerVent = optionalSeatLevel(req, "passengerVent");
            boolean hasAnySeatState = req.has("driverHeat") || req.has("driverVent")
                    || req.has("passengerHeat") || req.has("passengerVent");
            boolean hasCompleteSeatState = driverHeat != null && driverVent != null
                    && passengerHeat != null && passengerVent != null;
            if (hasAnySeatState && !hasCompleteSeatState) {
                response.put("success", false);
                response.put("error", "seat climate state must include all four levels (0-3)");
                HttpResponse.sendJson(out, response.toString());
                return;
            }

            if ("position".equals(action)) {
                cmd = new VehicleCommandRouter.SeatMemoryCommand(position, false);
            } else if ("save".equals(action)) {
                cmd = new VehicleCommandRouter.SeatMemoryCommand(position, true);
            } else {
                int topLevel = "ventilation".equals(action)
                        ? BydDataCollector.getInstance().getSeatCoolingTopLevel(position)
                        : BydDataCollector.getInstance().getSeatHeatingTopLevel(position);
                if (levelValue == null || levelValue.intValue() < 0 || levelValue.intValue() > topLevel) {
                    response.put("success", false);
                    response.put("error", Messages.get("errors.vehicle_seat_level_range",
                            String.valueOf(topLevel)));
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                int level = levelValue.intValue();
                BydVehicleData snap = BydDataCollector.getInstance().getData();
                // The SDK writes an individual seat, while the cloud command overwrites all
                // four zones. Client state may be stale or merely a UI default, so it is
                // validation-only and never authorizes a composite cloud fallback.
                boolean localSeatStateFresh = hasFreshCompleteSeatState(snap);
                int[] cloudSeatState = localSeatStateFresh
                        ? seatStateWithTarget(snap.seatHeat, snap.seatCool,
                                "ventilation".equals(action), position, level)
                        : new int[] { 0, 0, 0, 0 };
                if ("ventilation".equals(action)) {
                    cmd = new VehicleCommandRouter.SeatVentCommand(position, level,
                            cloudSeatState[0], cloudSeatState[1],
                            cloudSeatState[2], cloudSeatState[3], true,
                            localSeatStateFresh ? snap.seatClimateAtMs : 0L);
                } else {
                    cmd = new VehicleCommandRouter.SeatHeatCommand(position, level,
                            cloudSeatState[0], cloudSeatState[1],
                            cloudSeatState[2], cloudSeatState[3], true,
                            localSeatStateFresh ? snap.seatClimateAtMs : 0L);
                }
            }
            // "position"/"save" carry a memory slot, not a seat (#1794).
            boolean memory = "position".equals(action) || "save".equals(action);
            // Only this request's hold counts: drop one an earlier command left on this thread.
            if (memory) takeSeatMemoryHold();
            CommandResult r = VehicleCommandRouter.getInstance().execute(cmd);
            String hold = memory ? takeSeatMemoryHold() : null;
            if (r.outcome != VehicleCommandRouter.Outcome.FAILED) hold = null;
            logger.info("Seat: action=" + action
                    + (memory ? " slot=" + position : " pos=" + seatPosName(position))
                    + " level=" + levelValue + " " + r.outcome + (hold != null ? " (" + hold + ")" : ""));
            JSONObject resp = routedResponse(r, action);
            if (hold != null) resp.put("reason", hold);
            resp.put("position", position);
            if (levelValue != null) resp.put("level", levelValue.intValue());
            HttpResponse.sendJson(out, resp.toString());
        } catch (Exception e) {
            logger.warn("Seat command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Light controls — SDK_ONLY routed.
     * Body: { "target": "dayTimeLight", "enable": true|false }
     * Body: { "target": "ambientColour", "value": 1-31 }
     */
    private static void handleLights(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            String target = req.optString("target", null);
            VehicleCommand cmd;
            if ("dayTimeLight".equals(target)) {
                Boolean enabled = jsonBoolean(req, "enable");
                if (enabled == null) {
                    response.put("success", false);
                    response.put("error", "enable must be boolean");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.LightsCommand(enabled.booleanValue());
            } else if ("ambientColour".equals(target) && req.has("rgb")) {
                // Any colour; the collector writes the nearest one this car's palette has.
                int rgb = com.overdrive.app.byd.light.AmbientPalette.parseRgb(
                        req.optString("rgb", null));
                if (rgb <= 0) {
                    response.put("success", false);
                    response.put("error", "ambientColour rgb must be a non-black #RRGGBB colour");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                String zone = req.has("zone") ? jsonString(req, "zone") : "both";
                if (!"front".equals(zone) && !"rear".equals(zone) && !"both".equals(zone)) {
                    response.put("success", false);
                    response.put("error", "ambientColour zone must be front, rear, or both");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = VehicleCommandRouter.AmbientColourCommand.rgb(rgb, zone);
            } else if ("ambientColour".equals(target) && isDiLink5AutomationColour(req)) {
                // A DiLink 5 automation restoring a captured colour above 31: the collector checks
                // it against the car's own count. The pages keep 1-31.
                String zone = req.has("zone") ? jsonString(req, "zone") : "both";
                if (!"front".equals(zone) && !"rear".equals(zone) && !"both".equals(zone)) {
                    response.put("success", false);
                    response.put("error", "ambientColour zone must be front, rear, or both");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.AmbientColourCommand(
                        jsonInteger(req, "value").intValue(), zone);
            } else if ("ambientColour".equals(target)) {
                Integer value = jsonInteger(req, "value");
                if (value == null || value.intValue() < 1 || value.intValue() > 31) {
                    response.put("success", false);
                    response.put("error", "ambientColour value must be 1-31");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                // Optional zone (front/rear/both); default both keeps prior whole-cabin behaviour.
                String zone = req.has("zone") ? jsonString(req, "zone") : "both";
                if (!"front".equals(zone) && !"rear".equals(zone) && !"both".equals(zone)) {
                    response.put("success", false);
                    response.put("error", "ambientColour zone must be front, rear, or both");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.AmbientColourCommand(value.intValue(), zone);
            } else if ("welcomeLight".equals(target)) {
                Boolean enabled = jsonBoolean(req, "enable");
                if (enabled == null) {
                    response.put("success", false);
                    response.put("error", "enable must be boolean");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.WelcomeLightCommand(enabled.booleanValue());
            } else if ("readingLight".equals(target)) {
                Boolean enabled = jsonBoolean(req, "enable");
                if (enabled == null) {
                    response.put("success", false);
                    response.put("error", "enable must be boolean");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.ReadingLightCommand(enabled.booleanValue());
            } else if ("ambientMusic".equals(target)) {
                Boolean enabled = jsonBoolean(req, "enable");
                if (enabled == null) {
                    response.put("success", false);
                    response.put("error", "enable must be boolean");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.AmbientMusicModeCommand(enabled.booleanValue());
            } else if ("turnSignalLeft".equals(target) || "turnSignalRight".equals(target)) {
                Boolean enabled = jsonBoolean(req, "enable");
                if (enabled == null) {
                    response.put("success", false);
                    response.put("error", "enable must be boolean");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.TurnSignalCommand(
                        "turnSignalLeft".equals(target)
                                ? com.overdrive.app.byd.BydDataCollector.TURN_SIGNAL_LEFT
                                : com.overdrive.app.byd.BydDataCollector.TURN_SIGNAL_RIGHT,
                        enabled.booleanValue());
            } else if ("headlightLevel".equals(target)) {
                // REJECT out of range rather than let the setter clamp it: a request for 50 was
                // clamped to 11 and answered success:true, so the caller was told a level it never
                // got. Same reject-not-clamp policy the AC temperature endpoint uses.
                Integer value = jsonInteger(req, "value");
                if (value == null || value.intValue() < 1 || value.intValue() > 11) {
                    response.put("success", false);
                    response.put("error", "headlightLevel value must be 1-11");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.HeadlightLevelCommand(value.intValue());
            } else {
                response.put("success", false);
                response.put("error", Messages.get("errors.vehicle_unsupported_target_with_target", target));
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            CommandResult r = VehicleCommandRouter.getInstance().execute(cmd);
            logger.info("Lights: target=" + target + " " + r.outcome);
            JSONObject resp = routedResponse(r, "lights");
            resp.put("target", target);
            if (cmd instanceof VehicleCommandRouter.AmbientColourCommand
                    && ((VehicleCommandRouter.AmbientColourCommand) cmd).rgb >= 0) {
                int written = ((VehicleCommandRouter.AmbientColourCommand) cmd).resultColour;
                if (written >= 1 && written <= 31) resp.put("colour", written);
            }
            HttpResponse.sendJson(out, resp.toString());
        } catch (Exception e) {
            logger.warn("Light command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /** A DiLink 5 automation's colour 32-127 (a captured one, say); only the collector knows the car's count. */
    private static boolean isDiLink5AutomationColour(JSONObject req) {
        Integer value = jsonInteger(req, "value");
        return value != null && value.intValue() > 31 && value.intValue() <= 127
                && HttpServer.isAutomationRequest()
                && com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
    }

    /**
     * ADAS controls — SDK_ONLY routed.
     * Body: { "target": "speedLimitWarning"|"esp", "enable": true|false }
     * ESP (Electronic Stability Program) is a SAFETY control; enable=false disables
     * stability control. Many vehicles re-enable it at the next ignition cycle.
     */
    private static void handleAdas(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            String target = req.optString("target", null);
            VehicleCommand cmd;
            Boolean enabled = null;
            Integer mode = null;
            if ("speedLimitWarning".equals(target)) {
                enabled = jsonBoolean(req, "enable");
                if (enabled == null) {
                    response.put("success", false);
                    response.put("error", "enable must be boolean");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.AdasSpeedLimitWarningCommand(enabled.booleanValue());
            } else if ("esp".equals(target)) {
                enabled = jsonBoolean(req, "enable");
                if (enabled == null) {
                    response.put("success", false);
                    response.put("error", "enable must be boolean");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.AdasEspCommand(enabled.booleanValue());
            } else if ("laneAssist".equals(target)) {
                mode = jsonInteger(req, "mode");
                if (mode == null || mode.intValue() < 0 || mode.intValue() > 3) {
                    response.put("success", false);
                    response.put("error", "laneAssist mode must be an integer from 0 to 3");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                cmd = new VehicleCommandRouter.AdasLaneAssistCommand(mode.intValue());
            } else {
                response.put("success", false);
                response.put("error", Messages.get("errors.vehicle_unsupported_target_with_target", target));
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            CommandResult r = VehicleCommandRouter.getInstance().execute(cmd);
            logger.info("Adas: target=" + target + " enable=" + enabled + " mode=" + mode
                    + " " + r.outcome);
            // DI5 has no verified speed-limit-warning write yet; this tile starts on-car calibration.
            if ("speedLimitWarning".equals(target)
                    && r.outcome != VehicleCommandRouter.Outcome.SUCCESS
                    && com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                com.overdrive.app.byd.dilink5.Dilink5CalibrationRecorder.start(
                        BydDataCollector.getInstance().getRuntimeContext());
                logDiLink5CalibrationContext();
            }
            JSONObject resp = routedResponse(r, "adas");
            resp.put("target", target);
            if (enabled != null) resp.put("enable", enabled.booleanValue());
            if (mode != null) resp.put("mode", mode.intValue());
            HttpResponse.sendJson(out, resp.toString());
        } catch (Exception e) {
            logger.warn("Adas command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Read-only ADAS state — currently the raw ESP/ESC readback, so the (guessed)
     * ESP feature id can be verified on-car before the toggle is trusted. Returns
     * the raw SDK int plus a best-effort parsed on/off (1=on, 0=off; -1=unavailable).
     */
    private static void handleAdasState(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        try {
            BydDataCollector collector = BydDataCollector.getInstance();
            int espRaw = collector.getEspState();
            int itacRaw = collector.getItacState();
            // success if either readback yielded a usable value
            response.put("success", espRaw >= 0 || itacRaw >= 0);
            JSONObject esp = new JSONObject();
            esp.put("raw", espRaw);
            // ESP uses the OEM SDK's INVERTED convention on adasDevice: raw 0 = ON, 1 = OFF
            // (matches setEspState / ControlStates.espOnOff). Reporting it the old 1=on way would show
            // stability control backwards on the verification endpoint.
            if (espRaw == 0) esp.put("on", true);
            else if (espRaw == 1) esp.put("on", false);
            // any other value (incl. -1) → "on" omitted: unavailable / unknown encoding
            response.put("esp", esp);
            JSONObject itac = new JSONObject();
            itac.put("raw", itacRaw);
            // Inverted as well: 0 = on
            if (itacRaw == 0) itac.put("on", true);
            else if (itacRaw == 1) itac.put("on", false);
            response.put("itac", itac);
            HttpResponse.sendJson(out, response.toString());
        } catch (Exception e) {
            logger.warn("Adas state read failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Setting controls — SDK_ONLY routed.
     * Body: { "target": "childPresenceDetection", "value": 1|2|3 }
     * The value 1 is for on, 2 is for off and 3 is for delay
     */
    private static void handleSetting(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            String target = req.optString("target", null);
            if (!"childPresenceDetection".equals(target)) {
                response.put("success", false);
                response.put("error", Messages.get("errors.vehicle_unsupported_target_with_target", target));
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            Integer value = jsonInteger(req, "value");
            if (value == null || value.intValue() < 1 || value.intValue() > 3) {
                response.put("success", false);
                response.put("error", "childPresenceDetection value must be 1, 2, or 3");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            CommandResult r = VehicleCommandRouter.getInstance()
                    .execute(new VehicleCommandRouter.SettingChildPresenceDetectionCommand(value.intValue()));
            logger.info("Adas: target=childPresenceDetection value=" + value + " " + r.outcome);
            JSONObject resp = routedResponse(r, "setting");
            resp.put("target", target);
            resp.put("value", value.intValue());
            HttpResponse.sendJson(out, resp.toString());
        } catch (Exception e) {
            logger.warn("Setting command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Media controls — Android-level, not cloud/CAN.
     * Body: { "target": "volume", "value": 0-100, "channel": "media" }
     *          → volume on the chosen audio channel as a percentage
     *       { "target": "brightness", "value": 0-100 } → infotainment screen brightness
     *       { "target": "cluster_brightness", "value": 0-100 } → driver-cluster brightness
     *       { "target": "hud_brightness", "value": 0-100 } → head-up-display brightness
     *
     * Volume is applied via AudioManager on the daemon's app context, mapping the
     * 0-100 percentage onto the chosen stream's real max index so it is
     * device-independent. The optional "channel" selects the Android stream
     * (media/navigation/voice/phone/system/alarm/ring); default "media" (STREAM_MUSIC)
     * preserves the original single-channel behaviour. Brightness targets reuse the
     * proven dedicated BydAutoSettingDevice setters (setInfotainmentBrightness /
     * setDriverDisplayBrightness / setHUDBrightness), all 0-100.
     */
    private static String drivingSafetyGuardForDisplayTarget(String target) {
        if ("brightness".equals(target)
                || "cluster_brightness".equals(target)
                || "hud_brightness".equals(target)) {
            return DrivingSafetyGuard.GUARD_DISPLAY_BRIGHTNESS;
        }
        if ("hud_power".equals(target) || "screen_power".equals(target)) {
            return DrivingSafetyGuard.GUARD_DISPLAY_POWER;
        }
        return null;
    }

    /** {@code {"target":"hud_height","value":1-21}} on DiLink 5; refused unless confirmed parked. */
    private static void handleHudHeight(OutputStream out, JSONObject req) throws Exception {
        JSONObject response = new JSONObject();
        Integer value = jsonInteger(req, "value");
        if (value == null || value < 1 || value > 21) {
            response.put("success", false);
            response.put("error", "value must be 1-21");
            HttpResponse.sendJson(out, response.toString());
            return;
        }
        if (DrivingSafetyGuard.isActionBlocked(DrivingSafetyGuard.GUARD_HUD_HEIGHT)) {
            response.put("success", false);
            response.put("outcome", "blocked_driving");
            response.put("error", Messages.get("vehicle_control.blocked_driving"));
            HttpResponse.sendJson(out, 409, response.toString());
            return;
        }
        CommandResult routed = VehicleCommandRouter.getInstance().execute(
                new VehicleCommandRouter.HudHeightCommand(value));
        logger.info("Media: target=hud_height value=" + value + " " + routed.outcome);
        JSONObject resp = routedResponse(routed, "hud-height");
        resp.put("target", "hud_height");
        resp.put("value", value.intValue());
        HttpResponse.sendJson(out, resp.toString());
    }

    private static void handleMedia(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            String target = jsonString(req, "target");
            // The voice assistant's media-session control (state / pause / resume of the session
            // that is actually playing). Its own reply shape; every other target is unchanged.
            if ("media_session".equals(target)) {
                HttpResponse.sendJson(out, MediaSessionControl.handle(req).toString());
                return;
            }
            // The voice assistant's hold of the head unit's own assistant duck (state / duck / release).
            if ("media_duck".equals(target)) {
                HttpResponse.sendJson(out, MediaDuckControl.handle(req).toString());
                return;
            }
            // DiLink 5 HUD height: BYD's raw 1-21 (its screen shows raw - 11), parked only.
            if ("hud_height".equals(target)
                    && com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                handleHudHeight(out, req);
                return;
            }
            // Volume is an ABSOLUTE step index (0..stream max, ~40 for media on this head
            // unit — matching the car's own volume button), NOT a 0-100 percentage; its
            // upper bound is the real stream max, enforced by clamping in
            // setChannelVolumeIndex. Brightness stays a 0-100 percentage. So only
            // brightness targets are range-checked to 0-100 here; volume just needs >= 0.
            // Media transport keys (play/pause/next/prev) carry no numeric value, and
            // relative volume steps allow a signed value — so exclude both from the
            // ">= 0" / "0-100" numeric guards below.
            boolean isMediaKey = "media_key".equals(target);
            boolean isVolumeStep = "volume_step".equals(target);
            boolean isVolume = "volume".equals(target);
            boolean isAmbientBrightness = "ambient_brightness".equals(target);
            boolean isAmbientPower = "ambient_power".equals(target);
            boolean isBrightness = "brightness".equals(target);
            boolean isClusterBrightness = "cluster_brightness".equals(target);
            boolean isHudBrightness = "hud_brightness".equals(target);
            boolean isHudPower = "hud_power".equals(target);
            boolean isScreenPower = "screen_power".equals(target);
            boolean isNumericTarget = isVolumeStep || isVolume || isAmbientBrightness
                    || isAmbientPower || isBrightness || isClusterBrightness || isHudBrightness
                    || isHudPower || isScreenPower;
            if (!isMediaKey && !isNumericTarget) {
                response.put("success", false);
                response.put("error", Messages.get("errors.vehicle_unsupported_target_with_target", target));
                HttpResponse.sendJson(out, response.toString());
                return;
            }

            int value = -1;
            if (isNumericTarget) {
                Integer suppliedValue = jsonInteger(req, "value");
                if (suppliedValue == null) {
                    response.put("success", false);
                    response.put("error", "value must be an integer");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                value = suppliedValue.intValue();
            }
            if (isVolumeStep && value != -1 && value != 1) {
                response.put("success", false);
                response.put("error", "volume_step value must be -1 or 1");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            if (!isMediaKey && !isVolumeStep && (value < 0 || (!isVolume && value > 100))) {
                response.put("success", false);
                response.put("error", isVolume ? "value must be >= 0" : "value must be 0-100");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            String volumeChannel = null;
            if (isVolume || isVolumeStep) {
                volumeChannel = optionalVolumeChannel(req);
                if (volumeChannel == null) {
                    response.put("success", false);
                    response.put("error", "volume channel must be media, navigation, voice, phone, call, system, alarm, or ring");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
            }
            String displaySafetyGuard = drivingSafetyGuardForDisplayTarget(target);
            if (displaySafetyGuard != null
                    && !(isHudPower && value > 0)
                    && DrivingSafetyGuard.isActionBlocked(displaySafetyGuard)) {
                response.put("success", false);
                response.put("outcome", "blocked_driving");
                response.put("error", Messages.get("vehicle_control.blocked_driving"));
                HttpResponse.sendJson(out, 409, response.toString());
                return;
            }
            boolean ok;
            if (isMediaKey) {
                // Transport control via AudioManager.dispatchMediaKeyEvent — a Binder
                // call the daemon CAN make (unlike a MediaPlayer track). key = play_pause
                // / play / pause / next / previous.
                ok = dispatchMediaKey(req.optString("key", ""));
            } else if (isVolumeStep) {
                // Relative volume: read-modify-write ±1 step on the chosen channel.
                ok = stepChannelVolume(volumeChannel, value);
            } else if (isVolume) {
                // Optional channel; default "media" keeps the pre-existing behaviour.
                ok = setChannelVolumeIndex(volumeChannel, value);
            } else if (isAmbientBrightness) {
                // Optional zone (front/rear/both); default both preserves prior whole-cabin
                // behaviour for callers that don't send a zone.
                String zone = optionalAmbientZone(req);
                if (zone == null) {
                    response.put("success", false);
                    response.put("error", "ambient zone must be front, rear, or both");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                CommandResult routed = VehicleCommandRouter.getInstance().execute(
                        new VehicleCommandRouter.AmbientBrightnessCommand(value, zone));
                ok = routed.outcome == VehicleCommandRouter.Outcome.SUCCESS;
            } else if (isAmbientPower) {
                // Zoned interior-ambient on/off. value 0 → off, >0 → on. "both" uses the real
                // global main switch (three-tier chain); a single zone has no dedicated switch, so
                // "off" zeroes that zone and "on" restores its PRE-OFF level, not full — see
                // setAmbientLightEnabledZoned.
                String zone = optionalAmbientZone(req);
                if (zone == null) {
                    response.put("success", false);
                    response.put("error", "ambient zone must be front, rear, or both");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                CommandResult routed = VehicleCommandRouter.getInstance().execute(
                        new VehicleCommandRouter.AmbientPowerCommand(value > 0, zone));
                ok = routed.outcome == VehicleCommandRouter.Outcome.SUCCESS;
            } else if (isBrightness) {
                ok = BydDataCollector.getInstance().setInfotainmentBrightness(value);
            } else if (isClusterBrightness
                    && com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                CommandResult routed = VehicleCommandRouter.getInstance().execute(
                        new VehicleCommandRouter.DriverDisplayBrightnessCommand(value));
                ok = routed.outcome == VehicleCommandRouter.Outcome.SUCCESS;
            } else if (isClusterBrightness) {
                ok = BydDataCollector.getInstance().setDriverDisplayBrightness(value);
            } else if (isHudBrightness) {
                CommandResult routed = VehicleCommandRouter.getInstance().execute(
                        new VehicleCommandRouter.HudBrightnessCommand(value));
                ok = routed.outcome == VehicleCommandRouter.Outcome.SUCCESS;
            } else if (isHudPower) {
                // HUD on/off: value 0 → off, any value > 0 → on. This is the DEDICATED HUD
                // power switch (SET_HUD_SWITCH_SET, 1=on/2=off), NOT brightness — driving
                // brightness to 0 does not turn the HUD off. setHudPower actuates via the
                // app-process VehicleActuatorService. The action sends value=0 / value=100.
                CommandResult routed = VehicleCommandRouter.getInstance().execute(
                        new VehicleCommandRouter.HudPowerCommand(value > 0));
                ok = routed.outcome == VehicleCommandRouter.Outcome.SUCCESS;
            } else if (isScreenPower) {
                // Turn the infotainment (centre) screen fully on/off via the proven
                // backlight path (PowerManager.turnBacklightOn/Off → BYDAutoSettingDevice
                // → shell WAKEUP/SLEEP keyevent). NOT goToSleep — the car's ACC-on
                // keep-awake logic fights a real sleep. value=0 → off, anything >0 → on.
                ok = BydDataCollector.getInstance().setScreenPower(value > 0);
            } else {
                response.put("success", false);
                response.put("error", Messages.get("errors.vehicle_unsupported_target_with_target", target));
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            logger.info("Media: target=" + target + " value=" + value + " ok=" + ok);
            response.put("success", ok);
            response.put("target", target);
            response.put("value", value);
            HttpResponse.sendJson(out, response.toString());
        } catch (Exception e) {
            logger.warn("Media command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Speak text aloud via TextToSpeech. Body: { "text": "...", "channel": "voice" }.
     * Dispatches to the app-process MediaPlaybackService (TTS needs a real Context +
     * Looper the headless daemon lacks). Returns as soon as the request is queued.
     */
    private static void handleSpeak(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            String text = req.optString("text", null);
            String channel = req.optString("channel", "voice");
            if (text == null || text.trim().isEmpty()) {
                response.put("success", false);
                response.put("error", "text is required");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            boolean queue = "queue".equals(req.optString("ifPlaying", ""));
            // Remote speech in the cabin makes voice refuse gated intents for a while.
            boolean ok = com.overdrive.app.byd.AudioPlaybackController.speak(text, channel, queue);
            response.put("success", ok);
            String refused = ok ? null : com.overdrive.app.byd.AudioPlaybackController.refusal();
            if (refused != null) response.put("error", refused);
            HttpResponse.sendJson(out, response.toString());
        } catch (Exception e) {
            logger.warn("speak failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Show an on-screen toast or dialog via the app-process {@code MessageOverlayService}
     * (the daemon has no UI surface, same reason speak/play-video are bridged out). Body:
     * { "kind":"toast"|"dialog", "message":"…", ["title":"…"], ["button":"OK"],
     *   ["duration":"short"|"long"], ["position":"top"|"center"|"bottom"],
     *   ["severity":"info"|"warning"|"alert"], ["timeoutSec":N] }.
     *
     * <p>Acknowledged dispatch: waits (bounded, see {@code MessageOverlayController})
     * for the app process to report whether the message actually reached the screen, and
     * returns {@code success:false} with the real reason when it did not. This used to be
     * fire-and-forget — the {@code am} launch was queued and {@code success:true} returned —
     * so an app-side refusal (overlay permission gate, service not started) was invisible:
     * the 2026-09-23 field log shows nine "Show toast" automation runs, every one logged as
     * dispatched, none seen by the driver. The automation engine reads this body
     * ({@code ApiAction.responseSucceeded}) so the action now fails and logs the reason.
     */
    private static void handleMessage(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            String message = req.optString("message", "");
            String validation =
                    com.overdrive.app.communication.RemoteCommunicationPolicy
                            .validateMessage(message);
            if (validation != null) {
                response.put("success", false);
                response.put("error", validation);
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            String requestedKind =
                    com.overdrive.app.communication.RemoteCommunicationPolicy
                            .normalizeKind(req.optString("kind", "toast"));
            String kind =
                    com.overdrive.app.communication.RemoteCommunicationPolicy
                            .effectiveKind(
                                    requestedKind,
                                    com.overdrive.app.communication
                                            .VehicleCommunicationSafety.isParked());
            String severity =
                    com.overdrive.app.communication.RemoteCommunicationPolicy
                            .normalizeSeverity(req.optString("severity", "info"));
            com.overdrive.app.byd.MessageOverlayController.DisplayResult result;
            if ("dialog".equalsIgnoreCase(kind)) {
                result = com.overdrive.app.byd.MessageOverlayController.showDialogAcknowledged(
                        req.optString("title", ""),
                        message,
                        req.optString("button", "OK"),
                        severity,
                        req.optInt("timeoutSec", 0));
            } else {
                result = com.overdrive.app.byd.MessageOverlayController.showToastAcknowledged(
                        message,
                        req.optString("duration", "short"),
                        req.optString("position", "bottom"),
                        severity);
            }
            response.put("success", result.displayed);
            response.put("renderedKind", kind);
            response.put("downgraded",
                    "dialog".equals(requestedKind) && !"dialog".equals(kind));
            if (!result.displayed) {
                logger.warn("message not displayed (" + kind + "): " + result.reason);
                response.put("error", result.reason);
            } else if (result.isDegraded()) {
                // The styled toast fallback preserved the requested presentation. Keep its
                // cause in the log so a permission/window problem remains visible.
                logger.warn("message displayed via fallback (" + kind + "): " + result.reason);
                response.put("warning", result.reason);
            } else {
                // Acknowledged by the app process after WindowManager.addView succeeded — the
                // one line that proves the message reached the screen (replaces the old
                // fire-and-forget "dispatched" line, which proved nothing).
                logger.info("message displayed (" + kind + ")");
            }
            HttpResponse.sendJson(out, response.toString());
        } catch (Exception e) {
            logger.warn("message failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /** User-visible screenshot folder; the daemon runs as shell and can write shared storage. */
    private static final String SCREENSHOT_DIR = "/storage/sdcard/OverDrive/screenshots";

    /**
     * Reboot the Android IVI only after explicit confirmation, a live parked-state check, and a
     * persistent loop guard. Automation/keymap calls are additionally refused during the first
     * five minutes of a boot, so "on boot -> reboot" cannot cycle forever. The delayed fixed
     * command lets the HTTP success response reach the caller before the daemon disappears.
     */
    private static void handleIviReboot(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty())
                    ? new JSONObject() : new JSONObject(body);
            if (!"REBOOT".equals(req.optString("confirm", ""))) {
                response.put("success", false);
                response.put("error", "confirm must be REBOOT");
            } else {
                synchronized (IVI_REBOOT_LOCK) {
                    String blockReason = DrivingSafetyGuard.getIviRebootBlockReason();
                    if (blockReason != null) {
                        response.put("success", false);
                        response.put("error", Messages.get("vehicle_control.blocked_driving"));
                    } else {
                        boolean automationRequest = HttpServer.isAutomationRequest();
                        long elapsedMs = android.os.SystemClock.elapsedRealtime();
                        String bootId = readIviRebootBootId();
                        JSONObject automationConfig = UnifiedConfigManager.getAutomation();
                        long remainingMs = iviRebootCooldownRemainingMs(
                                automationRequest,
                                automationConfig.optString(IVI_REBOOT_BOOT_ID_KEY, ""),
                                automationConfig.optLong(IVI_REBOOT_ELAPSED_KEY, -1L),
                                bootId,
                                elapsedMs);

                        if (bootId == null || bootId.isEmpty()) {
                            response.put("success", false);
                            response.put("error", Messages.get("errors.vehicle_ivi_reboot_guard_unavailable"));
                        } else if (remainingMs > 0L) {
                            response.put("success", false);
                            response.put("error", Messages.get("errors.vehicle_ivi_reboot_cooldown",
                                    String.valueOf((remainingMs + 999L) / 1000L)));
                        } else if (!persistIviRebootGuard(bootId, elapsedMs)) {
                            response.put("success", false);
                            response.put("error", Messages.get("errors.vehicle_ivi_reboot_guard_persist_failed"));
                        } else if (DrivingSafetyGuard.getIviRebootBlockReason() != null) {
                            // Re-check after persistence at the final actuation boundary.
                            response.put("success", false);
                            response.put("error", Messages.get("vehicle_control.blocked_driving"));
                        } else {
                            restartHeadUnit();
                            response.put("success", true);
                            response.put("message", Messages.get("vehicle_control.ivi_reboot_requested"));
                            logger.info("IVI reboot requested from "
                                    + (automationRequest
                                    ? "automation/key mapping" : "Vehicle Control"));
                        }
                    }
                }
            }
        } catch (Exception e) {
            logger.warn("IVI reboot failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /** Restarts Android in a second. The caller has checked that the car is parked. */
    public static void restartHeadUnit() {
        try {
            new ProcessBuilder("sh", "-c", com.overdrive.app.util.ScratchRoot.remap(
                    "sleep 1; svc power reboot >/dev/null 2>&1 & sleep 2; reboot >/dev/null 2>&1")).start();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * Remaining reboot guard time. elapsedRealtime is monotonic within one boot, avoiding the
     * head unit's unreliable wall clock. A marker from another boot is ignored; autonomous
     * callers are still covered by the unconditional startup guard.
     */
    static long iviRebootCooldownRemainingMs(
            boolean automationRequest,
            String storedBootId,
            long storedElapsedMs,
            String currentBootId,
            long currentElapsedMs) {
        if (currentElapsedMs < 0L) return IVI_REBOOT_GUARD_MS;
        if (automationRequest && currentElapsedMs < IVI_REBOOT_GUARD_MS) {
            return IVI_REBOOT_GUARD_MS - currentElapsedMs;
        }
        if (currentBootId == null || currentBootId.isEmpty()
                || storedBootId == null || storedBootId.isEmpty()
                || !currentBootId.equals(storedBootId)
                || storedElapsedMs < 0L) {
            return 0L;
        }
        if (currentElapsedMs < storedElapsedMs) return IVI_REBOOT_GUARD_MS;
        long ageMs = currentElapsedMs - storedElapsedMs;
        return ageMs < IVI_REBOOT_GUARD_MS
                ? IVI_REBOOT_GUARD_MS - ageMs : 0L;
    }

    private static String readIviRebootBootId() {
        try {
            return new String(
                    Files.readAllBytes(Paths.get(BOOT_ID_PATH)),
                    StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            logger.warn("Could not read IVI reboot boot id: " + e.getMessage());
            return null;
        }
    }

    private static boolean persistIviRebootGuard(String bootId, long elapsedMs) {
        try {
            Map<String, Object> values = new HashMap<>();
            values.put(IVI_REBOOT_BOOT_ID_KEY, bootId);
            values.put(IVI_REBOOT_ELAPSED_KEY, elapsedMs);
            return UnifiedConfigManager.updateValues("automation", values);
        } catch (Throwable t) {
            logger.warn("Could not persist IVI reboot guard: " + t.getMessage());
            return false;
        }
    }

    /**
     * UI navigation + screenshot + move-to-display, run as the UID-2000 daemon via
     * shell. Body: { "target": "home|back|recents|screenshot|move_display",
     *   ["display": 0|1], ["package": "com.x/.Act"] }.
     * Nav is a fire-and-forget shell exec (`input keyevent`, never blocking the request thread
     * on a hung child); screenshot captures in-process via {@link
     * com.overdrive.app.surveillance.DisplayScreenshot}; move uses `am start-activity`.
     */
    private static void handleSystem(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            String target = req.optString("target", "");
            String cmd;
            switch (target) {
                case "home":     cmd = "input keyevent 3"; break;   // KEYCODE_HOME
                case "back":     cmd = "input keyevent 4"; break;   // KEYCODE_BACK
                case "recents":  cmd = "input keyevent 187"; break; // KEYCODE_APP_SWITCH
                case "screenshot": {
                    // Capture via SurfaceControl, NOT `screencap -d <id>`: on API 29 that -d is a
                    // PhysicalDisplayId (the internal panel is used only when -d is OMITTED), so
                    // `-d 0` did not reliably mean "head unit" and the cluster — a VIRTUAL display
                    // with no physical token — could never be captured that way. Both reported
                    // failures. DisplayScreenshot addresses displays by SurfaceFlinger layer stack,
                    // the mechanism the cluster mirror already proves on this device.
                    int display = req.optInt("display", 0);
                    java.io.File shot = new java.io.File(SCREENSHOT_DIR,
                            "shot_d" + display + "_" + android.os.SystemClock.uptimeMillis() + ".png");
                    android.content.Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
                    com.overdrive.app.surveillance.DisplayScreenshot.Result shotResult =
                            (display == 1)
                                    ? com.overdrive.app.surveillance.DisplayScreenshot.captureCluster(ctx, shot)
                                    : com.overdrive.app.surveillance.DisplayScreenshot.captureHeadUnit(ctx, shot);
                    response.put("success", shotResult.ok);
                    response.put("target", target);
                    if (shotResult.ok) {
                        response.put("path", shotResult.path);
                        if (ctx != null) {
                            try {
                                android.media.MediaScannerConnection.scanFile(
                                        ctx,
                                        new String[] { shotResult.path },
                                        new String[] { "image/png" },
                                        null);
                            } catch (Throwable scanError) {
                                logger.debug("screenshot media scan failed: "
                                        + scanError.getMessage());
                            }
                        }
                        logger.info("screenshot: display=" + display + " -> " + shotResult.path);
                    } else {
                        response.put("error", shotResult.error);
                        logger.warn("screenshot: display=" + display + " FAILED — " + shotResult.error);
                    }
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                case "move_display": {
                    // Resolve the launcher component + validate the package inside
                    // AppLauncher / ClusterCast (reuses openApp's trusted resolver), NOT raw shell.
                    String pkg = req.optString("package", "");
                    int display = req.optInt("display", 0);
                    if (display == 1 && !StepUpGate.requireBundle(
                            "screenControl", Messages.get("stepup.show_app_on_cluster"), out)) return;
                    boolean moved;
                    if (display == 1) {
                        // Driver cluster: the fission display doesn't exist until the OEM
                        // projection is opened, and its logical id is assigned live (never
                        // a blind --display 1). Route through ClusterCast, which acquires
                        // the projection, resolves the real fission id, launches fullscreen,
                        // and holds the projection open (gauges restore on stop / ACC-off).
                        moved = com.overdrive.app.camera.dilink5.DiLink5Platform
                                .isSelected()
                                ? com.overdrive.app.launcher.ClusterCast
                                        .startAndAwait(pkg, 60000L)
                                : com.overdrive.app.launcher.ClusterCast.startWhenSettled(pkg);
                    } else {
                        // Head unit: a normal launch. If an app was cast to the cluster,
                        // moving back to the head unit releases that hold so the gauges
                        // are restored (the cluster is no longer showing the cast app).
                        // stop(true): reparent the cast task to display 0 WHILE the fission
                        // display is still live (before releaseSustained closes it), so the
                        // app isn't orphaned on a torn-down display.
                        boolean stopped =
                                com.overdrive.app.launcher.ClusterCast.stop(true);
                        moved = stopped &&
                                com.overdrive.app.launcher.AppLauncher
                                        .launchOnDisplay(pkg, display);
                    }
                    response.put("success", moved);
                    response.put("target", target);
                    if (!moved) response.put("error", "could not move app (bad package or unresolved component)");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                case "cluster_cast_stop": {
                    // Stop casting any app to the driver cluster — releases the projection
                    // hold; the controller restores the gauges when no other consumer
                    // (map / blind-spot) still wants it. Idempotent.
                    // Also drops a cast still queued behind a closing layout.
                    boolean stopped =
                            com.overdrive.app.launcher.ClusterCast.stop();
                    // A cluster layout is taken off too. Its cleanup can outlast this call and
                    // finishes on its own, so only the cast decides the answer.
                    if (com.overdrive.app.launcher.ClusterLayouts.isActive()
                            || com.overdrive.app.launcher.ClusterLayouts.isBusy()) {
                        com.overdrive.app.launcher.ClusterLayouts.stop();
                    }
                    response.put("success", stopped);
                    if (!stopped) {
                        response.put(
                                "error",
                                "cluster projection cleanup incomplete");
                    }
                    response.put("target", target);
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                default:
                    response.put("success", false);
                    response.put("error", "unknown system target: " + target);
                    HttpResponse.sendJson(out, response.toString());
                    return;
            }
            boolean ok = runDetachedShell(cmd);
            response.put("success", ok);
            response.put("target", target);
            HttpResponse.sendJson(out, response.toString());
        } catch (Exception e) {
            logger.warn("system command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /** Run a shell command as the daemon (UID 2000), bounded so a hang can't park us. */
    private static boolean runDetachedShell(String cmd) {
        try {
            Process p = new ProcessBuilder("sh", "-c", com.overdrive.app.util.ScratchRoot.remap(cmd)).redirectErrorStream(true).start();
            // Bound the wait; screencap on a big panel can take ~1s, nav is instant.
            boolean done = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); return false; }
            return p.exitValue() == 0;
        } catch (Exception e) {
            logger.warn("runDetachedShell failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * Same shell as {@link #runDetachedShell}, but returns stdout+stderr (capped at
     * {@code capBytes}, drained past the cap so the child never blocks on a full pipe), or null
     * on failure or timeout. Used for {@code dumpsys media_session}.
     */
    public static String runShellCapture(String cmd, long timeoutMs, int capBytes) {
        Process p = null;
        try {
            p = new ProcessBuilder("sh", "-c", com.overdrive.app.util.ScratchRoot.remap(cmd))
                    .redirectErrorStream(true).start();
            final java.io.InputStream in = p.getInputStream();
            final java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                byte[] buf = new byte[4096];
                try {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        synchronized (captured) {
                            int room = capBytes - captured.size();
                            if (room > 0) captured.write(buf, 0, Math.min(n, room));
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "VehicleShellCapture");
            reader.setDaemon(true);
            reader.start();
            boolean done = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!done) p.destroyForcibly();
            reader.join(300);
            if (!done) return null;
            synchronized (captured) {
                return new String(captured.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            logger.warn("runShellCapture failed: " + e.getMessage());
            return null;
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // Audio library dir (mirror of AudioApiHandler.AUDIO_DIR) — where uploaded
    // sounds picked by the "Play Audio" action live. A "name" payload resolves here.
    private static final String AUDIO_LIBRARY_DIR = com.overdrive.app.util.ScratchRoot.path(".overdrive/audio");

    /**
     * Play an uploaded sound (by library {@code name}) or an explicit {@code path} on
     * a chosen channel via the daemon MediaPlayer. Body:
     * { "name": "alert.mp3", "channel": "media" }  — library file (the normal path,
     * chosen by the AudioType picker), or
     * { "path": "/storage/emulated/0/Music/x.mp3", "channel": "media" } — explicit
     * path (advanced). Channel defaults to "media". The controller validates the file
     * (exists, readable, under an allowed media root) and plays asynchronously, so
     * this returns as soon as playback is queued.
     */
    /** Any caller off the car screen, or an agent's automation run: remote cabin audio needs the lock's approval. */
    static boolean isRemoteCaller() {
        if (AutomationApiHandler.onAgentRun()) return true;
        HttpServer.CallerFacts f = HttpServer.callerFacts();
        return f != null && !StepUpGate.fromCarScreen(f);
    }

    private static void handlePlayAudio(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            // "display": "screen" shows an MP4's picture fullscreen via the app-process
            // VideoPlaybackActivity (a TextureView-backed player). Its MediaPlayer must keep
            // the default Media attributes or this DiLink build can play audio with no video
            // frames, so screen playback deliberately ignores any supplied channel and uses
            // Media. Anything else (default) is audio-only and honours its chosen channel.
            boolean onScreen = "screen".equalsIgnoreCase(req.optString("display", "speakers"));
            if (onScreen && DrivingSafetyGuard.isActionBlocked(
                    DrivingSafetyGuard.GUARD_SCREEN_MEDIA)) {
                response.put("success", false);
                response.put("outcome", "blocked_driving");
                response.put("error", Messages.get("vehicle_control.blocked_driving"));
                HttpResponse.sendJson(out, 409, response.toString());
                return;
            }
            String channel = onScreen ? "media" : req.optString("channel", "media");
            boolean loop = req.optBoolean("loop", false);
            // "queue" waits for the current sound; screen video is not part of the audio queue.
            boolean queue = !onScreen && "queue".equals(req.optString("ifPlaying", ""));
            // Prefer a library "name"; fall back to an explicit "path".
            String name = req.optString("name", null);
            String path = req.optString("path", null);
            String resolved = null;
            if (name != null && !name.trim().isEmpty()) {
                // Resolve the library name to its path. Guard against traversal by
                // taking only the basename before joining to the library dir.
                String base = new java.io.File(name.trim()).getName();
                resolved = new java.io.File(AUDIO_LIBRARY_DIR, base).getAbsolutePath();
            } else if (path != null && !path.trim().isEmpty()) {
                resolved = path.trim();
            }
            if (resolved == null) {
                response.put("success", false);
                response.put("error", "name or path is required");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            // Verify the file exists before dispatching. AudioPlaybackController
            // is fire-and-forget (it shells `am` and returns true unconditionally,
            // because the daemon UID can't stat the app's view), so an automation
            // still referencing a sound the user has DELETED reported success while
            // nothing played. Same for an automation saved with no sound picked,
            // whose "${name}" placeholder resolves to a literal filename. Report
            // the real reason so a broken automation is diagnosable from the UI.
            java.io.File resolvedFile = new java.io.File(resolved);
            if (!resolvedFile.isFile() || resolvedFile.length() == 0) {
                response.put("success", false);
                response.put("error", Messages.get("errors.vehicle_play_audio_not_found_with_path", resolved));
                response.put("path", resolved);
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            boolean ok = onScreen
                    ? com.overdrive.app.byd.AudioPlaybackController.playVideoOnScreen(resolved, loop)
                    : com.overdrive.app.byd.AudioPlaybackController.play(resolved, channel, loop, queue);
            response.put("success", ok);
            response.put("path", resolved);
            response.put("channel", channel);
            if (!ok) {
                String refused = com.overdrive.app.byd.AudioPlaybackController.refusal();
                response.put("error", refused != null ? refused : Messages.get("errors.vehicle_play_audio_failed"));
            }
            HttpResponse.sendJson(out, response.toString());
        } catch (Exception e) {
            logger.warn("play-audio failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Map a channel name to its Android {@code AudioManager.STREAM_*} type. Channel→
     * stream mapping per the OEM firmware's per-channel volume setters (media =
     * STREAM_MUSIC(3), navigation ≈ STREAM_NAVI(14), voice(16/17), phone =
     * STREAM_VOICE_CALL(0)). We use only the stable public STREAM constants so
     * behaviour is deterministic across SDK levels; the OEM-extended navi/voice
     * streams are approximated by the closest public stream (navigation→
     * STREAM_MUSIC-adjacent is unreliable, so navigation maps to the public
     * STREAM_NOTIFICATION-independent choice below is avoided — see mapping). Unknown
     * channel → STREAM_MUSIC.
     */
    private static int streamForChannel(String channel) {
        if (channel == null) return android.media.AudioManager.STREAM_MUSIC;
        switch (channel.trim().toLowerCase()) {
            case "phone":
            case "call":        return android.media.AudioManager.STREAM_VOICE_CALL;
            case "system":      return android.media.AudioManager.STREAM_SYSTEM;
            case "alarm":       return android.media.AudioManager.STREAM_ALARM;
            case "ring":        return android.media.AudioManager.STREAM_RING;
            case "navigation":  return 14; // STREAM_NAVI — OEM nav-guidance stream (the OEM app setBroadcastVolume uses 14)
            case "voice":       return 16; // OEM voice stream (the OEM app setVoiceVolume uses 16)
                // These OEM-extended stream ints ARE settable via setStreamVolume on this HU
                // family (the OEM app does exactly this), so the "navigation volume" / "voice
                // volume" controls now move the SAME stream playback uses (MediaPlaybackService
                // .streamForChannel), keeping the slider and the played audio consistent.
            case "media":
            default:            return android.media.AudioManager.STREAM_MUSIC;
        }
    }

    /**
     * Set the given audio channel's volume to an ABSOLUTE step index via AudioManager
     * on the daemon's app context — the same 0..max scale as the car's own volume
     * button (media max is 40 on this head unit). The index is clamped to the stream's
     * real max so a too-high value pins to max rather than failing. Returns false when
     * no context / AudioManager is available.
     */
    private static boolean setChannelVolumeIndex(String channel, int index) {
        // DiLink 5 fixes the Android streams; the car's volume groups are the real levels.
        int[] group = MediaDuckControl.channelLevel(channel);
        if (group != null) {
            int applied = MediaDuckControl.setChannelLevel(channel, index);
            logger.info("setChannelVolumeIndex: channel=" + channel + " index=" + applied
                    + "/" + group[2]);
            return applied >= 0;
        }
        try {
            android.content.Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (ctx == null) {
                logger.warn("setChannelVolumeIndex: no context available");
                return false;
            }
            android.media.AudioManager am = (android.media.AudioManager)
                    ctx.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) {
                logger.warn("setChannelVolumeIndex: AudioManager unavailable");
                return false;
            }
            int stream = streamForChannel(channel);
            int max = am.getStreamMaxVolume(stream);
            if (max <= 0) return false;
            int clamped = Math.max(0, Math.min(max, index));
            am.setStreamVolume(stream, clamped, 0);
            // OEM parameter write for the MEDIA channel. On some BYD trims a plain
            // setStreamVolume updates the Android stream index WITHOUT moving the
            // amplifier — the head unit's real knob is the "volume_music" AudioManager
            // parameter. The OEM firmware writes setStreamVolume LAST, behind this
            // parameter, which is strong evidence it's the authoritative path. We issue
            // both (belt-and-suspenders): setStreamVolume above for trims where it works,
            // and the volume_music parameter here for trims where it's the real lever.
            // "8" is the OEM's media stream id; the three forms match the firmware's own
            // variants. Best-effort — parameter writes never throw fatally.
            if (stream == android.media.AudioManager.STREAM_MUSIC) {
                setMediaVolumeParameter(am, clamped);
            }
            logger.info("setChannelVolumeIndex: channel=" + channel + " index=" + clamped + "/" + max);
            return true;
        } catch (Exception e) {
            logger.warn("setChannelVolumeIndex failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * Write the OEM "volume_music" AudioManager parameter for the media stream — the
     * lever the head-unit firmware itself uses for media volume (mirrors the OEM
     * firmware's setMediaVolumeViaParameters, which tries these three forms). The "8"
     * is the OEM media stream id. Best-effort: setParameters is a fire-and-forget OEM
     * hook that may be a no-op on trims that don't recognise it, so failures are
     * swallowed — the setStreamVolume write already ran as the standard-Android path.
     */
    private static void setMediaVolumeParameter(android.media.AudioManager am, int level) {
        String[] forms = {
                "volume_music=" + level,
                "volume_music=8," + level,
                "volume_music=" + level + ",8",
        };
        for (String form : forms) {
            try { am.setParameters(form); } catch (Throwable ignored) { /* OEM hook may reject */ }
        }
    }

    /**
     * Step the given channel's volume by one index (dir &gt; 0 up, &lt; 0 down) via a
     * read-modify-write on {@link #setChannelVolumeIndex} (so the OEM volume_music
     * parameter write happens for media too). Absolute setStreamVolume rather than
     * adjustStreamVolume so the same authoritative path as the absolute action is used.
     */
    private static boolean stepChannelVolume(String channel, int dir) {
        int[] level = MediaDuckControl.channelLevel(channel);
        if (level != null) {
            return setChannelVolumeIndex(channel, level[0] + (dir >= 0 ? 1 : -1));
        }
        try {
            android.content.Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (ctx == null) return false;
            android.media.AudioManager am = (android.media.AudioManager)
                    ctx.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) return false;
            int stream = streamForChannel(channel);
            int cur = am.getStreamVolume(stream);
            int next = cur + (dir >= 0 ? 1 : -1);
            return setChannelVolumeIndex(channel, next); // clamps to [0,max] itself
        } catch (Exception e) {
            logger.warn("stepChannelVolume failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * Dispatch a media transport key by INJECTING it at the input layer via
     * {@code input keyevent <code>} run as the UID-2000 daemon shell — the same privileged
     * injection the keymap replay ({@code KeymapApiHandler}/{@code KeyMapDispatcher}) and
     * {@code handleSystem} (HOME/BACK/APP_SWITCH) already use successfully.
     *
     * <p>The previous {@link android.media.AudioManager#dispatchMediaKeyEvent} path failed
     * for the real sources (Android Auto / Bluetooth / DAB radio): dispatched from the
     * daemon's synthetic, non-foreground app context it is not delivered to the media
     * session that owns audio focus. A system-level {@code input keyevent} injection is
     * routed by the OS to the focused/audio-focus owner regardless of our caller identity.
     *
     * <p>Uses explicit PLAY(126)/PAUSE(127) rather than the PLAY_PAUSE toggle for the
     * play/pause action's underlying media codes only where a fixed intent is known; the
     * "play_pause" action keeps the toggle keycode (85) since it is an explicit toggle
     * request. Codes match the OEM vehicle-control app (mediaNext=87, mediaPrevious=88). Returns false on
     * unknown key. Package-visible for {@link MediaSessionControl}'s last-resort delivery.
     */
    static boolean dispatchMediaKey(String key) {
        int code;
        switch (key == null ? "" : key.trim().toLowerCase()) {
            // audiosrc: the next audio source that can play (core's one audio-source model, as the Music card's picker)
            case "source_next": return nextAudioSource();
            case "play_pause":
            case "toggle":     code = android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE; break; // 85
            case "play":       code = android.view.KeyEvent.KEYCODE_MEDIA_PLAY; break;        // 126
            case "pause":      code = android.view.KeyEvent.KEYCODE_MEDIA_PAUSE; break;       // 127
            case "next":       code = android.view.KeyEvent.KEYCODE_MEDIA_NEXT; break;        // 87
            case "previous":
            case "prev":       code = android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS; break;    // 88
            default:           return false;
        }
        // input keyevent injects a complete DOWN+UP press at the input layer; no context /
        // AudioManager needed. runDetachedShell bounds the wait so a hung `input` can't park us.
        boolean ok = runDetachedShell("input keyevent " + code);
        logger.info("dispatchMediaKey: " + key + " (code=" + code + ") injected ok=" + ok);
        return ok;
    }

    /**
     * audiosrc: plays the next audio source after the current one that can play now and that core starts by itself
     * (BYD's own sources, a player with a session), as the Music card's picker would. Waits only for the switch to go
     * out, never for it to read back (the hub confirms it on its own).
     */
    static boolean nextAudioSource() {
        java.util.concurrent.CountDownLatch first = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean(false);
        com.overdrive.app.audio.source.AudioSourceHub.get().next((phase, reason) -> {
            if (first.getCount() == 0) return;
            started.set(phase != com.overdrive.rails.CommandResult.PHASE_REVERTED);
            first.countDown();
        });
        try {
            first.await(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        logger.info("dispatchMediaKey: source_next " + (started.get() ? "switching" : "nothing else to play"));
        return started.get();
    }

    /**
     * Charging schedule — cloud-first with a local SDK fallback. Wraps BYD's
     * saveOrUpdate (window + repeat)
     * and changeChargeStatue (master switch). Payload mirrors pyBYD:
     * <pre>
     *   { startChargeTime: "HH:MM",
     *     endChargeTime:   "HH:MM" | "full",
     *     chargeWay:       "s" | "e" | "0,1,2,3,4",
     *     enabled:         boolean }
     * </pre>
     * If only {@code enabled} is provided, the master toggle runs alone.
     */
    private static void handleChargingSchedule(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            boolean hasStart = req.has("startChargeTime");
            boolean hasEnd = req.has("endChargeTime");
            boolean hasWay = req.has("chargeWay");
            boolean hasEnabled = req.has("enabled");
            boolean scheduleFields = hasStart || hasEnd || hasWay;
            if (!scheduleFields && !hasEnabled) {
                response.put("success", false);
                response.put("error", Messages.get("errors.vehicle_unknown_action_with_action", "charging-schedule"));
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            if (scheduleFields && !(hasStart && hasEnd && hasWay)) {
                response.put("success", false);
                response.put("error", "startChargeTime, endChargeTime, and chargeWay must be provided together");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            Boolean requestedEnabled = hasEnabled ? jsonBoolean(req, "enabled") : Boolean.TRUE;
            if (requestedEnabled == null) {
                response.put("success", false);
                response.put("error", "enabled must be boolean");
                HttpResponse.sendJson(out, response.toString());
                return;
            }

            // Toggle-only request — just hit changeChargeStatue.
            if (!scheduleFields) {
                boolean enabled = requestedEnabled.booleanValue();
                CommandResult r = VehicleCommandRouter.getInstance()
                        .execute(new VehicleCommandRouter.SmartChargingToggleCommand(enabled));
                logger.info("ChargingSchedule: toggle enabled=" + enabled + " " + r.outcome);
                JSONObject resp = routedResponse(r, "smart-charging-toggle");
                if (r.outcome == VehicleCommandRouter.Outcome.SUCCESS) {
                    resp.put("enabled", enabled);
                } else {
                    resp.put("requestedEnabled", enabled);
                }
                HttpResponse.sendJson(out, resp.toString());
                return;
            }

            // Full save — saveOrUpdate carries its own status, no pre-toggle needed.
            String start = jsonString(req, "startChargeTime");
            String end = jsonString(req, "endChargeTime");
            String way = jsonString(req, "chargeWay");
            if (!isValidChargingTime(start, false)) {
                response.put("success", false);
                response.put("error", "startChargeTime must be an exact HH:mm time");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            if (!isValidChargingTime(end, true)) {
                response.put("success", false);
                response.put("error", "endChargeTime must be an exact HH:mm time or full");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            if (!isValidChargeWay(way)) {
                response.put("success", false);
                response.put("error", "chargeWay must be s, e, or a unique comma-separated weekday set (0-6)");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            boolean enabled = requestedEnabled.booleanValue();
            CommandResult r = VehicleCommandRouter.getInstance()
                    .execute(new VehicleCommandRouter.ChargeScheduleCommand(start, end, way, enabled));
            logger.info("ChargingSchedule: save start=" + start + " end=" + end
                    + " way=" + way + " enabled=" + enabled + " " + r.outcome);
            JSONObject resp = routedResponse(r, "charge-schedule");
            if (r.outcome == VehicleCommandRouter.Outcome.SUCCESS) {
                resp.put("startChargeTime", start);
                resp.put("endChargeTime", end);
                resp.put("chargeWay", way);
                resp.put("enabled", enabled);
            } else {
                resp.put("requestedStartChargeTime", start);
                resp.put("requestedEndChargeTime", end);
                resp.put("requestedChargeWay", way);
                resp.put("requestedEnabled", enabled);
            }
            HttpResponse.sendJson(out, resp.toString());
        } catch (Exception e) {
            logger.warn("ChargingSchedule command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /** Start charging immediately through BYD cloud's confirmed status="1" flow. */
    private static void handleStartCharging(OutputStream out) throws Exception {
        CommandResult result = VehicleCommandRouter.getInstance()
                .execute(new VehicleCommandRouter.StartChargingNowCommand());
        logger.info("StartCharging: routed result=" + result.outcome + " path=" + result.path);
        HttpResponse.sendJson(out, routedResponse(result, "start-charging").toString());
    }

    /**
     * Charging-schedule state. homePage's smartChargeDto/smartJourneyDto are
     * authoritative when available. The persisted cache is only a last-known
     * fallback for a temporarily unavailable cloud connection.
     */
    private static void handleGetChargingSchedule(OutputStream out) throws Exception {
        JSONObject resp = new JSONObject();
        try {
            BydCloudConfig cfg = BydCloudConfig.fromUnifiedConfig();
            if (!cfg.isConfigured() || cfg.vin == null || cfg.vin.isEmpty()) {
                resp.put("success", true);
                resp.put("supported", false);
                resp.put("reason", "cloud_not_configured");
                HttpResponse.sendJson(out, resp.toString());
                return;
            }
            com.overdrive.app.byd.cloud.BydCloudClient client =
                    com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance().getSharedClient();
            if (client == null) {
                resp.put("success", true);
                resp.put("supported", false);
                resp.put("reason", "cloud_client_unavailable");
                HttpResponse.sendJson(out, resp.toString());
                return;
            }
            boolean cloudRead = false;
            try {
                JSONObject homePage = client.fetchSmartChargingStatus(cfg.vin);
                com.overdrive.app.byd.cloud.SmartChargeCache.updateFromCloud(cfg.vin, homePage);
                cloudRead = true;
            } catch (com.overdrive.app.byd.cloud.BydCloudClient.SmartChargeNotSupportedException e) {
                resp.put("success", true);
                resp.put("supported", false);
                resp.put("reason", "smart_charge_unsupported");
                HttpResponse.sendJson(out, resp.toString());
                return;
            } catch (Exception e) {
                logger.info("ChargingSchedule homePage unavailable; using cache: " + e.getMessage());
            }
            JSONObject cached = com.overdrive.app.byd.cloud.SmartChargeCache.getSnapshot(cfg.vin);
            Boolean enabled = cached.has("enabled") && !cached.isNull("enabled")
                    ? Boolean.valueOf(cached.optBoolean("enabled")) : null;
            String start = cached.optString("startChargeTime", null);
            String end = cached.optString("endChargeTime", null);
            String way = cached.optString("chargeWay", null);
            resp.put("success", true);
            resp.put("supported", true);
            resp.put("source", cloudRead ? "cloud" : "cache");
            if (enabled == null) resp.put("enabled", JSONObject.NULL);
            else resp.put("enabled", enabled.booleanValue());
            resp.put("startChargeTime", start == null ? JSONObject.NULL : start);
            resp.put("endChargeTime", end == null ? JSONObject.NULL : end);
            resp.put("chargeWay", way == null ? JSONObject.NULL : way);
            JSONObject journey = cached.optJSONObject("smartJourneyDto");
            if (journey != null) resp.put("smartJourneyDto", journey);
            logger.info("ChargingSchedule GET source=" + (cloudRead ? "cloud" : "cache")
                    + " enabled=" + enabled + " start=" + start + " end=" + end + " way=" + way);
        } catch (Exception e) {
            logger.warn("ChargingSchedule read failed: " + e.getMessage());
            resp.put("success", false);
            resp.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, resp.toString());
    }

    /**
     * BEV charge cap — SDK_ONLY via BYDAutoChargingDevice
     * setChargeStopCapacityState + setChargeStopSwitchState. The Seal HAL
     * historically reports getChargeStopSupportConfig=0; the collector probes
     * via write-then-read-back on every successful POST and the GET
     * returns supported=false on no-op trims so the UI can hide the section.
     *
     * <p>Body: {@code { percent?: 50..100, enabled?: bool }}.
     * When both are present the verified capacity write runs first, then the
     * master switch is changed only if that write succeeded.
     */
    private static void handleChargeCap(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
            boolean hasPercent = req.has("percent");
            boolean hasEnabled = req.has("enabled");
            if (!hasPercent && !hasEnabled) {
                response.put("success", false);
                response.put("error", Messages.get("errors.vehicle_unknown_action_with_action", "charge-cap"));
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            Boolean requestedEnabled = hasEnabled ? jsonBoolean(req, "enabled") : null;
            if (hasEnabled && requestedEnabled == null) {
                response.put("success", false);
                response.put("error", "enabled must be boolean");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            Integer requestedPercent = hasPercent ? jsonInteger(req, "percent") : null;
            if (hasPercent && (requestedPercent == null
                    || requestedPercent.intValue() < 50 || requestedPercent.intValue() > 100)) {
                response.put("success", false);
                response.put("error", "percent must be an integer from 50 to 100");
                HttpResponse.sendJson(out, response.toString());
                return;
            }

            CommandResult last = null;
            String action = null;
            BydDataCollector.ChargeCapUpdateResult combinedResult = null;

            // A genuine charge-stop backend must be capacity-verified before
            // its master switch is used. A dual-field request owns one
            // collector transaction, preventing another API or MQTT update
            // from interleaving its capacity or switch write between these legs.
            if (hasEnabled && hasPercent) {
                int percent = requestedPercent.intValue();
                boolean enabled = requestedEnabled.booleanValue();
                long startedAt = System.currentTimeMillis();
                combinedResult = BydDataCollector.getInstance()
                        .setChargeCapPercentAndEnabledWithResult(percent, enabled);
                long elapsed = System.currentTimeMillis() - startedAt;
                last = combinedResult.fullyApplied
                        ? CommandResult.success(VehicleCommandRouter.Path.SDK,
                                Messages.get("vehicle_control.local_sent"), elapsed)
                        : CommandResult.failed(VehicleCommandRouter.Path.SDK,
                                Messages.get("vehicle_control.not_supported"), elapsed, null);
                logger.info("ChargeCap: combined percent=" + percent + " enabled=" + enabled
                        + " " + last.outcome);
                action = "charge-cap-toggle";
            }

            if (hasEnabled && !hasPercent) {
                boolean enabled = requestedEnabled.booleanValue();
                CommandResult r = VehicleCommandRouter.getInstance()
                        .execute(new VehicleCommandRouter.ChargeCapToggleCommand(enabled));
                logger.info("ChargeCap: toggle enabled=" + enabled + " " + r.outcome);
                last = r;
                action = "charge-cap-toggle";
            }

            if (hasPercent && !hasEnabled) {
                int percent = requestedPercent.intValue();
                CommandResult r = VehicleCommandRouter.getInstance()
                        .execute(new VehicleCommandRouter.ChargeCapPercentCommand(percent));
                logger.info("ChargeCap: percent=" + percent + " " + r.outcome);
                last = r;
                action = "charge-cap-percent";
                if (r.outcome != VehicleCommandRouter.Outcome.SUCCESS) {
                    JSONObject resp = routedResponse(r, action);
                    Boolean supported = BydDataCollector.getInstance().isChargeCapSupported();
                    if (supported != null) resp.put("supported", supported.booleanValue());
                    appendChargeCapConstraints(resp, BydDataCollector.getInstance());
                    HttpResponse.sendJson(out, resp.toString());
                    return;
                }
            }

            JSONObject resp = routedResponse(last, action);
            if (hasPercent) {
                // Report a direct charge-stop register read, not the request
                // body or a PHEV SOC-hold value. A combined request exposes
                // the sample read while it still held the transaction lock.
                int effective = combinedResult != null ? combinedResult.capacityPercent
                        : BydDataCollector.getInstance().getChargeCapPercent();
                resp.put("percent", (effective >= 50 && effective <= 100) ? effective : JSONObject.NULL);
            }
            if (hasEnabled) {
                int effectiveEnabled = combinedResult != null ? combinedResult.enabledState
                        : BydDataCollector.getInstance().getChargeCapEnabled();
                resp.put("enabled", effectiveEnabled == 1 ? true
                        : effectiveEnabled == 0 ? false : JSONObject.NULL);
            }
            if (combinedResult != null && !combinedResult.fullyApplied) {
                resp.put("partialApplied", combinedResult.partiallyApplied(
                        requestedPercent.intValue(), requestedEnabled.booleanValue()));
            }
            // Surface the probe result so the UI can hide on the next paint.
            Boolean supported = BydDataCollector.getInstance().isChargeCapSupported();
            if (supported != null) resp.put("supported", supported.booleanValue());
            appendChargeCapConstraints(resp, BydDataCollector.getInstance());
            HttpResponse.sendJson(out, resp.toString());
        } catch (Exception e) {
            logger.warn("ChargeCap command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * BEV charge cap state — SDK reads. Returns last-known target percent and
     * on/off, plus a {@code supported} flag derived from the write-read-back
     * probe (null until the user has saved at least once).
     */
    private static void handleGetChargeCap(OutputStream out) throws Exception {
        JSONObject resp = new JSONObject();
        try {
            BydDataCollector collector = BydDataCollector.getInstance();
            int percent = collector.getChargeCapPercent();
            int enabled = collector.getChargeCapEnabled();
            Boolean supported = collector.isChargeCapSupported();
            resp.put("success", true);
            // A valid generic charge-stop limit is 50..100 %. Anything
            // outside that window is a HAL sentinel (the Seal getter returns
            // 0xFFFF=65535) — surface null so the UI shows "--", not "65535%".
            // Getter values are hints until a capacity write has proved that
            // this trim applies them. Do not publish a plausible no-op trim
            // value as vehicle state before that probe succeeds.
            boolean verified = Boolean.TRUE.equals(supported);
            resp.put("percent", verified && percent >= 50 && percent <= 100
                    ? percent : JSONObject.NULL);
            if (verified && enabled == 0) resp.put("enabled", false);
            else if (verified && enabled == 1) resp.put("enabled", true);
            else resp.put("enabled", JSONObject.NULL);
            // Tri-state: null = not yet probed (show optimistically),
            //           true/false = probe result from last write.
            if (supported == null) resp.put("supported", JSONObject.NULL);
            else resp.put("supported", supported.booleanValue());
            appendChargeCapConstraints(resp, collector);
            logger.info("ChargeCap GET → percent=" + percent + " enabled=" + enabled
                    + " supported=" + supported);
        } catch (Exception e) {
            logger.warn("ChargeCap read failed: " + e.getMessage());
            resp.put("success", false);
            resp.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, resp.toString());
    }

    /** Attach only verified SDK constraints so the UI never advertises an unproven range. */
    private static void appendChargeCapConstraints(JSONObject response, BydDataCollector collector)
            throws Exception {
        int min = collector.getChargeCapMinimumPercent();
        int max = collector.getChargeCapMaximumPercent();
        if (min >= 50 && max >= min && max <= 100) {
            response.put("minimumPercent", min);
            response.put("maximumPercent", max);
        }
        String kind = collector.getChargeCapControlKind();
        if (kind != null && !"unknown".equals(kind)) response.put("controlKind", kind);
    }

    private static void handleGetAcChargeCurrentLimit(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        try {
            BydDataCollector collector = BydDataCollector.getInstance();
            BydDataCollector.AcChargingCurrentLimitStatus status =
                    collector.getAcChargingCurrentLimitStatus();
            int state = status.state;
            response.put("success", true);
            response.put("supported", status.supported != null
                    ? status.supported.booleanValue() : JSONObject.NULL);
            response.put("available", status.available);
            response.put("configState", status.configState);
            response.put("state", state >= BydDataCollector.AC_CHARGE_CURRENT_6A
                    && state <= BydDataCollector.AC_CHARGE_CURRENT_MAX
                    ? state : JSONObject.NULL);
            String label = BydDataCollector.acChargingCurrentLimitLabel(state);
            response.put("label", label != null ? label : JSONObject.NULL);
        } catch (Exception e) {
            logger.warn("AC charge current limit read failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    private static void handleAcChargeCurrentLimit(
            OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject request = body == null || body.isEmpty()
                    ? new JSONObject() : new JSONObject(body);
            Integer state = jsonInteger(request, "state");
            if (state == null
                    || state.intValue() < BydDataCollector.AC_CHARGE_CURRENT_6A
                    || state.intValue() > BydDataCollector.AC_CHARGE_CURRENT_MAX) {
                response.put("success", false);
                response.put("error", "state must be an integer from 1 to 5");
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            BydDataCollector collector = BydDataCollector.getInstance();
            BydDataCollector.AcChargingCurrentLimitStatus status =
                    collector.getAcChargingCurrentLimitStatus();
            if (status.supported == null || !status.available) {
                response.put("success", false);
                response.put("supported", status.supported != null
                        ? status.supported.booleanValue() : JSONObject.NULL);
                response.put("available", false);
                response.put("configState", status.configState);
                response.put("error", Messages.get("errors.vehicle_data_unavailable"));
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            if (!status.supported.booleanValue()) {
                response.put("success", false);
                response.put("supported", false);
                response.put("available", true);
                response.put("configState", status.configState);
                response.put("error", Messages.get("vehicle_control.not_supported"));
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            CommandResult result = VehicleCommandRouter.getInstance().execute(
                    new VehicleCommandRouter.AcChargeCurrentLimitCommand(state.intValue()));
            JSONObject routed = routedResponse(result, "ac-charge-current-limit");
            int readBack = collector.getAcChargingCurrentLimitState();
            boolean readBackAvailable = readBack >= BydDataCollector.AC_CHARGE_CURRENT_6A
                    && readBack <= BydDataCollector.AC_CHARGE_CURRENT_MAX;
            boolean commandSucceeded = result.outcome == VehicleCommandRouter.Outcome.SUCCESS;
            boolean confirmed = readBack == state.intValue()
                    || (commandSucceeded && !readBackAvailable);
            // The final HAL state is the automation/manual command contract. This also handles a
            // delayed app-process retry: it may apply after the daemon-side route timed out, or a
            // newer command may supersede this one before the response is serialized.
            routed.put("success", confirmed);
            routed.put("commandSuccess", confirmed);
            routed.put("outcome", confirmed ? "success" : "failed");
            if (confirmed) {
                if (readBack == state.intValue()) {
                    routed.put("path", "sdk");
                }
                if (routed.optString("message", "").isEmpty()) {
                    routed.put("message", Messages.get("vehicle_control.local_sent"));
                }
                routed.remove("error");
            } else {
                String error = Messages.get("vehicle_control.local_failed");
                routed.put("message", error);
                routed.put("error", error);
            }
            int effectiveState = readBackAvailable ? readBack : state.intValue();
            routed.put("supported", true);
            routed.put("available", readBackAvailable || confirmed);
            routed.put("state", (readBackAvailable || confirmed) ? effectiveState : JSONObject.NULL);
            String label = BydDataCollector.acChargingCurrentLimitLabel(effectiveState);
            routed.put("label", (readBackAvailable || confirmed) && label != null ? label : JSONObject.NULL);
            HttpResponse.sendJson(out, routed.toString());
        } catch (Exception e) {
            logger.warn("AC charge current limit command failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", e.getMessage());
            HttpResponse.sendJson(out, response.toString());
        }
    }

    // ==================== LOG HELPERS ====================

    private static String areaName(int area) {
        switch (area) {
            case 0: return "all";
            case 1: return "LF";
            case 2: return "RF";
            case 3: return "LR";
            case 4: return "RR";
            case 5: return "Sunroof";
            case 6: return "Sunshade";
            default: return "?(" + area + ")";
        }
    }

    private static String windowCmdName(int cmd) {
        switch (cmd) {
            case 1: return "open";
            case 2: return "close";
            case 3: return "stop";
            default: return "?(" + cmd + ")";
        }
    }

    /** Strict JSON boolean: missing, string, number, and null are all rejected. */
    private static Boolean jsonBoolean(JSONObject request, String key) {
        if (request == null || !request.has(key) || request.isNull(key)) return null;
        Object value = request.opt(key);
        return value instanceof Boolean ? (Boolean) value : null;
    }

    /** Strict JSON string: missing, non-string, and null are all rejected. */
    private static String jsonString(JSONObject request, String key) {
        if (request == null || !request.has(key) || request.isNull(key)) return null;
        Object value = request.opt(key);
        return value instanceof String ? (String) value : null;
    }

    /** Strict finite JSON number: no strings, nulls, NaN, or infinities. */
    private static Double jsonNumber(JSONObject request, String key) {
        if (request == null || !request.has(key) || request.isNull(key)) return null;
        Object value = request.opt(key);
        if (!(value instanceof Number)) return null;
        double raw = ((Number) value).doubleValue();
        return Double.isNaN(raw) || Double.isInfinite(raw) ? null : Double.valueOf(raw);
    }

    /** Strict JSON integer: numeric JSON only, with no coercion or fractional values. */
    private static Integer jsonInteger(JSONObject request, String key) {
        if (request == null || !request.has(key) || request.isNull(key)) return null;
        Object value = request.opt(key);
        if (!(value instanceof Number)) return null;
        double raw = ((Number) value).doubleValue();
        if (Double.isNaN(raw) || Double.isInfinite(raw)
                || raw != Math.rint(raw)
                || raw < Integer.MIN_VALUE || raw > Integer.MAX_VALUE) {
            return null;
        }
        return Integer.valueOf((int) raw);
    }

    /**
     * Strict JSON long: integral JSON values or canonical decimal strings only.
     *
     * <p>Automation form fields are strings, and a 64-bit BOOKINGAIR id cannot safely pass
     * through a browser JSON number. Accepting a digits-only string preserves every bit without
     * permitting coercion, fractions, exponent notation, whitespace, or a JavaScript double.
     */
    private static Long jsonLong(JSONObject request, String key) {
        if (request == null || !request.has(key) || request.isNull(key)) return null;
        Object value = request.opt(key);
        if (value instanceof String) {
            String decimal = (String) value;
            if (!decimal.matches("-?(0|[1-9][0-9]*)")) return null;
            try {
                return Long.valueOf(decimal);
            } catch (NumberFormatException invalid) {
                return null;
            }
        }
        if (!(value instanceof Number)) return null;
        // JSONObject parses integer JSON literals as integral Number types. Preserve those values
        // directly: booking ids are 64-bit and routing them through double would round their low
        // bits before a create/update/delete request ever reaches BYD.
        if (value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long) {
            return Long.valueOf(((Number) value).longValue());
        }
        double raw = ((Number) value).doubleValue();
        if (Double.isNaN(raw) || Double.isInfinite(raw) || raw != Math.rint(raw)
                || raw < Long.MIN_VALUE || raw > Long.MAX_VALUE
                // A JSON floating point value above 2^53 cannot represent every integer exactly.
                || Math.abs(raw) > 9_007_199_254_740_991D) {
            return null;
        }
        return Long.valueOf((long) raw);
    }

    /**
     * Optional ambient zones default to both only when absent. A malformed value must never map
     * to the collector's catch-all area, which would unexpectedly control the entire cabin.
     */
    private static String optionalAmbientZone(JSONObject request) {
        if (request == null || !request.has("zone")) return "both";
        String zone = jsonString(request, "zone");
        return isValidAmbientZone(zone) ? zone : null;
    }

    private static boolean isValidAmbientZone(String zone) {
        return "front".equals(zone) || "rear".equals(zone) || "both".equals(zone);
    }

    /**
     * Volume controls default to media only when channel is absent. Unknown channels must not
     * reach streamForChannel's legacy media default, which would control the wrong stream.
     */
    private static String optionalVolumeChannel(JSONObject request) {
        if (request == null || !request.has("channel")) return "media";
        String channel = jsonString(request, "channel");
        return isValidVolumeChannel(channel) ? channel : null;
    }

    private static boolean isValidVolumeChannel(String channel) {
        return "media".equals(channel) || "navigation".equals(channel)
                || "voice".equals(channel) || "phone".equals(channel)
                || "call".equals(channel) || "system".equals(channel)
                || "alarm".equals(channel) || "ring".equals(channel);
    }

    /**
     * The router may expose this optional state while server and router artifacts are updated
     * independently. It is read-only and omitted when unavailable.
     */
    private static Boolean remoteClimateActive() {
        for (String methodName : new String[] { "isRemoteClimateActive", "getRemoteClimateActive" }) {
            try {
                java.lang.reflect.Method accessor = VehicleCommandRouter.class.getMethod(methodName);
                Object value = accessor.invoke(VehicleCommandRouter.getInstance());
                return value instanceof Boolean ? (Boolean) value : null;
            } catch (NoSuchMethodException ignored) {
                // The router build does not expose this optional state yet.
            } catch (Exception e) {
                logger.debug("remote climate state unavailable: " + e.getMessage());
                return null;
            }
        }
        return null;
    }

    /** Return a valid 0..2 seat level only when the field is supplied and valid. */
    private static Integer optionalSeatLevel(JSONObject request, String key) {
        if (request == null || !request.has(key) || request.isNull(key)) return null;
        Integer value = jsonInteger(request, key);
        // 3 is max cooling on seats that have it.
        return value != null && value.intValue() >= 0 && value.intValue() <= 3 ? value : null;
    }

    private static boolean isValidClimateTemperature(double temp) {
        return !Double.isNaN(temp) && !Double.isInfinite(temp)
                && temp >= com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MIN_C
                && temp <= com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MAX_C;
    }

    /**
     * Remote OPENAIR reaches 15/16 C while the local dial starts at 17 C.
     * The union lets an explicit 15/16 request route cloud-only and 32/33 route
     * SDK-only, without ever silently clamping the caller's target.
     */
    private static boolean isValidClimateStartTemperature(double temp) {
        return !Double.isNaN(temp) && !Double.isInfinite(temp) && temp >= 15D && temp <= 33D;
    }

    private static boolean isValidRemoteClimateDuration(int minutes) {
        return minutes == 10 || minutes == 15 || minutes == 20
                || minutes == 25 || minutes == 30;
    }

    /** Returns a valid supplied timer value, or null for missing/invalid input. */
    private static Integer optionalAutoOffMinutes(JSONObject request) {
        Integer value = jsonInteger(request, "autoOffMinutes");
        return value != null && value.intValue() >= 0
                && value.intValue() <= com.overdrive.app.byd.AcAutoOffTimer.MAX_MINUTES
                ? value : null;
    }

    private static void sendClimateInputError(OutputStream out, JSONObject response, String error)
            throws Exception {
        // #1483: a Shortcut or automation that sends a bad body otherwise leaves no trace.
        logger.info("Climate request rejected: " + error);
        response.put("success", false);
        response.put("error", error);
        HttpResponse.sendJson(out, response.toString());
    }

    private static boolean isValidChargingTime(String value, boolean allowFull) {
        if (allowFull && "full".equals(value)) return true;
        if (value == null || !value.matches("\\d{2}:\\d{2}")) return false;
        int hour = (value.charAt(0) - '0') * 10 + value.charAt(1) - '0';
        int minute = (value.charAt(3) - '0') * 10 + value.charAt(4) - '0';
        return hour <= 23 && minute <= 59;
    }

    private static boolean isValidChargeWay(String value) {
        if ("s".equals(value) || "e".equals(value)) return true;
        if (value == null || value.isEmpty()) return false;
        String[] days = value.split(",", -1);
        boolean[] seen = new boolean[7];
        for (String day : days) {
            if (day.length() != 1 || day.charAt(0) < '0' || day.charAt(0) > '6') return false;
            int index = day.charAt(0) - '0';
            if (seen[index]) return false;
            seen[index] = true;
        }
        return true;
    }

    /**
     * The cloud seat command writes all four zones in one request. A partial or
     * stale snapshot would turn untouched zones off, so it is never a cloud
     * fallback source. Client-supplied levels are input-validated but are not a
     * fallback source.
     */
    private static boolean hasFreshCompleteSeatState(BydVehicleData snapshot) {
        return VehicleCommandRouter.hasFreshCompleteSeatState(snapshot);
    }

    /**
     * Start from the collector's full state and change exactly the requested zone. Callers use
     * this only after {@link #hasFreshCompleteSeatState(BydVehicleData)} succeeds; request-body
     * sibling fields deliberately never enter the composite cloud payload.
     */
    private static int[] seatStateWithTarget(int[] heat, int[] cool, boolean ventilation,
                                             int position, int level) {
        int[] state = {
                heat[0], cool[0],
                heat[1], cool[1]
        };
        int index = position == 1 ? (ventilation ? 1 : 0) : (ventilation ? 3 : 2);
        state[index] = level;
        return state;
    }

    /**
     * Why a seat-memory write on this thread was held back, or null: the app process's answer on a
     * DiLink 5 (through the bridge), else this process's own collector. Reading clears both.
     */
    private static String takeSeatMemoryHold() {
        String bridged = com.overdrive.app.byd.VehicleActuatorBridge.takeLastDiLink5SeatMemoryHold();
        String local = BydDataCollector.getInstance().takeSeatMemoryHold();
        return bridged != null ? bridged : local;
    }

    private static String seatPosName(int pos) {
        switch (pos) {
            case 1: return "driver";
            case 2: return "passenger";
            case 3: return "rear-left";
            case 4: return "rear-right";
            default: return "?(" + pos + ")";
        }
    }

    // ==================== HELPERS ====================

    static void putLightState(
            JSONObject lights, BydVehicleData data, boolean diLink5)
            throws org.json.JSONException {
        if (!diLink5
                || data.isLightKnown(BydVehicleData.LIGHT_KNOWN_LOW_BEAM)) {
            lights.put("lowBeam", data.lowBeam);
        }
        if (!diLink5
                || data.isLightKnown(BydVehicleData.LIGHT_KNOWN_HIGH_BEAM)) {
            lights.put("highBeam", data.highBeam);
        }
        if (!diLink5
                || data.isLightKnown(
                        BydVehicleData.LIGHT_KNOWN_TURN_HAZARD)) {
            lights.put("hazard", data.hazard);
        }
        if (!diLink5
                || data.isLightKnown(BydVehicleData.LIGHT_KNOWN_DRL)) {
            lights.put("dayTimeLight", data.dayTimeLight);
        }
    }

    /**
     * Convert BYD cloud per-door lock value to API contract.
     *   pyBYD reports: 1=UNLOCKED, 2=LOCKED on each *DoorLock field.
     *   API contract publishes: 1=locked, 2=unlocked (inverted, historical).
     * VehicleCloudSnapshot.LOCK_UNAVAILABLE / LOCK_UNKNOWN both map to -1.
     */
    private static int cloudLockToApi(int cloud) {
        if (cloud == 2) return 1; // LOCKED
        if (cloud == 1) return 2; // UNLOCKED
        return -1;
    }

    static int localLockToApi(int value, boolean diLink5) {
        return diLink5 ? cloudLockToApi(value) : value;
    }

    private static boolean isValidWindowPercent(int percent) {
        return percent >= 0 && percent <= 100;
    }

    /**
     * @return 0=closed, 1=open, -1=unknown
     */
    static int resolveWindowOpenState(int percent, int localState, int cloudState) {
        if (isValidWindowPercent(percent)) return percent == 0 ? 0 : 1;
        // A positive local state is decisive. Zero may be an unavailable default on some
        // firmware, so let a fresh cloud value disambiguate it before accepting "closed".
        if (localState == 1) return 1;
        if (cloudState == 1) return 0;
        if (cloudState == 2) return 1;
        if (localState == 0) return 0;
        return -1;
    }

    private static int cloudWindowStateAt(VehicleCloudSnapshot snapshot, int index) {
        if (snapshot == null) return -1;
        switch (index) {
            case 0: return snapshot.leftFrontWindow;
            case 1: return snapshot.rightFrontWindow;
            case 2: return snapshot.leftRearWindow;
            case 3: return snapshot.rightRearWindow;
            default: return -1;
        }
    }

    private static int climateSetpointToCelsius(int setpoint) {
        if (setpoint >= BydDataCollector.AC_SETPOINT_MIN_F
                && setpoint <= BydDataCollector.AC_SETPOINT_MAX_F) {
            return (int) Math.round((setpoint - 32) * 5.0 / 9.0);
        }
        return setpoint;
    }

    private static void putIfKnown(JSONObject o, String key, Boolean value) throws Exception {
        if (value != null) o.put(key, value.booleanValue());
    }

    private static final long CLIMATE_LIVE_TTL_MS = 2_000L;
    private static final Object climateLiveLock = new Object();
    private static JSONObject climateLiveCache;
    private static long climateLiveAtMs;

    /** Live AC-device reads for the state, shared by concurrent pollers for 2 s. */
    private static JSONObject climateLiveReadbacks(BydDataCollector collector) throws Exception {
        synchronized (climateLiveLock) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (climateLiveCache != null && now - climateLiveAtMs < CLIMATE_LIVE_TTL_MS) {
                return climateLiveCache;
            }
            JSONObject live = new JSONObject();
            int windModeCount = collector.readAcWindModeCountNow();
            if (windModeCount != BydVehicleData.UNAVAILABLE) live.put("windModeCount", windModeCount);
            putIfKnown(live, "sync", collector.readAcTemperatureSyncNow());
            putIfKnown(live, "auto", collector.readAcAutoModeNow());
            putIfKnown(live, "defrostFront", collector.readAcDefrostNow(1));
            putIfKnown(live, "defrostRear", collector.readAcDefrostNow(2));
            JSONObject vents = collector.readAcVentStateNow(ventsRightHandDrive());
            if (vents != null) live.put("vents", vents);
            climateLiveCache = live;
            climateLiveAtMs = android.os.SystemClock.elapsedRealtime();
            return live;
        }
    }

    private static void invalidateClimateLiveReadbacks() {
        synchronized (climateLiveLock) {
            climateLiveCache = null;
        }
    }

    /** "side": "driver" | "passenger", or 1 | 2. Returns AcVentControl.SIDE_*, or -1. */
    static int climateSide(JSONObject req) {
        Object side = req.opt("side");
        if ("driver".equals(side)) return com.overdrive.app.byd.AcVentControl.SIDE_DRIVER;
        if ("passenger".equals(side)) return com.overdrive.app.byd.AcVentControl.SIDE_PASSENGER;
        Integer n = jsonInteger(req, "side");
        return n != null && com.overdrive.app.byd.AcVentControl.isValidSide(n.intValue())
                ? n.intValue() : -1;
    }

    /**
     * Build the response JSON shape the new vehicle-control UI expects:
     *   { success, path, latencyMs, message, action, outcome, commandSuccess }
     * — `success` is true on routed SUCCESS,
     * — `path` is "cloud" / "local" / "cloud-then-local" / "none",
     * — `message` is a localized user-facing string,
     * — `commandSuccess` mirrors `success` so legacy UI branches still work.
     */
    /**
     * climate-vents: the drive side a front vent's reach is taken for: the car's own (DriveSide), else the app's setting,
     * as the launcher's snapshot lays the vents out. The setting alone defaults to right-hand drive, which gave a
     * left-hand-drive car's vents each other's reach.
     */
    private static boolean ventsRightHandDrive() {
        return com.overdrive.app.byd.DriveSide.rightHandDrive(isRightHandDrive());
    }

    /** Same setting and default as DoorEventNotifier: anything but "lhd" is right-hand drive. */
    private static boolean isRightHandDrive() {
        try {
            return !"lhd".equalsIgnoreCase(com.overdrive.app.config.UnifiedConfigManager
                    .getVehicle().optString("driveSide", "rhd"));
        } catch (Throwable t) {
            return true;
        }
    }

    static JSONObject routedResponse(CommandResult r, String action) {
        JSONObject resp = new JSONObject();
        try {
            boolean success = r.outcome == VehicleCommandRouter.Outcome.SUCCESS;
            resp.put("success", success);
            resp.put("commandSuccess", success);
            resp.put("path", r.pathString());
            resp.put("latencyMs", r.latencyMs);
            resp.put("message", r.displayMessage);
            resp.put("outcome", r.outcome.name().toLowerCase());
            resp.put("action", action);
            if (!success && r.error != null && r.error.getMessage() != null) {
                resp.put("error", r.error.getMessage());
            } else if (!success) {
                resp.put("error", r.displayMessage);
            }
        } catch (Exception ignored) {}
        return resp;
    }
}
