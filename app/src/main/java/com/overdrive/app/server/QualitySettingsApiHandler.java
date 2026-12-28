package com.overdrive.app.server;

import com.overdrive.app.camera.CameraConfigResolver;
import com.overdrive.app.surveillance.GpuPipelineFactory;
import com.overdrive.app.surveillance.HardwareEventRecorderGpu;
import com.overdrive.app.surveillance.GpuPipelineConfig.VideoCodec;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.storage.StorageManager;
import com.overdrive.app.storage.removable.RemovableStorageFs;
import com.overdrive.app.surveillance.GpuPipelineConfig.RecordingQuality;
import com.overdrive.app.surveillance.GpuSurveillancePipeline;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Quality Settings API Handler - manages recording and streaming quality settings.
 * 
 * SOTA: Also handles storage limit settings via StorageManager.
 * 
 * Endpoints:
 * - GET /api/settings/quality - Get current quality settings
 * - POST /api/settings/quality - Update quality settings
 * - GET /api/settings/storage - Get storage limit settings
 * - POST /api/settings/storage - Update storage limit settings
 */
public class QualitySettingsApiHandler {

    private static final int MAX_ROAD_SENSE_VOLUME_WRITERS = 512;
    private static final Map<String, Long> roadSenseVolumeSequences =
            new LinkedHashMap<>();
    // Generic-writer sections that can arm or reach a step-up gated vehicle action, or stop Sentry
    // (power: the low-battery cutoff, written by /api/surveillance/config only).
    private static final java.util.Set<String> STEP_UP_SECTIONS = java.util.Set.of(
            "keymap", "quickControls", "remoteAccess", "automation", "drivingSafety", "telegram",
            "cloudflared", "updates", "adbRecovery", "remoteCommunication", "power");

    // Stored quality settings
    // Single user-facing recording quality tier (ECONOMY/STANDARD/HIGH/PREMIUM/MAX).
    // Persisted in UnifiedConfigManager under recording.recordingQuality.
    // Default STANDARD on first load — legacy values reset per migration policy.
    private static String recordingQuality = "STANDARD";
    /** @deprecated mirrors recordingQuality; kept until persistence migration completes. */
    @Deprecated
    private static String recordingBitrate = "STANDARD";
    private static String recordingCodec = "H264";      // H264 or H265
    
    private static final String UNIFIED_CONFIG_FILE = com.overdrive.app.util.ScratchRoot.path("overdrive_config.json");
    private static final String LEGACY_SETTINGS_FILE = com.overdrive.app.util.ScratchRoot.path("camera_settings.json");
    
    /**
     * Handle quality settings API requests.
     * @return true if handled
     */
    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        if (path.equals("/api/settings/logging")) {
            return LogsApiHandler.handleLevel(method, body, out);
        }
        if (method.equals("GET")) {
            switch (path) {
                case "/api/settings/quality": sendQualitySettings(out); break;
                case "/api/settings/storage": sendStorageSettings(out); break;
                case "/api/settings/unified": sendUnifiedConfig(out); break;
                case "/api/settings/telemetry-overlay": sendTelemetryOverlaySettings(out); break;
                case "/api/settings/audio-recording": sendAudioRecordingSettings(out); break;
                case "/api/settings/geocoding": sendGeocodingSettings(out); break;
                case "/api/settings/recording-layout": sendLayoutSettings(out, false); break;
                case "/api/settings/surveillance-layout": sendLayoutSettings(out, true); break;
                case "/api/settings/range-display": sendRangeDisplay(out); break;
                case "/api/settings/screenshot-privacy": sendScreenshotPrivacy(out); break;
                case "/api/settings/appearance": sendAppearance(out); break;
                case "/api/settings/status-overlay": sendStatusOverlaySettings(out); break;
                case "/api/settings/telegram-status": sendTelegramStatus(out); break;
                default: return false;
            }
            return true;
        }
        if (method.equals("POST")) {
            switch (path) {
                case "/api/settings/quality": handleQualitySettingsPost(out, body); break;
                case "/api/settings/storage": handleStorageSettingsPost(out, body); break;
                case "/api/settings/unified": handleUnifiedConfigPost(out, body); break;
                case "/api/settings/telemetry-overlay": handleTelemetryOverlayPost(out, body); break;
                case "/api/settings/audio-recording": handleAudioRecordingPost(out, body); break;
                case "/api/settings/geocoding": handleGeocodingPost(out, body); break;
                case "/api/settings/recording-layout": handleLayoutPost(out, body, false); break;
                case "/api/settings/surveillance-layout": handleLayoutPost(out, body, true); break;
                case "/api/settings/range-display": handleRangeDisplayPost(out, body); break;
                case "/api/settings/screenshot-privacy": handleScreenshotPrivacyPost(out, body); break;
                case "/api/settings/appearance": handleAppearancePost(out, body); break;
                case "/api/settings/status-overlay": handleStatusOverlayPost(out, body); break;
                default: return false;
            }
            return true;
        }
        return false;
    }

    /**
     * GET /api/settings/telegram-status — read /data/local/tmp/telegram_config.properties
     * and report whether the bot is configured (token present) and paired
     * (owner_chat_id > 0). Both must be true for any Telegram message to
     * actually leave the device. The web UI uses this to disable the tier
     * filter toggles + show a "pair Telegram first" hint.
     */
    private static void sendTelegramStatus(OutputStream out) throws Exception {
        boolean configured = false;
        boolean paired = false;
        try {
            configured = com.overdrive.app.telegram.config.UnifiedTelegramConfig.hasBotToken();
            paired = configured
                    && com.overdrive.app.telegram.config.UnifiedTelegramConfig.getOwnerChatId() > 0;
        } catch (Exception e) {
            // Treat any read failure as "not configured" — the UI will
            // grey out the toggles and the runtime gate (NotificationGate
            // → daemon "Owner not set") still backstops the user.
        }
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("configured", configured);
        response.put("paired", paired);
        // `enabled` = the gate condition the engine effectively uses (token
        // present AND owner paired). Surface as a single field so the UI
        // doesn\'t have to re-compute the same logic.
        response.put("enabled", configured && paired);
        HttpResponse.sendJson(out, response.toString());
    }

    private static void sendScreenshotPrivacy(OutputStream out) throws Exception {
        HttpResponse.sendJson(out, new JSONObject()
                .put("success", true)
                .put("enabled", com.overdrive.app.config.UnifiedConfigManager.isScreenshotPrivacyModeEnabled())
                .put("writable", !CameraDaemon.isPublicMode()).toString());
    }

    private static void handleScreenshotPrivacyPost(OutputStream out, String body) throws Exception {
        if (CameraDaemon.isPublicMode()) {
            HttpResponse.sendJson(out, 403, new JSONObject().put("success", false).toString());
            return;
        }
        JSONObject request;
        try {
            request = new JSONObject(body == null ? "" : body);
        } catch (Exception e) {
            request = new JSONObject();
        }
        Object enabled = request.opt("enabled");
        if (!(enabled instanceof Boolean)) {
            HttpResponse.sendJson(out, 400, new JSONObject().put("success", false)
                    .put("error", "enabled must be a boolean").toString());
            return;
        }
        boolean saved = com.overdrive.app.config.UnifiedConfigManager
                .setScreenshotPrivacyModeEnabled((Boolean) enabled);
        JSONObject response = new JSONObject().put("success", saved);
        if (saved) response.put("enabled", enabled);
        HttpResponse.sendJson(out, saved ? 200 : 500, response.toString());
    }

    /** Both dashboards use the same persisted preference, not browser-local storage. */
    private static void sendRangeDisplay(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("personalizedRangeFirst",
                com.overdrive.app.config.UnifiedConfigManager.isPersonalizedRangeFirst());
        HttpResponse.sendJson(out, response.toString());
    }

    private static void handleRangeDisplayPost(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body == null ? "{}" : body);
            Object wanted = req.opt("personalizedRangeFirst");
            if (!(wanted instanceof Boolean)) {
                response.put("success", false);
                response.put("error", "personalizedRangeFirst must be a boolean");
            } else {
                boolean enabled = (Boolean) wanted;
                boolean saved = com.overdrive.app.config.UnifiedConfigManager
                        .setPersonalizedRangeFirst(enabled);
                response.put("success", saved);
                if (saved) response.put("personalizedRangeFirst", enabled);
                else response.put("error", "Could not save range display preference");
            }
        } catch (Exception e) {
            response.put("success", false);
            response.put("error", "Invalid range display preference");
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * GET /api/settings/appearance — return the saved theme + locale
     * preferences for the WEB UI (not the Android app). Defaults to
     * theme=dark / locale=auto so first-load matches the design system.
     *
     * Note: `locale` here is the web-only language pick. The Android
     * app's locale lives in LocaleManager and is round-tripped through
     * /api/i18n/lang. Keeping these endpoints separate is what stops
     * picking Hindi on the tunnel from also flipping the in-car app.
     */
    private static void sendAppearance(OutputStream out) throws Exception {
        JSONObject app = com.overdrive.app.config.UnifiedConfigManager.getAppearance();
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("theme", app.optString("theme", "dark"));
        response.put("locale", app.optString("locale", "auto"));
        response.put("newInterface", app.optBoolean("newInterface", false));
        response.put("advanced", app.optBoolean("advanced", false));
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * POST /api/settings/appearance — body: { "theme": "dark"|"light"|"auto",
     *                                          "locale": "<bcp47>"|"auto" }.
     * Either field may be omitted (partial update). theme is validated to
     * one of three strings; locale is validated against LocaleManager
     * SUPPORTED set (with "auto" sentinel allowed). The optional
     * newInterface/advanced booleans are echoed only once saved. Persists into
     * the appearance section of the unified config, NOT into LocaleManager.
     */
    private static void handleAppearancePost(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body == null ? "{}" : body);
            JSONObject app = new JSONObject();
            String theme = req.optString("theme", null);
            if (theme != null) {
                if (!"dark".equals(theme) && !"light".equals(theme) && !"auto".equals(theme)) {
                    response.put("success", false);
                    response.put("error", "theme must be one of: dark, light, auto");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                app.put("theme", theme);
            }
            String locale = req.optString("locale", null);
            if (locale != null) {
                if (!"auto".equals(locale) && !com.overdrive.app.server.LocaleManager.isSupported(locale)) {
                    response.put("success", false);
                    response.put("error", "locale must be 'auto' or one of the supported tags");
                    HttpResponse.sendJson(out, response.toString());
                    return;
                }
                app.put("locale", locale);
            }
            String flagError = copyInterfaceFlags(req, app);
            if (flagError != null) {
                response.put("success", false);
                response.put("error", flagError);
                HttpResponse.sendJson(out, response.toString());
                return;
            }
            boolean ok = com.overdrive.app.config.UnifiedConfigManager.setAppearance(app);
            response.put("success", ok);
            if (theme != null)  response.put("theme", theme);
            if (locale != null) response.put("locale", locale);
            for (String key : INTERFACE_FLAGS) {
                if (ok && app.has(key)) response.put(key, app.get(key));
            }
        } catch (Exception e) {
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    private static final String[] INTERFACE_FLAGS = { "newInterface", "advanced" };

    /**
     * Copy the opt-in interface flags into an appearance patch. Package-visible
     * for the contract test. Returns an error message, or null when accepted.
     */
    static String copyInterfaceFlags(JSONObject req, JSONObject app) throws Exception {
        for (String key : INTERFACE_FLAGS) {
            if (!req.has(key)) continue;
            Object raw = req.opt(key);
            if (!(raw instanceof Boolean)) return key + " must be a boolean";
            app.put(key, raw);
        }
        return null;
    }
    
    /**
     * Send storage limit settings.
     */
    /** Throttle for the auto-refresh in sendStorageSettings. Without this,
     * a USB-not-inserted user (extremely common — most installs are SD-only)
     * triggers a full discoverVolumes cycle on every poll of /api/settings/storage,
     * which the UI fires every ~10s. The refresh runs `sm list-volumes` and a
     * `/proc/mounts` parse + StatFs probes — cheap individually but spammy
     * in the log and competing with the storage path under heavy load.
     * 30s is well below the time scale of physical insert/remove events. */
    private static volatile long lastAutoRefreshMs = 0L;
    private static final long AUTO_REFRESH_MIN_INTERVAL_MS = 30_000L;

    private static void sendStorageSettings(OutputStream out) throws Exception {
        StorageManager storage = StorageManager.getInstance();

        // Refresh SD/USB detection when either is missing (handles post-boot
        // inserts), at most every 30s: a USB-less install has `!isUsbAvailable()`
        // true forever and the UI polls this every ~10s. Off the request thread —
        // the refresh can take seconds (sm list-volumes, mountLock) and the
        // settings pages stay locked until this GET answers; the next poll
        // reports the refreshed state.
        boolean sdMissing = !storage.isSdCardAvailable();
        boolean usbMissing = !storage.isUsbAvailable();
        long now = System.currentTimeMillis();
        if ((sdMissing || usbMissing) && (now - lastAutoRefreshMs) > AUTO_REFRESH_MIN_INTERVAL_MS) {
            lastAutoRefreshMs = now;
            storage.refreshSdCardAsync();  // refreshes both SD and USB
        }

        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("recordingsLimitMb", storage.getRecordingsLimitMb());
        response.put("surveillanceLimitMb", storage.getSurveillanceLimitMb());
        response.put("minLimitMb", StorageManager.getMinLimitMb());

        // Dynamic per-volume max = the FULL usable volume (total − headroom) from
        // live StatFs. No per-category /N division (removed 2026-06) — a category's
        // slider tops out at the real volume capacity.
        response.put("maxLimitMb", storage.getEffectiveMaxLimitMb(StorageManager.StorageType.INTERNAL));
        response.put("maxLimitMbSdCard", storage.getEffectiveMaxLimitMb(StorageManager.StorageType.SD_CARD));
        response.put("maxLimitMbUsb", storage.getEffectiveMaxLimitMb(StorageManager.StorageType.USB));

        // Effective enforced limit = configured clamped to the ACTIVE volume's
        // capacity. Differs from the configured value only during a fallback to
        // internal (external full/absent); the UI shows it so "saving to internal:
        // enforcing N MB" is honest rather than implying the fallback volume holds
        // the full external-sized limit.
        response.put("recordingsEffectiveLimitMb", storage.getEffectiveLimitMb("recordings"));
        response.put("surveillanceEffectiveLimitMb", storage.getEffectiveLimitMb("surveillance"));

        response.put("recordingsPath", storage.getRecordingsPath());
        response.put("surveillancePath", storage.getSurveillancePath());
        response.put("recordingsSize", storage.getRecordingsSize());
        response.put("surveillanceSize", storage.getSurveillanceSize());
        response.put("recordingsCount", storage.getRecordingsCount());
        response.put("surveillanceCount", storage.getSurveillanceCount());

        // Configured = what the user picked (persisted). Active = what we
        // actually write to right now (INTERNAL when the configured external
        // volume isn't currently mounted). UI picker should bind to the
        // configured value; status chips / "currently writing to X" copy
        // should bind to the Active variant.
        response.put("recordingsStorageType", storage.getRecordingsStorageType().name());
        response.put("surveillanceStorageType", storage.getSurveillanceStorageType().name());
        response.put("recordingsStorageTypeActive", storage.getActiveRecordingsStorageType().name());
        response.put("surveillanceStorageTypeActive", storage.getReportedSurveillanceStorageType().name());

        // SD card info. Each get*Space() builds a fresh StatFs (plus an
        // exists()/isDirectory() pair), so the raw + formatted pairs below read
        // each value ONCE into a local instead of calling the getter twice —
        // this response used to issue ~17 StatFs constructions for 6 distinct
        // numbers. Also keeps the raw and formatted fields internally
        // consistent, which two separate reads don't guarantee.
        response.put("sdCardAvailable", storage.isSdCardAvailable());
        response.put("sdCardPath", storage.getSdCardPath());
        if (storage.isSdCardAvailable()) {
            long sdFree = storage.getSdCardFreeSpace();
            long sdTotal = storage.getSdCardTotalSpace();
            response.put("sdCardFreeSpace", sdFree);
            response.put("sdCardTotalSpace", sdTotal);
            response.put("sdCardFreeFormatted", StorageManager.formatSize(sdFree));
            response.put("sdCardTotalFormatted", StorageManager.formatSize(sdTotal));
        }

        response.put("sdStuckRestartSupported", StorageManager.isStuckCardRestartSupported());
        response.put("sdStuckRestart", StorageManager.isStuckCardRestartOn());

        // USB info
        response.put("usbAvailable", storage.isUsbAvailable());
        response.put("usbPath", storage.getUsbPath());
        if (storage.isUsbAvailable()) {
            long usbFree = storage.getUsbFreeSpace();
            long usbTotal = storage.getUsbTotalSpace();
            response.put("usbFreeSpace", usbFree);
            response.put("usbTotalSpace", usbTotal);
            response.put("usbFreeFormatted", StorageManager.formatSize(usbFree));
            response.put("usbTotalFormatted", StorageManager.formatSize(usbTotal));
        }

        // Internal storage info
        long intFree = storage.getInternalFreeSpace();
        long intTotal = storage.getInternalTotalSpace();
        response.put("internalFreeSpace", intFree);
        response.put("internalTotalSpace", intTotal);
        response.put("internalFreeFormatted", StorageManager.formatSize(intFree));
        response.put("internalTotalFormatted", StorageManager.formatSize(intTotal));

        // Combined-limit advisory. Every category's slider tops out at the FULL volume
        // and each picks its volume independently, so Σ(limits on one volume) can exceed
        // that volume's capacity. Advisory only — computed once here (and echoed by
        // /api/trips/storage) so all settings pages warn from one source of truth.
        // Includes proximity, which has no slider of its own but does consume a limit.
        response.put("storageBudget", storage.getStorageBudgetJson());

        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * Decode storage-type string from the API. Anything that isn't a known
     * external-volume label falls back to INTERNAL — that includes empty
     * strings and legacy "SDCARD" without the underscore.
     */
    private static StorageManager.StorageType parseStorageType(String s) {
        if (s == null) return StorageManager.StorageType.INTERNAL;
        switch (s.toUpperCase(Locale.ROOT)) {
            case "SD_CARD": return StorageManager.StorageType.SD_CARD;
            case "USB":     return StorageManager.StorageType.USB;
            default:        return StorageManager.StorageType.INTERNAL;
        }
    }
    
    /** The request sets key below the current limit; 0 means no limit. */
    static boolean lowersLimit(JSONObject settings, String key, long currentMb) {
        if (!settings.has(key)) return false;
        long next = settings.optLong(key, 0);
        return (next == 0 ? Long.MAX_VALUE : next) < (currentMb == 0 ? Long.MAX_VALUE : currentMb);
    }

    /**
     * Handle storage settings POST.
     */
    private static void handleStorageSettingsPost(OutputStream out, String body) throws Exception {
        try {
            JSONObject settings = new JSONObject(body);
            StorageManager storage = StorageManager.getInstance();
            // A lower limit deletes the oldest recordings right away.
            if ((lowersLimit(settings, "recordingsLimitMb", storage.getRecordingsLimitMb())
                    || lowersLimit(settings, "surveillanceLimitMb", storage.getSurveillanceLimitMb()))
                    && !StepUpGate.requireBundle("storage", Messages.get("stepup.delete_recordings"), out)) return;

            // Its switch saves on its own, without the clean-up a new limit needs.
            if (settings.has("sdStuckRestart")) {
                boolean on = settings.getBoolean("sdStuckRestart");
                if (!StorageManager.isStuckCardRestartSupported() || !StorageManager.setStuckCardRestart(on)) {
                    HttpResponse.sendJsonError(out, Messages.get("errors.quality_config_section_save_failed"));
                    return;
                }
                CameraDaemon.log("Head unit restart for a stuck SD card: " + (on ? "on" : "off"));
                HttpResponse.sendJson(out, new JSONObject().put("success", true)
                        .put("sdStuckRestart", StorageManager.isStuckCardRestartOn()).toString());
                return;
            }

            // Handle storage type changes first (before limit changes)
            boolean storageTypeChanged = false;
            // Track explicitly-requested storage type changes that the StorageManager
            // rejected (e.g. target volume unavailable). We MUST NOT report HTTP 200
            // success for these: the client treats success as "persisted" and would
            // diverge from the daemon's true (unchanged) state on the next reload.
            String storageTypeError = null;

            if (settings.has("recordingsStorageType")) {
                StorageManager.StorageType type = parseStorageType(settings.getString("recordingsStorageType"));
                boolean success = storage.setRecordingsStorageType(type);
                if (success) {
                    storageTypeChanged = true;
                    CameraDaemon.log("Recordings storage type set to: " + type);
                } else {
                    CameraDaemon.log("Failed to set recordings storage type to " + type + " - not available");
                    storageTypeError = "Recordings storage " + type + " is not available";
                }
            }

            if (settings.has("surveillanceStorageType")) {
                StorageManager.StorageType type = parseStorageType(settings.getString("surveillanceStorageType"));
                boolean success = storage.setSurveillanceStorageType(type);
                if (success) {
                    storageTypeChanged = true;
                    CameraDaemon.log("Surveillance storage type set to: " + type);

                    try {
                        com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                            CameraDaemon.getGpuPipeline();
                        if (pipeline != null && pipeline.getSentry() != null) {
                            pipeline.getSentry().setEventOutputDir(storage.getSurveillanceDir());
                            CameraDaemon.log("Updated sentry output dir: " +
                                storage.getSurveillanceDir().getAbsolutePath());
                        }
                    } catch (Exception e) {
                        CameraDaemon.log("Warning: could not update sentry output dir: " + e.getMessage());
                    }
                } else {
                    CameraDaemon.log("Failed to set surveillance storage type to " + type + " - not available");
                    storageTypeError = "Surveillance storage " + type + " is not available";
                }
            }

            // A requested storage type change was rejected. Fail the request so the
            // client can detect the divergence and revert its optimistic UI/config
            // instead of believing the change persisted (HTTP 200 = "persisted").
            if (storageTypeError != null) {
                CameraDaemon.log("Storage settings POST rejected: " + storageTypeError);
                HttpResponse.sendJsonError(out, Messages.get("errors.quality_storage_unavailable"));
                return;
            }
            
            // Apply the limit changes. setRecordingsLimitMb / setSurveillanceLimitMb
            // are cheap (clamp + saveConfig) and MUST run on the request path so the
            // echoed getRecordingsLimitMb() in the response reflects the committed
            // value. The expensive part — getRecordingsSize()/getRecordingsCount(),
            // which walk every file in the active dir (a FUSE/SD walk that froze the
            // UI on Apply) — was the deletion ESTIMATE only, used to enrich the toast.
            // That work is now deferred to the async cleanup thread below; the actual
            // reaping is what the user cares about, and the client refreshes storage
            // stats ~1s after Apply regardless. So the HTTP response no longer blocks
            // on a directory walk.
            boolean limitChanged = false;
            if (settings.has("recordingsLimitMb")) {
                long newLimit = settings.getLong("recordingsLimitMb");
                storage.setRecordingsLimitMb(newLimit);
                limitChanged = true;
                CameraDaemon.log("Recordings limit set to: " + newLimit + " MB");
            }

            if (settings.has("surveillanceLimitMb")) {
                long newLimit = settings.getLong("surveillanceLimitMb");
                storage.setSurveillanceLimitMb(newLimit);
                limitChanged = true;
                CameraDaemon.log("Surveillance limit set to: " + newLimit + " MB");
            }

            // Run cleanup async to not block HTTP response. The size tally that used
            // to gate the response (and freeze the UI) now lives here purely for the
            // log line — the reap inside runCleanup() enforces the new limit anyway.
            new Thread(() -> {
                try {
                    long recDelta = 0, survDelta = 0;
                    long recSize = storage.getRecordingsSize();
                    long recLimitBytes = storage.getRecordingsLimitMb() * 1024 * 1024;
                    if (recLimitBytes > 0 && recSize > recLimitBytes) recDelta = recSize - recLimitBytes;
                    long survSize = storage.getSurveillanceSize();
                    long survLimitBytes = storage.getSurveillanceLimitMb() * 1024 * 1024;
                    if (survLimitBytes > 0 && survSize > survLimitBytes) survDelta = survSize - survLimitBytes;
                    if (recDelta > 0 || survDelta > 0) {
                        CameraDaemon.log("Storage limit change will reap ~"
                            + StorageManager.formatSize(recDelta) + " recordings, ~"
                            + StorageManager.formatSize(survDelta) + " surveillance");
                    }
                } catch (Throwable t) {
                    CameraDaemon.log("Storage reap-estimate failed (non-fatal): " + t.getMessage());
                }
                storage.runCleanup();
                CameraDaemon.log("Storage cleanup completed after limit change");
            }, "StorageLimitCleanup").start();

            JSONObject response = new JSONObject();
            response.put("success", true);
            response.put("recordingsLimitMb", storage.getRecordingsLimitMb());
            response.put("surveillanceLimitMb", storage.getSurveillanceLimitMb());
            response.put("recordingsStorageType", storage.getRecordingsStorageType().name());
            response.put("surveillanceStorageType", storage.getSurveillanceStorageType().name());
            response.put("recordingsStorageTypeActive", storage.getActiveRecordingsStorageType().name());
            response.put("surveillanceStorageTypeActive", storage.getReportedSurveillanceStorageType().name());
            response.put("recordingsPath", storage.getRecordingsPath());
            response.put("surveillancePath", storage.getSurveillancePath());

            // Toast message. The precise per-file deletion estimate is no longer
            // computed on the request path (it required a blocking dir walk), so we
            // surface a generic "cleanup will run" message when a limit changed and
            // there's anything to potentially reap. The exact freed size shows up via
            // the client's post-save storage-stats refresh.
            if (limitChanged) {
                response.put("message", Messages.get("messages.quality_storage_settings_updated_cleanup"));
            } else if (storageTypeChanged) {
                response.put("message", Messages.get("messages.quality_storage_location_changed"));
            } else {
                response.put("message", Messages.get("messages.quality_storage_settings_updated"));
            }

            HttpResponse.sendJson(out, response.toString());
            
        } catch (Exception e) {
            CameraDaemon.log("Error setting storage limits: " + e.getMessage());
            HttpResponse.sendJsonError(out, e.getMessage());
        }
    }
    
    /**
     * Send full unified config for cross-UID sync.
     * Returns the entire config including proximityGuard, recording, streaming sections.
     */
    private static void sendUnifiedConfig(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        response.put("success", true);
        
        try {
            File unifiedFile = new File(UNIFIED_CONFIG_FILE);
            if (RemovableStorageFs.exists(unifiedFile)) {
                JSONObject config = readSettingsFile(unifiedFile);
                redactSecrets(config);
                response.put("config", config);
                response.put("lastModified", RemovableStorageFs.lastModified(unifiedFile));
            } else {
                // Return default config structure
                JSONObject config = new JSONObject();
                config.put("version", 1);
                
                JSONObject recording = new JSONObject();
                recording.put("recordingQuality", recordingQuality);
                recording.put("quality", recordingQuality);  // legacy mirror
                recording.put("codec", recordingCodec);
                config.put("recording", recording);
                
                JSONObject streaming = new JSONObject();
                streaming.put("quality", StreamingApiHandler.getStreamingQuality());
                config.put("streaming", streaming);
                
                config.put("proximityGuard", defaultProximityGuard());
                
                response.put("config", config);
                response.put("lastModified", System.currentTimeMillis());
            }
        } catch (Exception e) {
            CameraDaemon.log("sendUnifiedConfig: Error reading config: " + e.getMessage());
            // Return minimal default
            JSONObject config = new JSONObject();
            config.put("proximityGuard", defaultProximityGuard());
            response.put("config", config);
        }
        
        response.put("rearViewSupported", com.overdrive.app.camera.rearview.ReverseRearView.isSupported());
        HttpResponse.sendJson(out, response.toString());
    }

    /*
     * Secrets never cross GET/POST /api/settings/unified. Any session (including remote
     * tunnel callers) reaches it, and the ENC: values decrypt with the device id GET /status
     * returns. Each feature's own API is the only way in or out: it masks secrets on read and
     * (for routing and AI) clears a key when its provider or origin changes. No shipped client
     * reads or writes these keys here (they read navMap.autoProjectCluster, recording, ...).
     */

    /** Sections only their own API reads or writes: dropped from GET, refused by POST. */
    private static final java.util.Set<String> OWN_API_SECTIONS = java.util.Set.of(
            "pinLock",   // the PIN verifier; changing it asks for the current PIN
            "safeKeep",  // destination servers and webhook URLs (often bearer URLs themselves)
            com.overdrive.app.safekeep.SafeKeepSecrets.SECTION);

    private static final String[] NO_KEYS = new String[0];

    /**
     * Secret values per section. Named keys also catch plaintext and legacy
     * (pre-encryption) values the ENC: sweep would miss.
     */
    private static String[] secretKeys(String section) {
        switch (section) {
            // deviceSecret is the login code; loopback callers reach here without one.
            case "auth": return new String[]{"deviceSecret"};
            case "bydCloud": return new String[]{"loginKey", "signPassword", "commandPwd", "rawPassword"};
            case "telegram": return new String[]{"botToken", "pairPin", "pairPinExpiry"};
            case "navMap": return new String[]{"routingApiKey", "googleApiKey"};
            case "genAi": return new String[]{"apiKey", "sttApiKey", "ttsApiKey", "searchApiKey", "customHeaders"};
            case "cloudflared": return new String[]{"token"};
            case "hotspot": return new String[]{"password"};
            case "hotspotState": return new String[]{"activePassword"};
            case "community": return new String[]{"publisherId"}; // the ownership key
            // Seeds community.publisherId, so for most installs it is the same key.
            case "roadSense": return new String[]{"deviceId"};
            default: return NO_KEYS;
        }
    }

    /**
     * Keys that decide where a stored secret is sent, or who gets the bot's messages.
     * Readable, but not written here: written here, they would send the kept key to a server
     * the caller picked. (roadSense.syncWorkerUrl stays writable: the RoadSense page saves it here.)
     */
    private static String[] secretDestinationKeys(String section) {
        switch (section) {
            case "telegram": return new String[]{"ownerChatId"};
            case "navMap": return new String[]{"routingEndpoint"};
            // sttBaseUrl/ttsBaseUrl decide where the stored sttApiKey/ttsApiKey are sent.
            // searchProvider and searchBaseUrl decide where the search key and the search
            // words are sent.
            case "genAi": return new String[]{"provider", "baseUrl", "sttBaseUrl", "ttsBaseUrl", "searchProvider", "searchBaseUrl"};
            case "community": return new String[]{"workerUrl"};
            default: return NO_KEYS;
        }
    }

    /**
     * Strip secrets before the unified config leaves the daemon over HTTP. The ENC: sweep
     * last (shared with the SafeKeep cloud copy) catches every CredentialCipher value,
     * including ones later features add. Package-private for direct unit testing.
     */
    static void redactSecrets(JSONObject config) {
        if (config == null) return;
        for (String section : OWN_API_SECTIONS) config.remove(section);
        // Only nested sections change, so iterating the top level is safe.
        java.util.Iterator<String> sections = config.keys();
        while (sections.hasNext()) {
            String section = sections.next();
            removeKeys(config.optJSONObject(section), secretKeys(section));
        }
        com.overdrive.app.safekeep.Staging.stripEncrypted(config);
    }

    /** False for a section the generic writer must refuse. Package-private for tests. */
    static boolean isWritableSection(String section) {
        return !OWN_API_SECTIONS.contains(section);
    }

    /** Drops what the generic writer must not write from one section's data. Package-private for tests. */
    static void stripUnwritableKeys(String section, JSONObject data) {
        if (section == null || data == null) return;
        removeKeys(data, secretKeys(section));
        removeKeys(data, secretDestinationKeys(section));
        com.overdrive.app.safekeep.Staging.stripEncrypted(data);
    }

    private static void removeKeys(JSONObject section, String... keys) {
        if (section == null) return;
        for (String k : keys) section.remove(k);
    }

    private static JSONObject defaultProximityGuard() throws Exception {
        JSONObject proximityGuard = new JSONObject();
        proximityGuard.put("triggerLevel", "RED");
        proximityGuard.put("preRecordSeconds", 5);
        proximityGuard.put("postRecordSeconds", 10);
        return proximityGuard;
    }

    private static JSONObject readSettingsFile(File file) throws Exception {
        StringBuilder contents = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                contents.append(line);
            }
        }
        return new JSONObject(contents.toString());
    }

    /**
     * Handle unified config POST - updates a specific section.
     * Body format: { "section": "proximityGuard", "data": { ... } }
     */
    private static void handleUnifiedConfigPost(OutputStream out, String body) throws Exception {
        try {
            JSONObject request = new JSONObject(body);
            String section = request.optString("section", "");
            JSONObject data = request.optJSONObject("data");

            if (section.isEmpty() || data == null) {
                HttpResponse.sendJsonError(out, Messages.get("errors.quality_missing_section_or_data"));
                return;
            }

            // PRE-EXISTING HAZARDS, not introduced by the shell gate below. This endpoint
            // forwards BOTH the section name and the data object to updateSection verbatim,
            // and UnifiedConfigManager treats several names/keys as internal control
            // signals rather than data:
            //
            //   • It DISPATCHES ON THE SECTION NAME before any merge: the section
            //     "__overdriveRootPromotion" routes to applyRootPromotion, a whole-FILE
            //     replace whose only staleness guard is a `configSeq` the caller also
            //     supplies. One request could therefore replace the ENTIRE config — wiping
            //     auth, bindings and automations, and setting any flag it liked (including
            //     the two the gate below protects).
            //   • "__overdriveReplaceSection" turns the merge into a whole-SECTION replace,
            //     so an otherwise-empty payload wipes every key binding.
            //   • A caller-supplied "__overdriveMutationOrigin"/"...Sequence" stamp is
            //     honoured verbatim, so a forged high sequence poisons the mutation clock
            //     and makes later genuine writes silently no-op while reporting success.
            //
            // Every real section is a plain identifier and every internal marker shares the
            // "__overdrive" prefix, so a shape check plus a prefix strip costs nothing
            // legitimate — no client has ever sent either.
            if (!section.matches("[A-Za-z][A-Za-z0-9_]{0,63}")) {
                HttpResponse.sendJsonError(out, "Invalid config section");
                return;
            }
            // Service Mode is device-local runtime state with its own authenticated
            // API. Do not let the generic section writer mutate it (or its preset) or
            // import a stale schedule through a broad settings payload.
            if (ServiceModeManager.ownsSection(section)) {
                HttpResponse.sendJson(out, 403, new JSONObject()
                        .put("success", false)
                        .put("error", "Service Mode state must be changed through its dedicated API.")
                        .toString());
                return;
            }
            // Secrets and their servers go through each feature's own API (see OWN_API_SECTIONS).
            if (!isWritableSection(section)) {
                HttpResponse.sendJson(out, 403, new JSONObject()
                        .put("success", false)
                        .put("error", "This setting must be changed through its own page.")
                        .toString());
                return;
            }
            if (STEP_UP_SECTIONS.contains(section)
                    && !StepUpGate.requireBundle("config", Messages.get("stepup.change_settings"), out)) {
                return;
            }
            if ("recording".equals(section) && data.optBoolean("audioEnabled", false)
                    && !mayRecordCabinAudio(out)) {
                return;
            }
            if ("surveillance".equals(section) && SurveillanceApiHandler.mayTurnSentryOff(data)
                    && !StepUpGate.requireBundle("config", Messages.get("stepup.turn_off_sentry"), out)) {
                return;
            }
            // The retention limits and the SD cleaner settings their own routes ask for.
            String retention = "storage".equals(section) ? "stepup.delete_recordings"
                    : "externalCleanup".equals(section) ? "stepup.delete_old_dashcam_files" : null;
            if (retention != null && !StepUpGate.requireBundle("storage", Messages.get(retention), out)) {
                return;
            }
            // Collect first: removing during keys() iteration would throw.
            java.util.List<String> internalKeys = new java.util.ArrayList<>();
            java.util.Iterator<String> dataKeys = data.keys();
            while (dataKeys.hasNext()) {
                String k = dataKeys.next();
                if (k.startsWith("__overdrive")) internalKeys.add(k);
            }
            for (String k : internalKeys) data.remove(k);
            // The device secret is the daemon's to keep; no request writes it.
            if ("auth".equals(section)) {
                data.remove("deviceSecret");
                data.remove("handedOff");
            }
            // Nor a credential, the server it's sent to, or any ENC: value. updateSection merges,
            // so the stored values survive and every other key in the request still writes.
            stripUnwritableKeys(section, data);

            // This is a GENERIC section writer, so without this it is a way straight around
            // the shell-execution gates in KeymapApiHandler.handleSaveConfig and
            // AutomationApiHandler.saveSettings — POST {"section":"keymap","data":
            // {"allowAdvanced":true}} would arm arbitrary shell from a tunnel. Drop only
            // those two keys when the caller isn't trusted: updateSection MERGES, so the
            // stored value survives and every other key in the request still writes. No
            // shipped client sets them here (the UI uses /api/keymap/config and
            // /api/automations/settings), so nothing legitimate loses a write.
            if (!HttpServer.canGrantShellAccess()) {
                // Shared helper, so the flag names live in exactly one place alongside the
                // other strip sites (backup import, SafeKeep restore) and cannot drift.
                com.overdrive.app.config.ConfigBackupService.stripShellGateKeys(section, data);
            }

            // Blind-spot speed bounds: REJECT out-of-range / non-numeric input rather
            // than persisting it. The daemon gate clamps defensively too, but silently
            // storing e.g. 900 would show "900" back in the UI while the gate treated it
            // as "no bound" — the setting would read armed and behave disarmed. An
            // INVERTED pair (min > max) is an unsatisfiable window that would hide the
            // card forever, so it's a validation error, not a value to store.
            //
            // Validated INSIDE the config file lock, and the write nested in the same
            // lock: validateBsSpeedWindow resolves a bound the request omits from the
            // PERSISTED sibling (updateSection merges), so a check outside the lock is a
            // TOCTOU — two concurrent single-key POSTs ({min:90} and {max:30}) would each
            // validate against the stored 0 and together commit an inverted window. The
            // lock is per-thread reentrant, so updateSection's own acquire just nests.
            boolean ok;
            if ("roadSense".equals(section)
                    && (data.has("warnAudioVolume")
                    || data.has("warnAudioVolumeWriter")
                    || data.has("warnAudioVolumeSequence"))) {
                final String[] err = new String[1];
                ok = com.overdrive.app.config.UnifiedConfigManager.runUnderConfigLock(() -> {
                    try {
                        err[0] = validateRoadSenseAudioSettings(data);
                    } catch (Exception e) {
                        err[0] = "Invalid RoadSense chime volume settings";
                    }
                    if (err[0] != null) return false;
                    if (data.has("warnAudioVolumeWriter")) {
                        String writer = data.optString("warnAudioVolumeWriter", "");
                        long sequence = data.optLong("warnAudioVolumeSequence", 0L);
                        data.remove("warnAudioVolumeWriter");
                        data.remove("warnAudioVolumeSequence");
                        synchronized (roadSenseVolumeSequences) {
                            Long previous = roadSenseVolumeSequences.get(writer);
                            // A duplicate/older request from this page is a successful
                            // no-op: its newer request already carried the intended value.
                            if (previous != null && sequence <= previous) return true;
                            boolean saved = com.overdrive.app.config.UnifiedConfigManager
                                    .updateSection(section, data);
                            if (saved) rememberRoadSenseVolumeSequence(writer, sequence);
                            return saved;
                        }
                    }
                    return com.overdrive.app.config.UnifiedConfigManager
                            .updateSection(section, data);
                });
                if (err[0] != null) {
                    HttpResponse.sendJsonError(out, err[0]);
                    return;
                }
            } else if ("blindspot".equals(section)
                    && (data.has("minSpeedKmh") || data.has("maxSpeedKmh"))) {
                final String[] err = new String[1];
                ok = com.overdrive.app.config.UnifiedConfigManager.runUnderConfigLock(() -> {
                    err[0] = validateBsSpeedWindow(data);
                    if (err[0] != null) return false;
                    return com.overdrive.app.config.UnifiedConfigManager.updateSection(section, data);
                });
                if (err[0] != null) {
                    HttpResponse.sendJsonError(out, err[0]);
                    return;
                }
            } else {
                // Route through UnifiedConfigManager so the in-memory cache stays
                // consistent and registered listeners fire. The previous direct
                // file-read/merge/write bypassed the cache: any other writer
                // (StorageManager, ExternalStorageCleaner) within the same mtime
                // second could merge into a stale cache and clobber this section.
                ok = com.overdrive.app.config.UnifiedConfigManager.updateSection(section, data);
            }
            if (!ok) {
                CameraDaemon.log("Config section " + section + " not saved: updateSection returned false");
                HttpResponse.sendJsonError(out, Messages.get("errors.quality_config_section_save_failed"));
                return;
            }

            // Push live changes to the running subsystems for sections that
            // have stateful runtime consumers. UnifiedConfigManager.updateSection
            // persists the value but doesn't itself notify in-process consumers
            // — without this dispatch the user's slider sits in the file while
            // the running encoder/controller keeps using the old value until
            // the next ACC cycle.
            if ("proximityGuard".equals(section)) {
                try {
                    com.overdrive.app.recording.RecordingModeManager rmm =
                        CameraDaemon.getRecordingModeManager();
                    if (rmm != null) {
                        rmm.reloadConfig();
                    }
                } catch (Exception e) {
                    CameraDaemon.log("proximityGuard reloadConfig dispatch failed: " + e.getMessage());
                }
            }

            // Blind-spot display-target flip arrives here via the web UI's unified
            // POST (section "blindspot", {target}). Without a live retarget the new
            // target only takes effect on the next enable — and a cluster→head_unit
            // flip would leave the OEM projection (gauges blanked) up until then.
            // retargetBlindSpot() forceReloads, re-reads target, and force-closes any
            // open cluster projection when leaving the cluster (restoring gauges
            // immediately). This covers browser/tunnel clients that have no
            // AndroidBridge and never hit /api/bs/target. No-op when target absent.
            if ("blindspot".equals(section) && data.has("target")) {
                try {
                    com.overdrive.app.surveillance.GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
                    if (p != null && p.isBlindSpotEnabled()) {
                        p.retargetBlindSpot();
                    }
                } catch (Exception e) {
                    CameraDaemon.log("blindspot target retarget dispatch failed: " + e.getMessage());
                }
            }
            // A blind-spot merge-mode change (both/side/rear) must take effect live.
            // The value is already persisted by updateSection above; push it to the
            // running BS scaler so the on-screen view switches without an ACC cycle.
            // No-op when the lane isn't up (next enable re-applies it via
            // applyBlindSpotCalibration). Covers no-bridge (tunnel/browser) clients.
            if ("blindspot".equals(section) && data.has("mergeMode")) {
                try {
                    com.overdrive.app.surveillance.GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
                    if (p != null) {
                        String mode = data.optString("mergeMode", "both");
                        int code = "side".equals(mode) ? 1 : ("rear".equals(mode) ? 2 : 0);
                        p.setBlindSpotMergeMode(code);
                        // Rotation is gated to the single-view modes, so a merge-mode
                        // flip to/from "both" changes whether the stored angle applies.
                        // Re-resolve geometry so the card rotates (side/rear) or snaps
                        // back upright (both) live.
                        p.refreshBlindSpotRotation();
                    }
                } catch (Exception e) {
                    CameraDaemon.log("blindspot merge-mode dispatch failed: " + e.getMessage());
                }
            }
            // A blind-spot card-rotation change must take effect live. The value is a
            // fixed quarter turn (0/90/180/270), one of the free-angle presets (40/310,
            // which carry a whole framing), or "auto" (direction-of-travel); the
            // base angle for "auto" is the sibling "rotationBase". Only honoured for
            // single-view modes (the daemon gates it); persisted by updateSection
            // above, then re-resolved onto the running GL scaler (vertex-shader output
            // rotation — the SurfaceControl layer stays at identity, issue #164) here.
            // A rotationBase edit is also refreshed so an "auto" card re-orients live.
            // PER-SIDE: rotationLeft/rotationRight + rotationBaseLeft/rotationBaseRight
            // edits must refresh too — resolveBsRotation reads the current view's key,
            // so a right-side rotation change lands live while a right turn is active.
            // No-op when the lane isn't up (next enable re-applies it).
            if ("blindspot".equals(section) && (data.has("rotation") || data.has("rotationBase")
                    || data.has("rotationLeft") || data.has("rotationRight")
                    || data.has("rotationBaseLeft") || data.has("rotationBaseRight")
                    || hasBsFramingKey(data))) {
                try {
                    com.overdrive.app.surveillance.GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
                    if (p != null) p.refreshBlindSpotRotation();
                } catch (Exception e) {
                    CameraDaemon.log("blindspot rotation dispatch failed: " + e.getMessage());
                }
            }
            // A cluster-layout (size-profile) change must take effect live: force the
            // open projection closed (the close restores BYD's view in the new profile,
            // onClusterProjectionReady then re-resolves the layerStack + geometry). With
            // nothing projected, BYD's view changes at once.
            if ("blindspot".equals(section) && data.has("clusterSizeProfile")) {
                try {
                    com.overdrive.app.surveillance.GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
                    if (p != null) p.relayoutCluster();
                    com.overdrive.app.surveillance.ClusterProjectionController.onSizeSaved();
                } catch (Exception e) {
                    CameraDaemon.log("blindspot relayout dispatch failed: " + e.getMessage());
                }
            }
            // A blind-spot FISHEYE (lens-dewarp) change must take effect live. Separate
            // knob from recording.rectifyStrength; only shapes the single-camera
            // (side/rear) passthrough. Persisted above; push to the running scalers.
            if ("blindspot".equals(section) && data.has("rectifyStrength")) {
                try {
                    com.overdrive.app.surveillance.GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
                    if (p != null) p.setBlindSpotRectifyStrength(data.optInt("rectifyStrength", 0));
                } catch (Exception e) {
                    CameraDaemon.log("blindspot fisheye dispatch failed: " + e.getMessage());
                }
            }
            // A blind-spot GEOMETRY change (size%/corner, incl. the per-side
            // cornerLeft/cornerRight) must take effect live. The preset is persisted by
            // updateSection above; re-resolve the card rect from the live panel + the
            // current view's per-side corner and re-place it. refreshBlindSpotRotation()
            // re-runs resolveBsGeometry() (which picks the side's corner via
            // resolveBsCorner) and re-applies the rect when shown — no ACC cycle needed.
            // Covers no-bridge (tunnel/browser) clients. No-op when the lane isn't up.
            if ("blindspot".equals(section) && (data.has("geometry") || data.has("geometryCluster"))) {
                try {
                    com.overdrive.app.surveillance.GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
                    if (p != null) p.refreshBlindSpotRotation();
                } catch (Exception e) {
                    CameraDaemon.log("blindspot geometry dispatch failed: " + e.getMessage());
                }
            }
            // A blind-spot ENABLE flip must take effect live for NO-BRIDGE clients
            // (tunnel/browser). The in-app head-unit path POSTs /api/bs/enable|disable
            // via AndroidBridge, but road-sense.js _bsSyncNative() no-ops without the
            // bridge — and the native SurfaceControl BS lane has no daemon-side
            // disable poller (the self-heal ticker only ARMS). So a tunnel toggle would
            // otherwise leave the lane armed (enabled=false but lane still up) on
            // disable, or un-armed on enable, until a reboot. Drive the same
            // arm/disarm + camera-profile reconcile the bridge path uses. The flag was
            // already persisted by updateSection above, so isBlindSpotEnabled() reads
            // fresh in-daemon.
            if ("blindspot".equals(section) && data.has("enabled")) {
                try {
                    com.overdrive.app.surveillance.GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
                    boolean enabledNow = data.optBoolean("enabled", false);
                    if (p != null) {
                        if (enabledNow) {
                            // Arm via the daemon resolver (idempotent; no-op if already armed).
                            com.overdrive.app.server.StreamingApiHandler.resolveBlindSpotLifecycle();
                        } else {
                            p.disableBlindSpot();
                        }
                    }
                    // Reconcile the camera profile either way: an enable that made BS
                    // the sole consumer should drop to the BS-only profile; a disable
                    // that removed the sole consumer should restore the no-owner
                    // baseline (else the camera is stranded at lane-OFF/~1fps).
                    com.overdrive.app.recording.RecordingModeManager rmm =
                        CameraDaemon.getRecordingModeManager();
                    if (rmm != null) rmm.onPipelineStartedExternally();
                } catch (Exception e) {
                    CameraDaemon.log("blindspot enable dispatch failed: " + e.getMessage());
                }
            }

            if (com.overdrive.app.camera.rearview.ReverseRearViewConfig.SECTION.equals(section)) {
                com.overdrive.app.camera.rearview.ReverseRearView.sync();
            }

            // Low-power-while-parked toggle (camera.surveillanceIdleThrottle): the
            // flag is already persisted by updateSection above, so desiredCameraState()
            // reads it fresh. Push a reconcile so the idle throttle takes effect (or
            // lifts) promptly rather than waiting for the 30s resync tick or the next
            // ACC cycle. No-op if the pipeline isn't up / not in surveillance mode.
            if ("camera".equals(section) && data.has("surveillanceIdleThrottle")) {
                try {
                    com.overdrive.app.recording.RecordingModeManager rmm =
                        CameraDaemon.getRecordingModeManager();
                    if (rmm != null) rmm.onSurveillanceActivityChanged();
                } catch (Exception e) {
                    CameraDaemon.log("camera idle-throttle reconcile dispatch failed: " + e.getMessage());
                }
            }
            // OEM idle throttle (oemDashcam.idleThrottleWhenParked): re-resolve the
            // OEM axis profile so the encode draw-stride is (re)applied/lifted live
            // while parked, rather than only on the next start/ACC edge. No-op when
            // the OEM pipeline isn't up.
            if ("oemDashcam".equals(section) && data.has("idleThrottleWhenParked")) {
                try {
                    com.overdrive.app.camera.OemDashcamPipeline oem =
                        CameraDaemon.getOemDashcamPipeline();
                    if (oem != null) oem.reapplyAxisProfileFromUcm();
                } catch (Exception e) {
                    CameraDaemon.log("oem idle-throttle reapply dispatch failed: " + e.getMessage());
                }
            }
            // Cluster speed badge switch (Projection screen + RoadSense): show/hide it on an open projection now.
            if ("surveillance".equals(section)
                    && data.has(com.overdrive.app.surveillance.ClusterSpeedOverlay.CONFIG_KEY)) {
                try {
                    com.overdrive.app.surveillance.ClusterSpeedOverlay.onEnabledChanged();
                } catch (Exception e) {
                    CameraDaemon.log("cluster speed overlay dispatch failed: " + e.getMessage());
                }
            }

            CameraDaemon.log("Unified config section '" + section + "' updated");

            JSONObject response = new JSONObject();
            response.put("success", true);
            response.put("section", section);
            response.put("message", Messages.get("messages.quality_config_section_updated"));

            HttpResponse.sendJson(out, response.toString());

        } catch (Exception e) {
            CameraDaemon.log("Error updating unified config: " + e.getMessage());
            HttpResponse.sendJsonError(out, e.getMessage());
        }
    }

    /**
     * Validate a blind-spot speed-window delta. Returns an error string to reject
     * the whole POST, or null when the values are storable.
     *
     * <p>Both bounds are whole km/h in 0..{@code BS_SPEED_MAX_KMH}, where 0 means "no
     * bound on that end". Non-integers and out-of-range values are rejected outright
     * rather than clamped, so the UI can never show a number the gate doesn't honor.
     *
     * <p>CROSS-KEY: {@code updateSection} MERGES the delta into the persisted section,
     * so a POST carrying only {@code maxSpeedKmh} still has to be checked against the
     * STORED {@code minSpeedKmh} — otherwise "set max=20" against a stored min=60
     * would commit an inverted, unsatisfiable window that hides the card forever.
     * Resolve each missing side from the persisted config before comparing.
     *
     * <p>MUST be called while holding the config file lock (see the call site): the
     * cross-key read below is only sound if no peer write can land between it and the
     * merge. Equal bounds are ALLOWED — min==max is a coherent (if narrow) window.
     */
    private static String validateBsSpeedWindow(JSONObject data) {
        final int cap = com.overdrive.app.config.UnifiedConfigManager.BS_SPEED_MAX_KMH;
        // forceReload for an under-lock read: the sibling bound may have been written by
        // the app/web UID, and the mtime-gated cache could otherwise serve it stale.
        com.overdrive.app.config.UnifiedConfigManager.forceReload();
        org.json.JSONObject stored = com.overdrive.app.config.UnifiedConfigManager.getBlindSpot();
        int[] bounds = new int[2];
        String[] keys = { "minSpeedKmh", "maxSpeedKmh" };
        for (int i = 0; i < keys.length; i++) {
            if (data.has(keys[i])) {
                Object raw = data.opt(keys[i]);
                // Reject a fractional/garbage value instead of truncating it silently.
                if (!(raw instanceof Number) || ((Number) raw).doubleValue() != ((Number) raw).intValue()) {
                    return Messages.get("errors.bs_speed_range", "0", String.valueOf(cap));
                }
                int v = ((Number) raw).intValue();
                if (v < 0 || v > cap) {
                    return Messages.get("errors.bs_speed_range", "0", String.valueOf(cap));
                }
                bounds[i] = v;
                // Normalise the value we accepted back into the delta so the merge
                // persists a plain int: an integral double (30.0) would otherwise be
                // stored verbatim. Both readers coerce it, so this is only about not
                // writing odd literals into the config file.
                try { data.put(keys[i], v); } catch (Exception ignored) {}
            } else {
                bounds[i] = com.overdrive.app.config.UnifiedConfigManager
                    .clampBsSpeedBound(stored.optInt(keys[i], 0));
            }
        }
        // 0 disarms an end, so only a both-armed pair can be inverted.
        if (bounds[0] > 0 && bounds[1] > 0 && bounds[0] > bounds[1]) {
            return Messages.get("errors.bs_speed_order");
        }
        return null;
    }

    /** True when a blindspot write carries a per-side 40°/310° framing adjustment. */
    private static boolean hasBsFramingKey(JSONObject data) {
        java.util.Iterator<String> keys = data.keys();
        while (keys.hasNext()) {
            if (keys.next().startsWith("framing")) return true;
        }
        return false;
    }

    /**
     * Validate and canonicalize RoadSense audio values before updateSection persists
     * them. Package-visible for focused JVM tests of the unified-settings boundary.
     */
    static String validateRoadSenseAudioSettings(JSONObject data) throws Exception {
        if (data == null) return null;
        boolean hasVolume = data.has("warnAudioVolume");
        boolean hasWriter = data.has("warnAudioVolumeWriter");
        boolean hasSequence = data.has("warnAudioVolumeSequence");
        if (!hasVolume) {
            return (hasWriter || hasSequence)
                    ? "RoadSense chime volume sequencing requires a volume"
                    : null;
        }
        Integer volume = com.overdrive.app.roadsense.config.RoadSenseChimeLevels
                .validatedMasterPercent(data.opt("warnAudioVolume"));
        if (volume == null) {
            return "RoadSense chime volume must be a whole number from 10 to 100";
        }
        // Store one canonical JSON type even when a client sent an integral double.
        data.put("warnAudioVolume", volume);
        if (hasWriter != hasSequence) {
            return "RoadSense chime volume writer and sequence must be provided together";
        }
        if (hasWriter) {
            if (data.length() != 3) {
                return "Sequenced RoadSense chime volume updates cannot include other settings";
            }
            Object rawWriter = data.opt("warnAudioVolumeWriter");
            if (!(rawWriter instanceof String)
                    || !((String) rawWriter).matches("[0-9a-f]{32}")) {
                return "RoadSense chime volume writer is invalid";
            }
            Object rawSequence = data.opt("warnAudioVolumeSequence");
            if (!(rawSequence instanceof Number)) {
                return "RoadSense chime volume sequence must be a positive integer";
            }
            Number number = (Number) rawSequence;
            double value = number.doubleValue();
            long integer = number.longValue();
            if (!Double.isFinite(value)
                    || value != (double) integer
                    || integer < 1L
                    || integer > 9_007_199_254_740_991L) {
                return "RoadSense chime volume sequence must be a positive integer";
            }
            data.put("warnAudioVolumeSequence", integer);
        }
        return null;
    }

    private static void rememberRoadSenseVolumeSequence(String writer, long sequence) {
        roadSenseVolumeSequences.remove(writer);
        roadSenseVolumeSequences.put(writer, sequence);
        while (roadSenseVolumeSequences.size() > MAX_ROAD_SENSE_VOLUME_WRITERS) {
            String eldest = roadSenseVolumeSequences.keySet().iterator().next();
            roadSenseVolumeSequences.remove(eldest);
        }
    }

    /** Per-tier bitrate, size and perceptual-equivalent table at {@code fps}. */
    private static JSONObject buildQualityOptions(
            com.overdrive.app.surveillance.GpuPipelineConfig.VideoCodec codec, int fps)
            throws org.json.JSONException {
        JSONObject qualityInfo = new JSONObject();
        for (com.overdrive.app.surveillance.GpuPipelineConfig.RecordingQuality q :
                com.overdrive.app.surveillance.GpuPipelineConfig.RecordingQuality.values()) {
            JSONObject entry = new JSONObject();
            int br = q.getBitrateForCodec(codec, fps);
            entry.put("displayName", q.displayName);
            entry.put("bitrateBps", br);
            entry.put("bitrateMbps", Math.round(br / 100_000.0) / 10.0);
            entry.put("mbPerMinute", Math.round(q.estimateMbPerMinute(codec, fps) * 10) / 10.0);
            entry.put("gbPerHour", Math.round(q.estimateMbPerHour(codec, fps) / 102.4) / 10.0);
            // Approximate — native resolution is fixed at 2560×1920 regardless of tier.
            entry.put("qualityEquivalent", q.getQualityEquivalent(codec, fps));
            qualityInfo.put(q.name(), entry);
        }
        return qualityInfo;
    }

    private static void sendQualitySettings(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        response.put("success", true);
        
        // Read from unified config for cross-UID sync
        String currentCodec = recordingCodec;
        String currentStreamQuality = StreamingApiHandler.getStreamingQuality();
        long lastModified = System.currentTimeMillis();
        
        try {
            File unifiedFile = new File(UNIFIED_CONFIG_FILE);
            if (RemovableStorageFs.exists(unifiedFile)) {
                lastModified = RemovableStorageFs.lastModified(unifiedFile);
                
                JSONObject unified = readSettingsFile(unifiedFile);
                
                JSONObject recording = unified.optJSONObject("recording");
                if (recording != null) {
                    String fileCodec = recording.optString("codec", "");
                    if (fileCodec.equals("H264") || fileCodec.equals("H265")) {
                        currentCodec = fileCodec;
                        recordingCodec = fileCodec;
                    }

                    // Canonical tier first (recordingQuality → quality), then
                    // migrate legacy `bitrate` LOW/MEDIUM/HIGH as a final fallback.
                    // Old `quality` values (LOW/REDUCED/NORMAL) collapse to STANDARD.
                    String fileTier = recording.optString("recordingQuality",
                        recording.optString("quality", ""));
                    if (isKnownTier(fileTier)) {
                        recordingQuality = fileTier;
                        recordingBitrate = fileTier;
                    } else if (recording.has("bitrate")) {
                        String fileBitrate = recording.optString("bitrate", "").toUpperCase(Locale.ROOT);
                        String tier = legacyBitrateTier(fileBitrate, "");
                        if (!tier.isEmpty()) {
                            recordingQuality = tier;
                            recordingBitrate = tier;
                        }
                    } else if (!fileTier.isEmpty()) {
                        recordingQuality = "STANDARD";
                        recordingBitrate = "STANDARD";
                    }
                }
                
                JSONObject streaming = unified.optJSONObject("streaming");
                if (streaming != null) {
                    String fileStreamQuality = streaming.optString("quality", "");
                    if (!fileStreamQuality.isEmpty()) {
                        currentStreamQuality = fileStreamQuality;
                        StreamingApiHandler.setStreamingQuality(fileStreamQuality);
                    }
                }
            }
        } catch (Exception e) {
            CameraDaemon.log("sendQualitySettings: Could not read unified config: " + e.getMessage());
        }
        
        // Single user-facing recording quality tier. Bundles bitrate +
        // perceptual expectation. FPS and codec stay independent.
        // Migrate any legacy LOW/REDUCED/NORMAL value silently to STANDARD.
        String tierFromConfig;
        try {
            org.json.JSONObject recCfg = com.overdrive.app.config.UnifiedConfigManager
                .loadConfig().optJSONObject("recording");
            tierFromConfig = recCfg != null ? recCfg.optString("recordingQuality", null) : null;
        } catch (Exception e) {
            tierFromConfig = null;
        }
        com.overdrive.app.surveillance.GpuPipelineConfig.RecordingQuality activeTier =
            com.overdrive.app.surveillance.GpuPipelineConfig.RecordingQuality.fromString(tierFromConfig);

        response.put("recordingQuality", activeTier.name());
        response.put("streamingQuality", currentStreamQuality);
        response.put("recordingCodec", currentCodec);
        response.put("lastModified", lastModified);

        // ACC-off SURVEILLANCE quality tier — independent of the ACC-on
        // recordingQuality above. Resolved from recording.surveillanceQuality,
        // falling back to the ACC-on tier when unset (pre-split config) so the
        // UI shows the same value both knobs would have shared before.
        String survTierFromConfig;
        try {
            org.json.JSONObject recCfg = com.overdrive.app.config.UnifiedConfigManager
                .loadConfig().optJSONObject("recording");
            survTierFromConfig = recCfg != null
                ? recCfg.optString("surveillanceQuality",
                    recCfg.optString("recordingQuality", null))
                : null;
        } catch (Exception e) {
            survTierFromConfig = null;
        }
        com.overdrive.app.surveillance.GpuPipelineConfig.RecordingQuality survTier =
            com.overdrive.app.surveillance.GpuPipelineConfig.RecordingQuality.fromString(survTierFromConfig);
        response.put("surveillanceQuality", survTier.name());

        // Camera FPS setting
        int currentFps = 15;
        int currentSurveillanceFps = 15;
        try {
            org.json.JSONObject cameraConfig = com.overdrive.app.config.UnifiedConfigManager
                .loadConfig().optJSONObject("camera");
            if (cameraConfig != null) {
                currentFps = cameraConfig.optInt("targetFps", 15);
                // Surveillance fps falls back to the ACC-on fps when unset.
                currentSurveillanceFps = cameraConfig.optInt("surveillanceTargetFps", currentFps);
            }
        } catch (Exception e) { /* use default */ }
        response.put("cameraFps", currentFps);
        response.put("surveillanceCameraFps", currentSurveillanceFps);

        // Shared clip segment length (minutes) — same key both axes read.
        try {
            response.put("segmentDurationMinutes",
                com.overdrive.app.config.UnifiedConfigManager.getSegmentDurationMinutes());
        } catch (Exception ignored) {
            response.put("segmentDurationMinutes",
                com.overdrive.app.util.Constants.SEGMENT_DURATION_MINUTES);
        }

        // Surface measured FPS so the UI can show actualFps when HAL clamps
        // below requested (e.g., user picks 30, HAL emits ~26 panoramic on
        // this device). 0 means "not measured yet" — the renderLoop only
        // updates this every 2 minutes.
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                CameraDaemon.getGpuPipeline();
            float measured = (pipeline != null && pipeline.getCamera() != null)
                ? pipeline.getCamera().getMeasuredFps() : 0f;
            if (measured > 0f) {
                response.put("cameraFpsActual", Math.round(measured * 10) / 10.0);
                // Compare with the rate the camera is running now: parked it is the
                // surveillance rate, not the drive setting (#545).
                int requested = pipeline.getCamera().getTargetFps();
                if (requested <= 0) requested = currentFps;
                if (Math.abs(measured - requested) > 1.5f) {
                    // The web formats the note from these numbers; the sentence is its English fallback.
                    response.put("cameraFpsRequested", requested);
                    response.put("cameraFpsClampNote",
                        "HAL emitting at ~" + Math.round(measured)
                            + " fps (requested " + requested + ")");
                }
            }
        } catch (Exception ignored) {}

        // Recording quality tiers — single user-facing knob.
        // Includes per-tier bitrate (resolved against current codec and fps) and
        // size estimate so the UI can show "X MB/min, ~Y GB/hour".
        com.overdrive.app.surveillance.GpuPipelineConfig.VideoCodec codecForEstimate =
            "H265".equalsIgnoreCase(currentCodec)
                ? com.overdrive.app.surveillance.GpuPipelineConfig.VideoCodec.H265
                : com.overdrive.app.surveillance.GpuPipelineConfig.VideoCodec.H264;

        response.put("recordingQualityOptions", buildQualityOptions(codecForEstimate, currentFps));
        // Bitrate scales with fps, so the parked picker needs its own table.
        response.put("surveillanceQualityOptions",
            buildQualityOptions(codecForEstimate, currentSurveillanceFps));
        // One table per selectable fps so both pickers can preview an unsaved fps.
        JSONObject optionsByFps = new JSONObject();
        for (int f : new int[] {10, 15, 20, 25, 30, currentFps, currentSurveillanceFps}) {
            String key = String.valueOf(f);
            if (!optionsByFps.has(key)) {
                optionsByFps.put(key, buildQualityOptions(codecForEstimate, f));
            }
        }
        response.put("qualityOptionsByFps", optionsByFps);
        response.put("nativeResolution", "2560×1920 mosaic · 4 × 1280×960 cameras");

        // Currently-active size estimate so the UI can render
        // "uses ~X GB/hour at your current settings" without iterating the
        // options dict. Recomputed from active tier + active codec each call.
        JSONObject activeEstimate = new JSONObject();
        double mbPerMin = activeTier.estimateMbPerMinute(codecForEstimate, currentFps);
        activeEstimate.put("bitrateMbps", Math.round(activeTier.getBitrateForCodec(codecForEstimate, currentFps) / 100_000.0) / 10.0);
        activeEstimate.put("mbPerMinute", Math.round(mbPerMin * 10) / 10.0);
        activeEstimate.put("mbPer2Min", Math.round(mbPerMin * 2 * 10) / 10.0);
        activeEstimate.put("gbPerHour", Math.round(mbPerMin * 60 / 102.4) / 10.0);
        // Minutes of recording per 1 GB of storage — easier to reason about
        // for a parked surveillance session than fractional GB/hr numbers.
        if (mbPerMin > 0) {
            activeEstimate.put("minutesPerGb", Math.round(1024.0 / mbPerMin));
        }
        activeEstimate.put("qualityEquivalent", activeTier.getQualityEquivalent(codecForEstimate, currentFps));
        response.put("activeRecordingEstimate", activeEstimate);

        // OEM Dashcam concurrency surface — gives the UI everything it needs
        // to render the simultaneous-recording capability badge + bitrate
        // budget slider:
        //
        //   oemDashcamCameraId       resolved AVMCamera id (-1 = unconfigured)
        //   concurrentAvmSupported   -1 unprobed / 0 single-client / 1 dual
        //   bitrateBudget            current combined cap (bps)
        //   panoBitrateBps           pano's resolved bitrate at active tier+codec
        //   oemHeadroomBps           remaining for OEM after pano (≥2M floor)
        try {
            JSONObject oem = new JSONObject();
            int oemId = com.overdrive.app.config.UnifiedConfigManager.resolveOemDashcamId();
            JSONObject cam = com.overdrive.app.config.UnifiedConfigManager
                .loadConfig().optJSONObject("camera");
            int concurrent = cam == null ? -1 : cam.optInt("concurrentAvmSupported", -1);
            int budget = com.overdrive.app.config.UnifiedConfigManager
                .getOemDashcam().optInt("bitrateBudget", 10_000_000);
            int panoBps = activeTier.getBitrateForCodec(codecForEstimate, currentFps);
            int headroom = Math.max(2_000_000, budget - panoBps);
            oem.put("oemDashcamCameraId", oemId);
            oem.put("concurrentAvmSupported", concurrent);
            // The dual-camera check never runs in Camera2 mode (ConcurrentAvmProbe.runIfNeeded).
            oem.put("concurrentAvmProbeAvailable",
                !com.overdrive.app.camera.camera2.Camera2Platform.isSelected());
            oem.put("bitrateBudget", budget);
            oem.put("panoBitrateBps", panoBps);
            oem.put("oemHeadroomBps", headroom);
            // Echo the OEM-specific quality slot so a future OEM picker can
            // round-trip its own state (Round-3 audit: GET was missing these).
            // Falls back to legacy recording.* keys if the OEM slot is empty
            // — same precedence as OemDashcamPipeline.applyRecordingConfigFromUcm.
            JSONObject oemCfg = com.overdrive.app.config.UnifiedConfigManager.getOemDashcam();
            JSONObject recCfg = com.overdrive.app.config.UnifiedConfigManager.getRecording();
            oem.put("recordingQuality", oemCfg.has("recordingQuality")
                ? oemCfg.optString("recordingQuality", "STANDARD")
                : recCfg.optString("recordingQuality", "STANDARD"));
            oem.put("codec", oemCfg.has("codec")
                ? oemCfg.optString("codec", "H264")
                : recCfg.optString("codec", "H264"));
            oem.put("fps", oemCfg.has("fps")
                ? oemCfg.optInt("fps", 30)
                : recCfg.optInt("fps", 30));
            // Surface whether the OEM slot DIVERGES from pano. The R2 mirror
            // writes populate oemDashcam.* on every pano POST, so a bare
            // `oemCfg.has("recordingQuality")` returns true after the user's
            // first quality save even when OEM matches pano — the UI would
            // show a "Custom" badge for an install that's actually
            // pano-linked. Compare values to render the badge correctly.
            String oemQ = oemCfg.optString("recordingQuality", "");
            String panoQ = recCfg.optString("recordingQuality", "");
            String oemC = oemCfg.optString("codec", "");
            String panoC = recCfg.optString("codec", "");
            int oemF = oemCfg.optInt("fps", -1);
            int panoF = recCfg.optInt("fps", -1);
            boolean diverged = (oemCfg.has("recordingQuality") && !oemQ.equalsIgnoreCase(panoQ))
                || (oemCfg.has("codec") && !oemC.equalsIgnoreCase(panoC))
                || (oemCfg.has("fps") && oemF != panoF);
            oem.put("hasOwnQuality", diverged);
            com.overdrive.app.camera.OemDashcamPipeline liveOem = CameraDaemon.getOemDashcamPipeline();
            boolean combinedReady = oemId >= 0 && concurrent == 1
                && liveOem != null && liveOem.getCameraId() == oemId
                && liveOem.isRouteReady() && liveOem.hasRecentFrame(5000L);
            oem.put("combinedViewAvailable", combinedReady);
            response.put("oemDashcam", oem);
        } catch (Exception ignored) {}
        
        // Add codec info for UI
        JSONObject codecInfo = new JSONObject();
        codecInfo.put("H264", "H.264/AVC (Compatible)");
        codecInfo.put("H265", "H.265/HEVC (50% smaller)");
        response.put("codecOptions", codecInfo);

        // Advisory hardware capabilities for the shared panoramic recording codec.
        appendCodecAvailability(response, currentFps, currentSurveillanceFps, activeTier, survTier);

        // Add FPS options for UI. Range 10..30 — clamped server-side by
        // GpuSurveillancePipeline.applyFpsChange. The HAL on this device
        // tops out around 26 fps panoramic, so 30 will clamp gracefully.
        JSONObject fpsInfo = new JSONObject();
        fpsInfo.put("10", "10 FPS (Low power)");
        fpsInfo.put("15", "15 FPS (Balanced)");
        fpsInfo.put("20", "20 FPS (Smooth)");
        fpsInfo.put("25", "25 FPS (High motion)");
        fpsInfo.put("30", "30 FPS (Max — HAL ceiling ~26)");
        response.put("fpsOptions", fpsInfo);
        
        HttpResponse.sendJson(out, response.toString());
    }

    private static void appendCodecAvailability(JSONObject response, int driveFps, int parkedFps,
            RecordingQuality driveTier, RecordingQuality parkedTier) throws Exception {
        RecordingCodecAvailability.Result result = RecordingCodecAvailability.Result.UNKNOWN;
        try {
            GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
            int width;
            int height;
            if (pipeline != null) {
                width = pipeline.getEncoderWidth();
                height = pipeline.getEncoderHeight();
            } else {
                int[] geometry = GpuPipelineFactory.resolveEncoderGeometry(
                        CameraConfigResolver.resolve().getProfile(),
                        CameraConfigResolver.isPassiveApaModeEnabled());
                width = geometry[0];
                height = geometry[1];
            }
            int override = pipeline == null ? 0 : pipeline.getConfig().getCustomBitrate();
            HardwareEventRecorderGpu live = pipeline == null ? null : pipeline.getRecordingEncoder();
            String mime = live == null ? null : live.getActiveOutputMimeType();
            String name = mime == null ? null : live.getActiveEncoderName();
            result = RecordingCodecAvailability.get(width, height, driveFps, parkedFps,
                    driveTier, parkedTier, override, mime, name);
            String runtimeCodec = VideoCodec.H264.mimeType.equals(mime) ? "H264"
                    : VideoCodec.H265.mimeType.equals(mime) ? "H265" : null;
            JSONObject runtime = new JSONObject()
                    .put("codec", runtimeCodec == null ? JSONObject.NULL : runtimeCodec)
                    .put("hevcFallback", "H264".equals(runtimeCodec) && live.hasHevcFallback());
            if (runtimeCodec != null) {
                runtime.put("encoderName", name == null ? JSONObject.NULL : name)
                        .put("bitrate", live.getBitrate()).put("fps", live.getFps());
            }
            response.put("recordingCodecRuntime", runtime);
            response.put("codecAvailabilityContext", new JSONObject()
                    .put("width", width).put("height", height)
                    .put("driveFps", driveFps).put("parkedFps", parkedFps)
                    .put("driveQuality", driveTier.name()).put("parkedQuality", parkedTier.name())
                    .put("customBitrate", override)
                    .put("H264DriveBitrate", RecordingCodecAvailability.bitrate(VideoCodec.H264, driveFps, driveTier, override))
                    .put("H264ParkedBitrate", RecordingCodecAvailability.bitrate(VideoCodec.H264, parkedFps, parkedTier, override))
                    .put("H265DriveBitrate", RecordingCodecAvailability.bitrate(VideoCodec.H265, driveFps, driveTier, override))
                    .put("H265ParkedBitrate", RecordingCodecAvailability.bitrate(VideoCodec.H265, parkedFps, parkedTier, override)));
        } catch (RuntimeException | LinkageError e) {
            CameraDaemon.log("Could not resolve recording encoder capabilities: " + e.getMessage());
        }
        response.put("codecAvailability", new JSONObject()
                .put("H264", result.h264 == null ? JSONObject.NULL : result.h264)
                .put("H265", result.h265 == null ? JSONObject.NULL : result.h265)
                .put("stale", result.stale));
    }

    // Quality and codec remain shared; only an explicit OEM override may set DVR FPS.
    static JSONObject buildOemQualityDelta(JSONObject settings, String pendingQuality,
            String pendingCodec) throws Exception {
        JSONObject oemDelta = new JSONObject();
        if (pendingQuality != null) oemDelta.put("recordingQuality", pendingQuality);
        if (pendingCodec != null)   oemDelta.put("codec", pendingCodec);
        // Explicit OEM overrides remain supported for API clients.
        JSONObject oemBlock = settings.optJSONObject("oemDashcam");
        if (oemBlock != null) {
            if (oemBlock.has("recordingQuality")) {
                String t = oemBlock.optString("recordingQuality", "").toUpperCase(Locale.ROOT);
                if (t.equals("ECONOMY") || t.equals("STANDARD")
                        || t.equals("HIGH") || t.equals("PREMIUM") || t.equals("MAX")) {
                    oemDelta.put("recordingQuality", t);
                }
            }
            if (oemBlock.has("codec")) {
                String c = oemBlock.optString("codec", "").toUpperCase(Locale.ROOT);
                if (c.equals("H264") || c.equals("H265")) oemDelta.put("codec", c);
            }
            if (oemBlock.has("fps")) {
                int f = oemBlock.optInt("fps", -1);
                if (f >= 10 && f <= 30) oemDelta.put("fps", f);
            }
        }
        return oemDelta;
    }

    private static void handleQualitySettingsPost(OutputStream out, String body) throws Exception {
        try {
            JSONObject settings = new JSONObject(body);

            // Tracks per-field rejections so the UI can surface "we kept the
            // old value for X" instead of silently treating an invalid input
            // as a successful save. Empty when everything was accepted.
            org.json.JSONArray rejected = new org.json.JSONArray();

            // ── Resolve & validate the three encoder-reconfig knobs first ────
            // (quality, codec, fps). They are routed through a single batched
            // pipeline call so the encoder reinits at most once and the
            // recording-resume runs at most once. Calling the per-knob
            // setters in sequence used to leave recording dead in the
            // multi-setting case: the second/third call observed
            // isRecording()==false (deferred start window after the first)
            // and skipped its restart.
            String pendingQuality = null;
            if (settings.has("recordingQuality")) {
                String tier = settings.getString("recordingQuality").toUpperCase(Locale.ROOT);
                if (isKnownTier(tier)) {
                    pendingQuality = tier;
                    recordingQuality = tier;
                    CameraDaemon.log("Recording quality set to: " + tier);
                } else {
                    CameraDaemon.log("Rejecting recordingQuality=" + tier
                        + " — must be one of ECONOMY/STANDARD/HIGH/PREMIUM/MAX");
                    rejected.put(new JSONObject()
                        .put("field", "recordingQuality").put("value", tier)
                        .put("reason", "invalid tier"));
                }
            }

            // Legacy `recordingBitrate` key (LOW/MEDIUM/HIGH) — translate
            // to the new tier system. UI should send `recordingQuality`
            // directly going forward; this branch only catches old clients.
            if (pendingQuality == null && settings.has("recordingBitrate")) {
                String legacy = settings.getString("recordingBitrate").toUpperCase(Locale.ROOT);
                String tier = legacyBitrateTier(legacy, "STANDARD");
                CameraDaemon.log("Legacy recordingBitrate=" + legacy + " → recordingQuality=" + tier);
                pendingQuality = tier;
                recordingQuality = tier;
            }

            String pendingCodec = null;
            if (settings.has("recordingCodec")) {
                String codec = settings.getString("recordingCodec").toUpperCase(Locale.ROOT);
                if (codec.equals("H264") || codec.equals("H265")) {
                    pendingCodec = codec;
                    recordingCodec = codec;
                    CameraDaemon.log("Recording codec set to: " + codec);
                } else {
                    CameraDaemon.log("Rejecting recordingCodec=" + codec + " — must be H264 or H265");
                    rejected.put(new JSONObject()
                        .put("field", "recordingCodec").put("value", codec)
                        .put("reason", "must be H264 or H265"));
                }
            }

            Integer pendingFps = null;
            if (settings.has("cameraFps")) {
                int fps = settings.getInt("cameraFps");
                if (fps < 10 || fps > 30) {
                    CameraDaemon.log("Rejecting cameraFps=" + fps + " — out of range [10..30]");
                    rejected.put(new JSONObject()
                        .put("field", "cameraFps").put("value", fps)
                        .put("reason", "out of range [10..30]"));
                } else {
                    pendingFps = fps;
                }
            }

            JSONObject oemDelta = buildOemQualityDelta(settings, pendingQuality, pendingCodec);
            // Follow reads camera.targetFps; fixed DVR FPS stays independent.
            boolean oemFollowsFps = pendingFps != null
                && com.overdrive.app.config.UnifiedConfigManager.isOemFpsFollow();
            if (oemDelta.length() > 0 || oemFollowsFps) {
                if (oemDelta.length() > 0) {
                    com.overdrive.app.config.UnifiedConfigManager.setOemDashcam(oemDelta);
                }
                // R8-A #16: forceReload so the upcoming OEM restart on
                // a different thread sees the new mtime-cached values.
                // Without this, the restart's applyRecordingConfigFromUcm
                // can race the mtime invalidation and read stale codec /
                // bitrate / fps. Cheap explicit signal.
                com.overdrive.app.config.UnifiedConfigManager.forceReload();
                CameraDaemon.log("OEM dashcam recording config mirrored: " + oemDelta.toString());
                // If the OEM pipeline is currently running, the mirrored
                // values only take effect at the next start — without an
                // explicit restart, UCM and pipeline state diverge until the
                // user toggles OEM off+on. Stop+start asynchronously to
                // pick up the new bitrate / codec / fps without making the
                // HTTP worker block on encoder teardown.
                // A following DVR restarts after camera.targetFps is persisted below.
                if (!oemFollowsFps) scheduleOemQualityRestart();
            }

            // OEM Dashcam bitrate budget — soft cap on combined pano+OEM
            // encoder bitrate when both pipelines run. The cap is advisory
            // here (we just persist); the OEM pipeline reads the budget at
            // start time and clamps its own requested bitrate against
            // (budget - panoTier) with a 2 Mbps floor. Range 4..15 Mbps —
            // below 4 the system has no headroom for both encoders, above
            // 15 the Adreno 610 H.264 path fails under sustained load.
            if (settings.has("oemDashcamBitrateBudget")) {
                int budget = settings.optInt("oemDashcamBitrateBudget", 10_000_000);
                if (budget < 4_000_000 || budget > 15_000_000) {
                    CameraDaemon.log("Rejecting oemDashcamBitrateBudget=" + budget
                        + " — out of [4..15] Mbps");
                    rejected.put(new JSONObject()
                        .put("field", "oemDashcamBitrateBudget")
                        .put("value", budget)
                        .put("reason", "out of [4..15] Mbps"));
                } else {
                    JSONObject delta = new JSONObject();
                    delta.put("bitrateBudget", budget);
                    com.overdrive.app.config.UnifiedConfigManager.setOemDashcam(delta);
                    CameraDaemon.log("OEM Dashcam bitrate budget set to: " + budget);
                }
            }

            // Streaming quality is a separate encoder; it doesn't share the
            // recording reinit cycle, so route it through its own setter.
            if (settings.has("streamingQuality")) {
                String streamQuality = settings.getString("streamingQuality").toUpperCase(Locale.ROOT);
                if (streamQuality.equals("ULTRA_LOW") || streamQuality.equals("LOW")
                        || streamQuality.equals("MEDIUM") || streamQuality.equals("HIGH")
                        || streamQuality.equals("ULTRA_HIGH") || streamQuality.equals("SMOOTH")
                        || streamQuality.equals("MAX")
                        || streamQuality.equals("LQ") || streamQuality.equals("HQ")) {
                    StreamingApiHandler.setStreamingQuality(streamQuality);
                    CameraDaemon.log("Streaming quality set to: " + streamQuality);
                    CameraDaemon.setStreamingQuality(streamQuality);
                }
            }

            // Clip segment length (minutes). Single shared key consumed by
            // BOTH recording axes. Validated to the discrete 2/5/10 set,
            // persisted to recording.segmentDurationMinutes, and live-applied
            // to whichever pipeline(s) are running so the change takes effect
            // on the next rotation without an encoder reinit.
            if (settings.has("segmentDurationMinutes")) {
                int duration = settings.optInt("segmentDurationMinutes", 2);
                if (duration != 2 && duration != 5 && duration != 10) {
                    CameraDaemon.log("Rejecting segmentDurationMinutes=" + duration
                        + " — must be 2, 5, or 10");
                    rejected.put(new JSONObject()
                        .put("field", "segmentDurationMinutes").put("value", duration)
                        .put("reason", "must be 2, 5, or 10"));
                } else {
                    com.overdrive.app.config.UnifiedConfigManager
                        .setSegmentDurationMinutes(duration);
                    CameraDaemon.log("Clip segment duration set to: " + duration + " min");
                    // Live-apply to the dashcam (ACC-on) axis.
                    com.overdrive.app.surveillance.GpuSurveillancePipeline gp =
                        CameraDaemon.getGpuPipeline();
                    if (gp != null) {
                        try { gp.updateSegmentDuration(duration); } catch (Exception ignored) {}
                    }
                    // Live-apply to the OEM / surveillance (ACC-off) axis.
                    com.overdrive.app.camera.OemDashcamPipeline oem =
                        CameraDaemon.getOemDashcamPipeline();
                    if (oem != null) {
                        try { oem.updateSegmentDuration(duration); } catch (Exception ignored) {}
                    }
                }
            }

            // ── ACC-off SURVEILLANCE quality + fps ───────────────────────────
            // Independent of the ACC-on recording knobs above. These deliberately
            // do NOT go through applyBatchedChange — that path reinits the ACC-on
            // encoder and persists to camera.targetFps. Instead we persist the
            // surveillance keys and, if surveillance is CURRENTLY active (parked),
            // live-apply via reapplySurveillanceProfileIfActive — fps to the camera
            // HAL, bitrate to the adaptive controller/encoder, with NO reinit. When
            // ACC is on (not surveillance mode), the persisted values simply take
            // effect on the next ACC-off transition. Byte-identical to the pre-split
            // world until the user sends one of these keys.
            boolean surveillanceDirty = false;
            // A DVR in follow mode reads the parked fps only when a session starts.
            boolean oemFollowsParkedFps = false;
            if (settings.has("surveillanceQuality")) {
                String tier = settings.getString("surveillanceQuality").toUpperCase(Locale.ROOT);
                if (tier.equals("ECONOMY") || tier.equals("STANDARD")
                        || tier.equals("HIGH") || tier.equals("PREMIUM")
                        || tier.equals("MAX")) {
                    try {
                        org.json.JSONObject recCfg = com.overdrive.app.config.UnifiedConfigManager
                            .loadConfig().optJSONObject("recording");
                        if (recCfg == null) recCfg = new org.json.JSONObject();
                        recCfg.put("surveillanceQuality", tier);
                        com.overdrive.app.config.UnifiedConfigManager.updateSection("recording", recCfg);
                        surveillanceDirty = true;
                        CameraDaemon.log("Surveillance quality set to: " + tier);
                    } catch (Exception e) {
                        CameraDaemon.log("Failed to persist surveillanceQuality: " + e.getMessage());
                    }
                } else {
                    CameraDaemon.log("Rejecting surveillanceQuality=" + tier
                        + " — must be one of ECONOMY/STANDARD/HIGH/PREMIUM/MAX");
                    rejected.put(new JSONObject()
                        .put("field", "surveillanceQuality").put("value", tier)
                        .put("reason", "invalid tier"));
                }
            }
            if (settings.has("surveillanceCameraFps")) {
                int fps = settings.getInt("surveillanceCameraFps");
                if (fps < 10 || fps > 30) {
                    CameraDaemon.log("Rejecting surveillanceCameraFps=" + fps + " — out of range [10..30]");
                    rejected.put(new JSONObject()
                        .put("field", "surveillanceCameraFps").put("value", fps)
                        .put("reason", "out of range [10..30]"));
                } else {
                    try {
                        org.json.JSONObject camCfg = com.overdrive.app.config.UnifiedConfigManager
                            .loadConfig().optJSONObject("camera");
                        if (camCfg == null) camCfg = new org.json.JSONObject();
                        camCfg.put("surveillanceTargetFps", fps);
                        com.overdrive.app.config.UnifiedConfigManager.updateSection("camera", camCfg);
                        surveillanceDirty = true;
                        oemFollowsParkedFps = com.overdrive.app.config.UnifiedConfigManager.isOemFpsFollow();
                        CameraDaemon.log("Surveillance camera FPS set to: " + fps);
                    } catch (Exception e) {
                        CameraDaemon.log("Failed to persist surveillanceTargetFps: " + e.getMessage());
                    }
                }
            }
            if (surveillanceDirty) {
                // forceReload so the pipeline's static loadSurveillance* readers
                // (mtime-cached loadConfig) see the new values on whatever thread
                // the live re-assert / next ACC-off runs on. Same guard the OEM
                // mirror above uses against the mtime-invalidation race.
                com.overdrive.app.config.UnifiedConfigManager.forceReload();
                com.overdrive.app.surveillance.GpuSurveillancePipeline sp = CameraDaemon.getGpuPipeline();
                if (sp != null) {
                    try {
                        boolean applied = sp.reapplySurveillanceProfileIfActive();
                        CameraDaemon.log("Surveillance profile live re-assert: "
                            + (applied ? "applied (parked)" : "deferred (ACC-on or idle)"));
                    } catch (Exception e) {
                        CameraDaemon.log("Surveillance profile re-assert failed: " + e.getMessage());
                    }
                }
                // A running OEM DVR re-reads its parked bitrate and fixed fps live; a following DVR gets
                // the restart below instead (it reads the parked fps only at session start).
                if (!oemFollowsParkedFps) {
                    try {
                        com.overdrive.app.camera.OemDashcamPipeline oem = CameraDaemon.getOemDashcamPipeline();
                        if (oem != null) oem.reapplyAxisProfileFromUcm();
                    } catch (Exception e) {
                        CameraDaemon.log("OEM parked profile reapply failed: " + e.getMessage());
                    }
                }
            }

            // ── Apply the recording-encoder knobs in a single batched call ───
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
            if (pipeline != null) {
                com.overdrive.app.surveillance.GpuPipelineConfig.RecordingQuality qualityEnum = null;
                if (pendingQuality != null) {
                    qualityEnum = com.overdrive.app.surveillance.GpuPipelineConfig.RecordingQuality
                        .fromString(pendingQuality);
                }
                com.overdrive.app.surveillance.GpuPipelineConfig.VideoCodec codecEnum = null;
                if (pendingCodec != null) {
                    codecEnum = "H265".equals(pendingCodec)
                        ? com.overdrive.app.surveillance.GpuPipelineConfig.VideoCodec.H265
                        : com.overdrive.app.surveillance.GpuPipelineConfig.VideoCodec.H264;
                }
                if (qualityEnum != null || codecEnum != null || pendingFps != null) {
                    pipeline.applyBatchedChange(qualityEnum, codecEnum, pendingFps);
                }
            } else if (pendingFps != null) {
                // Pipeline not yet created — persist FPS so init() picks it up.
                try {
                    org.json.JSONObject camCfg = com.overdrive.app.config.UnifiedConfigManager
                        .loadConfig().optJSONObject("camera");
                    if (camCfg == null) camCfg = new org.json.JSONObject();
                    camCfg.put("targetFps", pendingFps);
                    com.overdrive.app.config.UnifiedConfigManager.updateSection("camera", camCfg);
                    CameraDaemon.log("Camera FPS saved (pipeline not ready): " + pendingFps);
                } catch (Exception e) {
                    CameraDaemon.log("Failed to save camera FPS: " + e.getMessage());
                }
            }
            // A codec/quality change above already queued the restart; a parked fps alone queues it here.
            if (oemFollowsFps || (oemFollowsParkedFps && oemDelta.length() == 0)) {
                com.overdrive.app.config.UnifiedConfigManager.forceReload();
                scheduleOemQualityRestart();
            }
            
            JSONObject response = new JSONObject();
            response.put("success", true);
            response.put("recordingBitrate", recordingBitrate);
            response.put("recordingCodec", recordingCodec);
            response.put("note", recordingCodec.equals("H265") ?
                Messages.get("messages.quality_h265_note") : null);
            // UI distinguishes silent rejections (kept old value) from a
            // genuine save by checking response.rejected.length > 0.
            if (rejected.length() > 0) {
                response.put("rejected", rejected);
            }

            persistSettings();
            
            HttpResponse.sendJson(out, response.toString());
            
        } catch (Exception e) {
            CameraDaemon.log("Error setting quality: " + e.getMessage());
            HttpResponse.sendJsonError(out, e.getMessage());
        }
    }

    /**
     * Loads persisted settings from unified config file.
     * Called during HttpServer initialization.
     */
    public static void loadPersistedSettings() {
        // Try unified config first
        try {
            File unifiedFile = new File(UNIFIED_CONFIG_FILE);
            if (RemovableStorageFs.exists(unifiedFile)) {
                JSONObject unified = readSettingsFile(unifiedFile);
                
                JSONObject recording = unified.optJSONObject("recording");
                if (recording != null) {
                    // Canonical tier: recordingQuality (ECONOMY..MAX). Fall back to
                    // legacy `quality` and finally legacy `bitrate` (LOW/MEDIUM/HIGH).
                    String tier = recording.optString("recordingQuality",
                            recording.optString("quality", ""));
                    if (isKnownTier(tier)) {
                        recordingQuality = tier;
                        recordingBitrate = tier;  // mirror — keep in sync
                        CameraDaemon.log("Restored recording tier from unified: " + tier);
                    } else if (recording.has("bitrate")) {
                        String legacyBitrate = recording.getString("bitrate").toUpperCase(Locale.ROOT);
                        tier = legacyBitrateTier(legacyBitrate, "");
                        if (!tier.isEmpty()) {
                            recordingQuality = tier;
                            recordingBitrate = tier;
                            CameraDaemon.log("Migrated legacy bitrate=" + legacyBitrate
                                    + " → recordingQuality=" + tier);
                        }
                    }
                    if (recording.has("codec")) {
                        String codec = recording.getString("codec");
                        if (codec.equals("H264") || codec.equals("H265")) {
                            recordingCodec = codec;
                            CameraDaemon.log("Restored recording codec from unified: " + codec);
                        }
                    }
                }
                
                JSONObject streaming = unified.optJSONObject("streaming");
                if (streaming != null && streaming.has("quality")) {
                    String quality = streaming.getString("quality");
                    StreamingApiHandler.setStreamingQuality(quality);
                    CameraDaemon.log("Restored streaming quality from unified: " + quality);
                }
                
                CameraDaemon.log("Settings loaded from unified config: " + UNIFIED_CONFIG_FILE);
                return;
            }
        } catch (Exception e) {
            CameraDaemon.log("Could not load from unified config: " + e.getMessage());
        }
        
        // Fallback to legacy settings file
        loadLegacySettings();
    }

    private static void loadLegacySettings() {
        try {
            File file = new File(LEGACY_SETTINGS_FILE);
            CameraDaemon.log("Loading settings from legacy: " + LEGACY_SETTINGS_FILE + " (exists=" + RemovableStorageFs.exists(file) + ")");
            if (RemovableStorageFs.exists(file)) {
                JSONObject settings = readSettingsFile(file);
                
                // Canonical recordingQuality first; fall back to legacy bitrate.
                if (settings.has("recordingQuality")) {
                    String tier = settings.getString("recordingQuality").toUpperCase(Locale.ROOT);
                    if (isKnownTier(tier)) {
                        recordingQuality = tier;
                        recordingBitrate = tier;
                    }
                } else if (settings.has("recordingBitrate")) {
                    String bitrate = settings.getString("recordingBitrate").toUpperCase(Locale.ROOT);
                    String tier = legacyBitrateTier(bitrate, "");
                    if (!tier.isEmpty()) {
                        recordingQuality = tier;
                        recordingBitrate = tier;
                    }
                }
                if (settings.has("recordingCodec")) {
                    String codec = settings.getString("recordingCodec");
                    if (codec.equals("H264") || codec.equals("H265")) {
                        recordingCodec = codec;
                    }
                }
                if (settings.has("streamingQuality")) {
                    String quality = settings.getString("streamingQuality");
                    StreamingApiHandler.setStreamingQuality(quality);
                }
                
                CameraDaemon.log("Settings loaded from legacy " + LEGACY_SETTINGS_FILE);
                // Migrate to unified config
                persistSettings();
            }
        } catch (Exception e) {
            CameraDaemon.log("Could not load legacy settings: " + e.getMessage());
        }
    }
    
    /**
     * Persists current settings to unified config file via UnifiedConfigManager.
     *
     * Routing through UCM (instead of doing direct file I/O) acquires the
     * UCM lock, gets the atomic-rename write semantics, and prevents this
     * write from racing with concurrent updateSection calls (e.g. a camera
     * probe persisting its findings at the same time the user clicks Save).
     */
    public static void persistSettings() {
        try {
            org.json.JSONObject recording = new org.json.JSONObject();
            // Canonical tier; `quality` is the legacy mirror. We deliberately
            // do NOT write `bitrate` (LOW/MEDIUM/HIGH) — that's the field
            // that historically drifted out of sync with the active tier.
            recording.put("recordingQuality", recordingQuality);
            recording.put("quality", recordingQuality);
            recording.put("codec", recordingCodec);
            com.overdrive.app.config.UnifiedConfigManager.updateSection("recording", recording);

            org.json.JSONObject streaming = new org.json.JSONObject();
            streaming.put("quality", StreamingApiHandler.getStreamingQuality());
            com.overdrive.app.config.UnifiedConfigManager.updateSection("streaming", streaming);

            CameraDaemon.log("Settings persisted via UnifiedConfigManager");
        } catch (Exception e) {
            CameraDaemon.log("Could not persist settings: " + e.getMessage());
        }
    }

    // Static getters for cross-component access
    public static String getRecordingQuality() { return recordingQuality; }
    public static String getRecordingBitrate() { return recordingBitrate; }
    public static String getRecordingCodec() { return recordingCodec; }
    
    // Static setters for app UI and IPC. recordingQuality accepts the new
    // tier names (ECONOMY..MAX); legacy names are migrated to STANDARD per
    // the migration policy so old IPC clients don't get silently swallowed.
    public static void setRecordingQuality(String quality) {
        if (quality == null) return;
        String tier;
        if (isKnownTier(quality)) {
            tier = quality.toUpperCase(Locale.ROOT);
        } else {
            // Legacy LOW/REDUCED/NORMAL → STANDARD.
            tier = "STANDARD";
        }
        recordingQuality = tier;
        CameraDaemon.setRecordingQuality(tier);
        persistSettings();
    }

    /** @deprecated use setRecordingQuality with ECONOMY..MAX. */
    @Deprecated
    public static void setRecordingBitrate(String bitrate) {
        if (bitrate == null) return;
        String tier = legacyBitrateTier(bitrate.toUpperCase(Locale.ROOT), "STANDARD");
        setRecordingQuality(tier);
    }

    /** Translate upper-case legacy bitrates; the caller chooses the unknown-value fallback. */
    static String legacyBitrateTier(String bitrate, String fallback) {
        switch (bitrate) {
            case "LOW": return "ECONOMY";
            case "MEDIUM": return "STANDARD";
            case "HIGH": return "HIGH";
            default: return fallback;
        }
    }

    /** Validates a tier name without depending on the enum class (this
     *  handler runs in the daemon process before the surveillance pipeline
     *  is built — keep the check string-based and cheap). */
    private static boolean isKnownTier(String s) {
        if (s == null) return false;
        switch (s.toUpperCase(Locale.ROOT)) {
            case "ECONOMY":
            case "STANDARD":
            case "HIGH":
            case "PREMIUM":
            case "MAX":
                return true;
            default:
                return false;
        }
    }
    
    public static void setRecordingCodec(String codec) {
        if (codec.equals("H264") || codec.equals("H265")) {
            recordingCodec = codec;
            CameraDaemon.setRecordingCodec(codec);
            persistSettings();
        }
    }
    
    // Static setters for IPC server (updates variable only, no CameraDaemon call).
    // Accepts both canonical tier names (ECONOMY..MAX) and legacy LOW/MEDIUM/HIGH.
    public static void setRecordingBitrateStatic(String value) {
        if (value == null) return;
        String v = value.toUpperCase(Locale.ROOT);
        String tier;
        switch (v) {
            case "LOW":    tier = "ECONOMY"; break;
            case "MEDIUM": tier = "STANDARD"; break;
            case "HIGH":
            case "ECONOMY":
            case "STANDARD":
            case "PREMIUM":
            case "MAX":    tier = v; break;
            default:       return;
        }
        recordingBitrate = tier;
        recordingQuality = tier;
    }
    
    public static void setRecordingCodecStatic(String codec) {
        if (codec.equals("H264") || codec.equals("H265")) {
            recordingCodec = codec;
        }
    }

    /** GET /api/settings/status-overlay — shared floating status-pill preferences. */
    private static void sendStatusOverlaySettings(OutputStream out) throws Exception {
        JSONObject saved = com.overdrive.app.config.UnifiedConfigManager.getStatusOverlay();
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("cameraVisible", saved.optBoolean("cameraVisible", true));
        response.put("replayVisible", saved.optBoolean("replayVisible", true));
        response.put("tripVisible", saved.optBoolean("tripVisible", true));
        response.put("chipOpacity", com.overdrive.app.overlay.StatusOverlayIconAppearance
                .clampStoredOpacity(saved.optInt("chipOpacity", 100)));
        response.put("iconOpacity", com.overdrive.app.overlay.StatusOverlayIconAppearance
                .clampStoredOpacity(saved.optInt("iconOpacity", 100)));
        response.put("iconSizeDp", com.overdrive.app.overlay.StatusOverlayIconAppearance
                .clampStoredSizeDp(saved.optInt("iconSizeDp", 18)));
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * Validate a partial status-overlay update before it reaches the shared config.
     * Package-visible so the accepted key/type/range contract can be tested without
     * starting the daemon or changing a device's persisted settings.
     */
    static String validateStatusOverlaySettings(JSONObject data) {
        if (data == null || data.length() == 0) return "No status overlay settings supplied";
        java.util.Iterator<String> keys = data.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object raw = data.opt(key);
            if ("cameraVisible".equals(key) || "replayVisible".equals(key)
                    || "tripVisible".equals(key)) {
                if (!(raw instanceof Boolean)) return key + " must be a boolean";
                continue;
            }
            if (!("chipOpacity".equals(key) || "iconOpacity".equals(key)
                    || "iconSizeDp".equals(key))) {
                return "Unknown status overlay setting: " + key;
            }
            if (!(raw instanceof Number)
                    || ((Number) raw).doubleValue() != ((Number) raw).intValue()) {
                return key + " must be a whole number";
            }
            int value = ((Number) raw).intValue();
            if ("iconSizeDp".equals(key)) {
                if (value < com.overdrive.app.overlay.StatusOverlayIconAppearance.SIZE_MIN_DP
                        || value > com.overdrive.app.overlay.StatusOverlayIconAppearance.SIZE_MAX_DP
                        || (value - com.overdrive.app.overlay.StatusOverlayIconAppearance.SIZE_MIN_DP) % 2 != 0) {
                    return key + " must be an even value from 12 to 32";
                }
            } else if (value < com.overdrive.app.overlay.StatusOverlayIconAppearance.OPACITY_MIN
                    || value > com.overdrive.app.overlay.StatusOverlayIconAppearance.OPACITY_MAX
                    || value % 5 != 0) {
                return key + " must be a multiple of 5 from 20 to 100";
            }
            try { data.put(key, value); } catch (Exception ignored) {
                return "Could not normalize " + key;
            }
        }
        return null;
    }

    /** POST /api/settings/status-overlay — accepts only the native UI's controls and ranges. */
    private static void handleStatusOverlayPost(OutputStream out, String body) throws Exception {
        try {
            JSONObject update = new JSONObject(body == null ? "{}" : body);
            String error = validateStatusOverlaySettings(update);
            if (error != null) {
                HttpResponse.sendJsonError(out, error);
                return;
            }
            if (!com.overdrive.app.config.UnifiedConfigManager.setStatusOverlay(update)) {
                HttpResponse.sendJsonError(out, "Could not save status overlay settings");
                return;
            }
            // The overlay service reads this shared section on its normal poll; no
            // restart is needed and remote changes take effect on the next poll.
            sendStatusOverlaySettings(out);
        } catch (Exception e) {
            HttpResponse.sendJsonError(out, "Invalid status overlay settings: " + e.getMessage());
        }
    }

    /**
     * Send telemetry overlay settings.
     *
     * <p>Returns the full per-flow shape:
     * <pre>
     * {
     *   enabled:           bool,    // legacy, pano fallback
     *   panoEnabled:       bool,    // resolved pano gate (legacy if absent)
     *   oemDashcamEnabled: bool     // OEM Dashcam gate (default false)
     * }
     * </pre>
     * Older clients that only read {@code enabled} continue to work because
     * the legacy field is the pano fallback. Newer clients can render two
     * separate switches (one per pipeline).
     */
    private static void sendTelemetryOverlaySettings(OutputStream out) throws Exception {
        boolean panoEffective = com.overdrive.app.config.UnifiedConfigManager
            .isTelemetryOverlayEnabledFor("pano");
        boolean survEffective = com.overdrive.app.config.UnifiedConfigManager
            .isTelemetryOverlayEnabledFor("surveillance");
        boolean oemEffective = com.overdrive.app.config.UnifiedConfigManager
            .isTelemetryOverlayEnabledFor("oemDashcam");
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("enabled", panoEffective);              // legacy alias = pano
        response.put("panoEnabled", panoEffective);
        response.put("surveillanceEnabled", survEffective);
        response.put("oemDashcamEnabled", oemEffective);
        // Per-flow field selection. Absent list → the legacy eight-field
        // default (resolved here so the web always gets a concrete array and
        // renders the checklist consistently regardless of persistence state).
        response.put("fields", buildFieldsResponse());
        // Catalogue of every selectable field (key + which are legacy-default),
        // so the UI can render the checklist without hard-coding the list.
        response.put("fieldCatalog", buildFieldCatalog());
        HttpResponse.sendJson(out, response.toString());
    }

    /** Resolved per-flow field arrays: {@code {accOn:[...],surveillance:[...],oemDashcam:[...]}}. */
    private static JSONObject buildFieldsResponse() throws Exception {
        JSONObject fields = new JSONObject();
        for (String flow : new String[]{"accOn", "surveillance", "oemDashcam"}) {
            org.json.JSONArray arr = com.overdrive.app.config.UnifiedConfigManager
                .getTelemetryOverlayFields(flow);
            // fromJsonArray applies the legacy default on null, then re-serialize
            // so the response is always an explicit, canonical-order array.
            fields.put(flow, com.overdrive.app.telemetry.TelemetryFields
                .fromJsonArray(arr).toJsonArray());
        }
        return fields;
    }

    /**
     * Normalize an incoming field-key array: drop unknown keys, dedupe, and put
     * into canonical order by round-tripping through TelemetryFields. An empty
     * result is preserved as an explicit empty array (user deselected all) —
     * distinct from a missing list (legacy default). NOTE: an all-unknown-keys
     * input also collapses to empty here; the web UI only ever sends known keys.
     */
    private static org.json.JSONArray canonicalizeFields(org.json.JSONArray in) {
        return com.overdrive.app.telemetry.TelemetryFields
            .fromJsonArrayStrict(in).toJsonArray();
    }

    /** All selectable fields as {@code [{key,legacyDefault}]} in canonical order. */
    private static org.json.JSONArray buildFieldCatalog() throws Exception {
        org.json.JSONArray cat = new org.json.JSONArray();
        for (com.overdrive.app.telemetry.TelemetryFields.Field f
                : com.overdrive.app.telemetry.TelemetryFields.Field.values()) {
            JSONObject o = new JSONObject();
            o.put("key", f.getKey());
            o.put("legacyDefault", f.isLegacyDefault());
            cat.put(o);
        }
        return cat;
    }

    /**
     * GET /api/settings/audio-recording — read audioEnabled flag from the
     * recording section. Default off; the toggle is opt-in for legal/privacy
     * reasons and only takes effect for ACC-on recording modes (CONTINUOUS /
     * DRIVE_MODE / PROXIMITY_GUARD), never for surveillance recordings.
     */
    private static void sendAudioRecordingSettings(OutputStream out) throws Exception {
        JSONObject recording = com.overdrive.app.config.UnifiedConfigManager.getRecording();
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("enabled", recording.optBoolean("audioEnabled", false));
        HttpResponse.sendJson(out, response.toString());
    }

    /** Read either layout; unset sentry settings inherit the recording layout. */
    private static void sendLayoutSettings(OutputStream out, boolean sentry) throws Exception {
        JSONObject surveillance = sentry
            ? com.overdrive.app.config.UnifiedConfigManager.getSurveillance() : null;
        JSONObject recording = com.overdrive.app.config.UnifiedConfigManager.getRecording();
        int windshieldCameraId = windshieldCameraId();
        HttpResponse.sendJson(out, layoutSettingsView(recording, surveillance, windshieldCameraId).toString());
    }

    /** A null surveillance section selects the recording-only view. */
    static JSONObject layoutSettingsView(JSONObject recording, JSONObject surveillance,
            int windshieldCameraId) throws Exception {
        String layout = recording.optString("recordingLayout", "standard");
        boolean useWindshield = recording.optBoolean("dashcamUseWindshield", false);
        if (surveillance != null) {
            layout = surveillance.optString("recordingLayout", layout);
            if (surveillance.has("useWindshield")) {
                useWindshield = surveillance.optBoolean("useWindshield", false);
            }
        }
        return layoutResponse(layout, useWindshield, windshieldCameraId);
    }

    /** Persist and hot-apply only the requested flow's composition settings. */
    private static void handleLayoutPost(OutputStream out, String body, boolean sentry) throws Exception {
        try {
            JSONObject settings = new JSONObject(body);
            boolean dashcam = "dashcam".equals(settings.optString("layout", "standard"));
            String layout = dashcam ? "dashcam" : "standard";
            int windshieldCameraId = windshieldCameraId();
            boolean useWindshield = settings.optBoolean("dashcamUseWindshield", false)
                && windshieldCameraId >= 0;

            JSONObject delta = new JSONObject();
            delta.put("recordingLayout", layout);
            if (sentry) {
                delta.put("useWindshield", useWindshield);
                com.overdrive.app.config.UnifiedConfigManager.setSurveillance(delta);
            } else {
                delta.put("dashcamUseWindshield", useWindshield);
                com.overdrive.app.config.UnifiedConfigManager.setRecording(delta);
            }

            GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
            if (pipeline != null) {
                if (sentry) {
                    pipeline.setSurveillanceRecordingLayout(dashcam ? 1 : 0);
                    pipeline.setSurveillanceUseWindshield(useWindshield);
                } else {
                    pipeline.setRecordingLayout(dashcam ? 1 : 0);
                    pipeline.setDashcamUseWindshield(useWindshield);
                }
            }
            HttpResponse.sendJson(out, layoutResponse(layout, useWindshield, windshieldCameraId).toString());
        } catch (Exception e) {
            CameraDaemon.log("Error setting " + (sentry ? "surveillance" : "recording")
                + " layout: " + e.getMessage());
            HttpResponse.sendJsonError(out, e.getMessage());
        }
    }

    private static int windshieldCameraId() {
        return CameraConfigResolver.resolve().getDirectCameraIdForRole(
            com.overdrive.app.camera.CameraRole.WINDSHIELD);
    }

    private static JSONObject layoutResponse(String layout, boolean useWindshield,
            int windshieldCameraId) throws Exception {
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("layout", layout);
        response.put("dashcamUseWindshield", useWindshield);
        response.put("windshieldAvailable", windshieldCameraId >= 0);
        response.put("windshieldCameraId", windshieldCameraId);
        return response;
    }

    // Turning the cabin mic on in clips asks like remote listening; turning it off never does.
    private static boolean mayRecordCabinAudio(OutputStream out) throws Exception {
        return !VehicleControlApiHandler.isRemoteCaller()
                || StepUpGate.requireBundle("cabinAudio", Messages.get("stepup.record_cabin_audio"), out);
    }

    /**
     * POST /api/settings/audio-recording — set audioEnabled. Hot-reload
     * applies at the next segment rotation (~2 min) or next event trigger;
     * we don't try to add audio tracks to a live MediaMuxer because
     * MediaMuxer rejects addTrack post-start. On an OFF→ON transition
     * we force-rotate the live segment so the user sees audio in the
     * very next clip they review instead of waiting up to ~2 min.
     */
    private static void handleAudioRecordingPost(OutputStream out, String body) throws Exception {
        try {
            JSONObject settings = new JSONObject(body);
            boolean enabled = settings.optBoolean("enabled", false);
            if (enabled && !mayRecordCabinAudio(out)) return;

            // Read current value BEFORE writing so we can detect an OFF→ON
            // transition. getRecording() returns the live shared JSONObject
            // reference — read-only access is fine, but we deliberately
            // avoid mutating it (see delta-write below).
            JSONObject recording = com.overdrive.app.config.UnifiedConfigManager.getRecording();
            boolean wasEnabled = recording.optBoolean("audioEnabled", false);
            boolean transitioning = !wasEnabled && enabled;

            // Write only the delta. setRecording → updateSection performs a
            // synchronized merge (existing.put for each key in data), so a
            // single-key delta updates audioEnabled without touching other
            // recording keys. Mutating the shared reference returned by
            // getRecording() would race with concurrent POSTs (e.g. quality
            // change) — JSONObject is not thread-safe under concurrent put().
            // Mirrors the convention in handleTelemetryOverlayPost.
            JSONObject delta = new JSONObject();
            delta.put("audioEnabled", enabled);
            com.overdrive.app.config.UnifiedConfigManager.setRecording(delta);

            // OFF→ON: force-rotate the live segment so the next clip the
            // user reviews actually has audio. MediaMuxer can't add tracks
            // mid-stream so the running segment will remain video-only —
            // closing it now and opening a fresh one is the only way to
            // avoid up-to-2-min staleness.
            // OFF→ON force-rotate is DEFERRED, not immediate. If we
            // rotated now, the new segment opens before the app process
            // has reconnected to AacIngestServer and re-applied its
            // CONFIG, so the new segment gets audioTrackIndex=-1 and
            // is video-only — exactly the bug the rotation was meant to
            // avoid. Wait up to 5 s in a background thread for
            // hasAudioConfig() to flip true (i.e. the app reconnected,
            // CONFIG was applied), THEN rotate. If audio never arrives
            // (app crash, mic claimed) we skip the rotation; the next
            // natural rotation at 2 min picks up audio if it's back.
            boolean rotateScheduled = false;
            if (transitioning) {
                final com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                    CameraDaemon.getGpuPipeline();
                if (pipeline != null) {
                    final com.overdrive.app.surveillance.HardwareEventRecorderGpu enc =
                        pipeline.getEncoder();
                    if (enc != null && enc.isWritingToFile()) {
                        rotateScheduled = true;
                        new Thread(() -> {
                            // Poll up to 5 s at 100 ms cadence for the app
                            // to ship its CONFIG. AppAudioCaptureController
                            // start() takes ~30-100 ms once a poll fires;
                            // StatusOverlayService polls every 1 s in the
                            // fast-poll window after ACC ON, every 3 s
                            // otherwise. 5 s covers both.
                            long deadline = System.currentTimeMillis() + 5000;
                            while (System.currentTimeMillis() < deadline) {
                                if (enc.hasAudioConfig()) break;
                                try { Thread.sleep(100); }
                                catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                            }
                            // Re-resolve the encoder at fire time. A
                            // recording-mode switch (CONTINUOUS → DRIVE_MODE,
                            // user-triggered restart, etc.) can tear down
                            // the encoder + create a fresh one during the
                            // 5 s wait above; the captured `enc` reference
                            // would then point at a dead-but-not-yet-released
                            // instance. forceSegmentRotation on that would
                            // either no-op silently or throw inside the
                            // muxerLock. Identity-check against the live
                            // pipeline encoder before firing.
                            com.overdrive.app.surveillance.HardwareEventRecorderGpu liveEnc =
                                pipeline.getEncoder();
                            if (liveEnc != enc) {
                                CameraDaemon.log("audio-recording: deferred rotation skipped — "
                                    + "encoder identity changed");
                                return;
                            }
                            if (!liveEnc.isWritingToFile()) return;  // mode changed
                            if (!liveEnc.hasAudioConfig()) {
                                // Either the audio config never arrived
                                // within 5 s, or it landed and was
                                // subsequently reverted (app stopped,
                                // mic claimed). Skip — natural rotation
                                // at the next 2 min boundary will pick
                                // up audio if it comes back.
                                CameraDaemon.log("audio-recording: deferred rotation skipped — "
                                    + "audio config not present at fire time");
                                return;
                            }
                            try {
                                liveEnc.forceSegmentRotation();
                                CameraDaemon.log("audio-recording: deferred rotation fired "
                                    + "after audio config landed");
                            } catch (Exception e) {
                                CameraDaemon.log("audio-recording: deferred rotation failed: "
                                    + e.getMessage());
                            }
                        }, "AudioRecordingRotate").start();
                    }
                }
            }

            JSONObject response = new JSONObject();
            response.put("success", true);
            response.put("enabled", enabled);
            // UI hint. "scheduled" means we'll force-rotate the segment
            // once the app's audio config lands (within ~5 s); the next
            // clip after that has audio. "next-event" means there's no
            // active recording so audio just applies to the next event
            // trigger naturally.
            response.put("appliesAt", rotateScheduled ? "next-clip" : "next-event");
            HttpResponse.sendJson(out, response.toString());
        } catch (Exception e) {
            CameraDaemon.log("Error setting audio-recording: " + e.getMessage());
            HttpResponse.sendJsonError(out, e.getMessage());
        }
    }

    /**
     * Handle telemetry overlay settings POST. Accepts a per-flow body:
     * <pre>{ enabled?: bool, panoEnabled?: bool, oemDashcamEnabled?: bool }</pre>
     * All three are optional; only present keys are written. {@code enabled}
     * is treated as the legacy pano alias and writes the legacy key + the
     * canonical {@code panoEnabled} so a downgrade-then-upgrade resolves
     * consistently.
     */
    private static void handleTelemetryOverlayPost(OutputStream out, String body) throws Exception {
        try {
            JSONObject settings = new JSONObject(body == null ? "{}" : body);

            JSONObject delta = new JSONObject();
            // Legacy alias — write both legacy + panoEnabled so a future
            // read with the new resolver picks up the user's intent.
            if (settings.has("enabled")) {
                boolean v = settings.optBoolean("enabled", false);
                delta.put("enabled", v);
                if (!settings.has("panoEnabled")) delta.put("panoEnabled", v);
            }
            if (settings.has("panoEnabled")) {
                delta.put("panoEnabled", settings.optBoolean("panoEnabled", false));
            }
            if (settings.has("surveillanceEnabled")) {
                delta.put("surveillanceEnabled", settings.optBoolean("surveillanceEnabled", false));
            }
            if (settings.has("oemDashcamEnabled")) {
                delta.put("oemDashcamEnabled", settings.optBoolean("oemDashcamEnabled", false));
            }
            if (delta.length() > 0) {
                com.overdrive.app.config.UnifiedConfigManager.setTelemetryOverlay(delta);
            }

            // Per-flow field selection. Body key "fields" is an object keyed by
            // flow ("accOn"/"surveillance"/"oemDashcam"), each an array of field
            // keys. Persisted independently (setTelemetryOverlayFields merges into
            // the nested `fields` object so the other flows are preserved).
            JSONObject fieldsIn = settings.optJSONObject("fields");
            boolean accOnFieldsChanged = false, survFieldsChanged = false, oemFieldsChanged = false;
            if (fieldsIn != null) {
                if (fieldsIn.has("accOn")) {
                    org.json.JSONArray a = fieldsIn.optJSONArray("accOn");
                    if (a != null) { com.overdrive.app.config.UnifiedConfigManager
                        .setTelemetryOverlayFields("accOn", canonicalizeFields(a)); accOnFieldsChanged = true; }
                }
                if (fieldsIn.has("surveillance")) {
                    org.json.JSONArray a = fieldsIn.optJSONArray("surveillance");
                    if (a != null) { com.overdrive.app.config.UnifiedConfigManager
                        .setTelemetryOverlayFields("surveillance", canonicalizeFields(a)); survFieldsChanged = true; }
                }
                if (fieldsIn.has("oemDashcam")) {
                    org.json.JSONArray a = fieldsIn.optJSONArray("oemDashcam");
                    if (a != null) { com.overdrive.app.config.UnifiedConfigManager
                        .setTelemetryOverlayFields("oemDashcam", canonicalizeFields(a)); oemFieldsChanged = true; }
                }
            }

            // Notify pano pipeline of the resolved pano state + surveillance master.
            boolean panoEffective = com.overdrive.app.config.UnifiedConfigManager
                .isTelemetryOverlayEnabledFor("pano");
            boolean survEffective = com.overdrive.app.config.UnifiedConfigManager
                .isTelemetryOverlayEnabledFor("surveillance");
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
            if (pipeline != null) {
                pipeline.setOverlayEnabled(panoEffective);
                pipeline.setSurveillanceOverlayEnabled(survEffective);
                // Push live field edits to whichever flow is currently recording.
                if (accOnFieldsChanged) pipeline.refreshOverlayFields("pano");
                if (survFieldsChanged) pipeline.refreshOverlayFields("surveillance");
            }

            // Notify OEM Dashcam pipeline of its resolved state. The pipeline
            // holds the bit via setOverlayEnabled; its own GL draw pass
            // composites the OverlayBitmapRenderer output onto the encoder
            // surface during drawPassthrough (gated on overlayEnabled &&
            // recording so the overlay only burns into actively-recording
            // dvr_*.mp4 clips, not stream-only output).
            boolean oemEffective = com.overdrive.app.config.UnifiedConfigManager
                .isTelemetryOverlayEnabledFor("oemDashcam");
            com.overdrive.app.camera.OemDashcamPipeline oem = CameraDaemon.getOemDashcamPipeline();
            if (oem != null) {
                oem.setOverlayEnabled(oemEffective);
                if (oemFieldsChanged) {
                    oem.setOverlayFields(com.overdrive.app.telemetry.TelemetryFields.fromJsonArray(
                        com.overdrive.app.config.UnifiedConfigManager
                            .getTelemetryOverlayFields("oemDashcam")));
                }
            }

            JSONObject response = new JSONObject();
            response.put("success", true);
            response.put("enabled", panoEffective);              // legacy alias
            response.put("panoEnabled", panoEffective);
            response.put("surveillanceEnabled", survEffective);
            response.put("oemDashcamEnabled", oemEffective);
            response.put("fields", buildFieldsResponse());
            HttpResponse.sendJson(out, response.toString());
        } catch (Exception e) {
            CameraDaemon.log("Error setting telemetry overlay: " + e.getMessage());
            HttpResponse.sendJsonError(out, e.getMessage());
        }
    }

    // ======================================================================
    // Geocoding (place-tagging) settings
    // ======================================================================

    /**
     * GET /api/settings/geocoding — return the full geocoding schema:
     * {@code { recording:{enabled,allowOnline,embedLocation},
     * surveillance:{enabled,allowOnline,embedLocation},
     * advanced:{customNominatimBase} } }.
     *
     * <p>The persisted {@code nominatimCooldownUntilMs} is intentionally
     * NOT exposed to the web — it's purely an internal rate-limiter
     * signal, surfacing it would invite users to clear it manually and
     * defeat the purpose of the persistent backoff.
     */
    private static void sendGeocodingSettings(OutputStream out) throws Exception {
        JSONObject geo = com.overdrive.app.config.UnifiedConfigManager.getGeocoding();
        JSONObject rec = geo.optJSONObject("recording");
        JSONObject sur = geo.optJSONObject("surveillance");
        JSONObject adv = geo.optJSONObject("advanced");

        JSONObject response = new JSONObject();
        response.put("success", true);

        JSONObject recOut = new JSONObject();
        recOut.put("enabled", rec != null && rec.optBoolean("enabled", false));
        recOut.put("allowOnline", rec != null && rec.optBoolean("allowOnline", false));
        recOut.put("embedLocation", rec != null && rec.optBoolean("embedLocation", false));
        response.put("recording", recOut);

        JSONObject surOut = new JSONObject();
        surOut.put("enabled", sur != null && sur.optBoolean("enabled", false));
        surOut.put("allowOnline", sur != null && sur.optBoolean("allowOnline", false));
        surOut.put("embedLocation", sur != null && sur.optBoolean("embedLocation", false));
        response.put("surveillance", surOut);

        response.put("parking", parkingGeocodingView(geo));

        JSONObject advOut = new JSONObject();
        advOut.put("customNominatimBase",
                adv != null ? adv.optString("customNominatimBase", "") : "");
        response.put("advanced", advOut);

        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * Parking Intelligence flow view: {@code {enabled, allowOnline, inherited}}.
     * Until the user sets it explicitly the flow INHERITS the surveillance or
     * recording choice (whichever is on) — exactly what the daemon does in
     * {@code DaemonParkingEnvironment.resolvePlaceAsync} — so adding the
     * dedicated toggle changed nothing for existing installs.
     */
    static JSONObject parkingGeocodingView(JSONObject geo) throws Exception {
        JSONObject out = new JSONObject();
        JSONObject park = geo == null ? null : geo.optJSONObject("parking");
        if (park != null) {
            out.put("enabled", park.optBoolean("enabled", false));
            out.put("allowOnline", park.optBoolean("allowOnline", false));
            out.put("inherited", false);
            return out;
        }
        JSONObject sur = geo == null ? null : geo.optJSONObject("surveillance");
        JSONObject rec = geo == null ? null : geo.optJSONObject("recording");
        JSONObject src = sur != null && sur.optBoolean("enabled", false) ? sur
                : (rec != null && rec.optBoolean("enabled", false) ? rec : null);
        out.put("enabled", src != null);
        out.put("allowOnline", src != null && src.optBoolean("allowOnline", false));
        out.put("inherited", true);
        return out;
    }

    /**
     * POST /api/settings/geocoding — accept a partial delta. Body:
     * <pre>{
     *   recording?: { enabled?: bool, allowOnline?: bool, embedLocation?: bool },
     *   surveillance?: { enabled?: bool, allowOnline?: bool, embedLocation?: bool },
     *   advanced?: { customNominatimBase?: string }
     * }</pre>
     *
     * <p>Each sub-object is optional; the handler only writes the fields
     * the caller actually included. No mid-recording invalidation — the
     * recorder's per-call read of UnifiedConfigManager picks up the
     * change at the next rotation/start naturally.
     */
    private static void handleGeocodingPost(OutputStream out, String body) throws Exception {
        try {
            if (body == null || body.isEmpty()) {
                HttpResponse.sendJsonError(out, "Empty body");
                return;
            }
            JSONObject delta = new JSONObject(body);

            // Lightweight URL validation — reject obvious garbage so a user
            // typo doesn't drive NominatimRateLimiter into a 6-hour backoff
            // by triggering MalformedURLException on every resolve attempt.
            // Empty string is allowed (means "use default OSM endpoint").
            // Scheme comparison is case-insensitive; URL parsers accept
            // HTTP:// / HTTPS:// uppercase forms.
            JSONObject inAdvCheck = delta.optJSONObject("advanced");
            if (inAdvCheck != null && inAdvCheck.has("customNominatimBase")) {
                String url = inAdvCheck.optString("customNominatimBase", "").trim();
                if (!url.isEmpty()) {
                    String urlLower = url.toLowerCase();
                    if (!urlLower.startsWith("http://")
                            && !urlLower.startsWith("https://")) {
                        HttpResponse.sendJsonError(out,
                                "customNominatimBase must start with http:// or https://");
                        return;
                    }
                }
            }

            // The read-merge-write below MUST be atomic w.r.t.
            // NominatimRateLimiter.writeCooldownUntilMs running on a
            // worker thread, the only other geocoding.advanced writer; both
            // lock UnifiedConfigManager.INSTANCE.
            JSONObject merged = new JSONObject();
            boolean ok;
            JSONObject readBack;
            synchronized (com.overdrive.app.config.UnifiedConfigManager.INSTANCE) {
                JSONObject current = com.overdrive.app.config.UnifiedConfigManager.getGeocoding();

                if (delta.has("recording") || current.has("recording")) {
                    JSONObject curRec = current.optJSONObject("recording");
                    if (curRec == null) curRec = new JSONObject();
                    JSONObject inRec = delta.optJSONObject("recording");
                    JSONObject outRec = new JSONObject();
                    outRec.put("enabled",
                            inRec != null && inRec.has("enabled")
                                    ? inRec.optBoolean("enabled", false)
                                    : curRec.optBoolean("enabled", false));
                    outRec.put("allowOnline",
                            inRec != null && inRec.has("allowOnline")
                                    ? inRec.optBoolean("allowOnline", false)
                                    : curRec.optBoolean("allowOnline", false));
                    outRec.put("embedLocation",
                            inRec != null && inRec.has("embedLocation")
                                    ? inRec.optBoolean("embedLocation", false)
                                    : curRec.optBoolean("embedLocation", false));
                    merged.put("recording", outRec);
                }

                if (delta.has("surveillance") || current.has("surveillance")) {
                    JSONObject curSur = current.optJSONObject("surveillance");
                    if (curSur == null) curSur = new JSONObject();
                    JSONObject inSur = delta.optJSONObject("surveillance");
                    JSONObject outSur = new JSONObject();
                    outSur.put("enabled",
                            inSur != null && inSur.has("enabled")
                                    ? inSur.optBoolean("enabled", false)
                                    : curSur.optBoolean("enabled", false));
                    outSur.put("allowOnline",
                            inSur != null && inSur.has("allowOnline")
                                    ? inSur.optBoolean("allowOnline", false)
                                    : curSur.optBoolean("allowOnline", false));
                    outSur.put("embedLocation",
                            inSur != null && inSur.has("embedLocation")
                                    ? inSur.optBoolean("embedLocation", false)
                                    : curSur.optBoolean("embedLocation", false));
                    merged.put("surveillance", outSur);
                }

                // Parking Intelligence flow. Written only once the user has set
                // it (a save from the dashcam / sentry pages must neither create
                // nor drop it — dropping it would silently revert the parking
                // page's choice to "inherit").
                if (delta.has("parking") || current.has("parking")) {
                    JSONObject curPark = current.optJSONObject("parking");
                    if (curPark == null) curPark = new JSONObject();
                    JSONObject inPark = delta.optJSONObject("parking");
                    JSONObject outPark = new JSONObject();
                    outPark.put("enabled",
                            inPark != null && inPark.has("enabled")
                                    ? inPark.optBoolean("enabled", false)
                                    : curPark.optBoolean("enabled", false));
                    outPark.put("allowOnline",
                            inPark != null && inPark.has("allowOnline")
                                    ? inPark.optBoolean("allowOnline", false)
                                    : curPark.optBoolean("allowOnline", false));
                    merged.put("parking", outPark);
                }

                // Advanced sub-object — preserve cooldown when the caller
                // writes a new customNominatimBase. Cooldown is set
                // internally by NominatimRateLimiter; the web caller has
                // no business clearing it, and now the lock above
                // guarantees we read the latest cooldown value.
                if (delta.has("advanced") || current.has("advanced")) {
                    JSONObject curAdv = current.optJSONObject("advanced");
                    if (curAdv == null) curAdv = new JSONObject();
                    JSONObject inAdv = delta.optJSONObject("advanced");
                    JSONObject outAdv = new JSONObject();
                    if (inAdv != null && inAdv.has("customNominatimBase")) {
                        String url = inAdv.optString("customNominatimBase", "").trim();
                        outAdv.put("customNominatimBase", url);
                    } else {
                        outAdv.put("customNominatimBase",
                                curAdv.optString("customNominatimBase", ""));
                    }
                    outAdv.put("nominatimCooldownUntilMs",
                            curAdv.optLong("nominatimCooldownUntilMs", 0L));
                    merged.put("advanced", outAdv);
                }

                ok = com.overdrive.app.config.UnifiedConfigManager
                        .setGeocoding(merged);
                readBack = com.overdrive.app.config.UnifiedConfigManager.getGeocoding();
            }

            JSONObject response = new JSONObject();
            response.put("success", ok);
            JSONObject readRec = readBack.optJSONObject("recording");
            JSONObject readSur = readBack.optJSONObject("surveillance");
            JSONObject readAdv = readBack.optJSONObject("advanced");
            JSONObject echoRec = new JSONObject();
            echoRec.put("enabled", readRec != null && readRec.optBoolean("enabled", false));
            echoRec.put("allowOnline", readRec != null && readRec.optBoolean("allowOnline", false));
            echoRec.put("embedLocation", readRec != null && readRec.optBoolean("embedLocation", false));
            JSONObject echoSur = new JSONObject();
            echoSur.put("enabled", readSur != null && readSur.optBoolean("enabled", false));
            echoSur.put("allowOnline", readSur != null && readSur.optBoolean("allowOnline", false));
            echoSur.put("embedLocation", readSur != null && readSur.optBoolean("embedLocation", false));
            JSONObject echoAdv = new JSONObject();
            echoAdv.put("customNominatimBase",
                    readAdv != null ? readAdv.optString("customNominatimBase", "") : "");
            response.put("recording", echoRec);
            response.put("surveillance", echoSur);
            response.put("parking", parkingGeocodingView(readBack));
            response.put("advanced", echoAdv);
            HttpResponse.sendJson(out, response.toString());
        } catch (Exception e) {
            CameraDaemon.log("Error setting geocoding: " + e.getMessage());
            HttpResponse.sendJsonError(out, e.getMessage());
        }
    }

    /** Restart a running OEM pipeline so mirrored quality/codec/fps apply (async). */
    private static void scheduleOemQualityRestart() {
        com.overdrive.app.camera.OemDashcamPipeline live =
            CameraDaemon.getOemDashcamPipeline();
        if (live != null && live.isRunning()) {
            // Route through LIFECYCLE_EXEC so the restart serializes against picker
            // applies. Use applyTriggerLifecycleFromUcm instead of applyLifecycle(true)
            // so the desired-state computation reads the user's current
            // oemRecordingMode + oemSurveillanceMode rather than hardcoding
            // recordingDesired=true. Without this, a user with rec=off + surv=smart
            // would silently start recording a dvr_*.mp4 every time they change
            // quality/codec/fps. Mirrors the OemDashcamApiHandler.handlePost
            // restart:true path (OemDashcamApiHandler.java around line 618-625).
            com.overdrive.app.server.OemDashcamApiHandler.LIFECYCLE_EXEC.execute(() -> {
                try {
                    com.overdrive.app.server.OemDashcamApiHandler
                        .forceRestartPipelineFromCurrentIntent();
                } catch (Exception e) {
                    // Best-effort — quality apply itself already succeeded; restart
                    // failure leaves the user with their old encoder settings until
                    // the next mode change or ACC cycle.
                    android.util.Log.w("QualitySettings",
                        "OEM dashcam quality-mirror restart failed: " + e.getMessage());
                }
            });
        }
    }
}
