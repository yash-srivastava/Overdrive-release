package com.overdrive.app.server;

import com.overdrive.app.storage.ExternalStorageCleaner;
import com.overdrive.app.storage.StorageManager;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * External Storage API Handler - manages SD card and CDR cleanup settings.
 * 
 * SOTA: Auto-cleanup of BYD dashcam (CDR) files to ensure Overdrive has space on SD card.
 * When Overdrive uses SD card for recordings/surveillance, this automatically manages
 * the BYD dashcam files to maintain reserved space.
 * 
 * Endpoints:
 * - GET  /api/storage/external          - Get SD card and CDR status
 * - POST /api/storage/external/config   - Update cleanup configuration
 * - POST /api/storage/external/cleanup  - Trigger manual cleanup
 * - GET  /api/storage/external/preview  - Preview what would be deleted
 * - POST /api/storage/external/refresh  - Refresh SD card detection
 * - GET  /api/storage/external/format/target - Read-only card identity (JWT only)
 * - POST /api/storage/external/format   - Queue destructive format (JWT, same-origin if present)
 * - GET  /api/storage/external/format/status - Poll background job status (JWT)
 */
public class ExternalStorageApiHandler {

    /** Throttle for the auto-refresh in getExternalStorageStatus. Mirrors the
     *  same guard on /api/settings/storage (QualitySettingsApiHandler's
     *  AUTO_REFRESH_MIN_INTERVAL_MS) — without it, any install WITHOUT an SD
     *  card satisfies {@code !isSdCardAvailable()} forever, so every poll of
     *  this endpoint (the settings pages hit it every 10s) forked
     *  `sm list-volumes`, parsed /proc/mounts and walked two sysfs trees while
     *  holding StorageManager's mountLock — stalling storage-type changes and
     *  the mount path. 30s is well below the time scale of a physical
     *  insert/remove, and POST /api/storage/external/refresh still forces an
     *  immediate uncached rescan. */
    private static volatile long lastAutoRefreshMs = 0L;
    private static final long AUTO_REFRESH_MIN_INTERVAL_MS = 30_000L;

    /**
     * Handle external storage API requests.
     * 
     * @param path Request path (after /api/storage/external)
     * @param method HTTP method
     * @param body Request body (for POST)
     * @param out Output stream
     * @return true if handled
     */
    public static boolean handle(String path, String method, String body, OutputStream out) throws Exception {
        
        if (path.equals("/api/storage/external") && method.equals("GET")) {
            getExternalStorageStatus(out);
            return true;
        }
        
        if (path.equals("/api/storage/external/config") && method.equals("POST")) {
            updateConfig(body, out);
            return true;
        }
        
        if (path.equals("/api/storage/external/cleanup") && method.equals("POST")) {
            if (!StepUpGate.requireBundle("storage", Messages.get("stepup.delete_old_dashcam_files"), out)) return true;
            triggerCleanup(body, out);
            return true;
        }
        
        if (path.startsWith("/api/storage/external/preview") && method.equals("GET")) {
            // Parse query params from path if present
            Map<String, String> params = new java.util.HashMap<>();
            int queryIdx = path.indexOf('?');
            if (queryIdx > 0) {
                String query = path.substring(queryIdx + 1);
                for (String param : query.split("&")) {
                    String[] kv = param.split("=", 2);
                    if (kv.length == 2) {
                        params.put(kv[0], kv[1]);
                    }
                }
            }
            previewCleanup(params, out);
            return true;
        }
        
        if (path.equals("/api/storage/external/refresh") && method.equals("POST")) {
            refreshPaths(out);
            return true;
        }

        if (path.equals("/api/storage/external/format/target") && method.equals("GET")) {
            com.overdrive.app.storage.SdCardFormatter.Preview preview =
                    com.overdrive.app.storage.SdCardFormatter.getInstance().targetPreview();
            com.overdrive.app.storage.SdCardFormatter.Target target = preview.target;
            JSONObject response = new JSONObject();
            // A mounted volume is not necessarily the built-in SD slot. Fail
            // closed unless sysfs supplies a physical SD media identity.
            boolean eligible = target != null && target.identityVerifiable;
            response.put("success", eligible);
            if (target != null) {
                response.put("uuid", target.uuid);
                response.put("label", "/storage/" + target.uuid);
                response.put("capacityBytes", target.capacityBytes);
                response.put("usedBytes", target.usedBytes);
                response.put("identityVerifiable", target.identityVerifiable);
                response.put("identityToken", target.identityToken);
                if (!eligible) {
                    response.put("error", "Cannot verify SD media identity on this firmware; format blocked.");
                    response.put("reasonCode", preview.reasonCode);
                }
            } else {
                response.put("error", "SD card preview is unavailable (" + preview.reasonCode + ").");
                response.put("reasonCode", preview.reasonCode);
            }
            sendFormatJson(out, eligible ? 200 : 409, response);
            return true;
        }

        if (path.equals("/api/storage/external/format/status") && method.equals("GET")) {
            com.overdrive.app.storage.SdCardFormatter.Job job =
                    com.overdrive.app.storage.SdCardFormatter.getInstance().status();
            JSONObject response = new JSONObject();
            response.put("success", true);
            response.put("jobId", job.id);
            response.put("state", job.state);
            response.put("message", job.message);
            response.put("reasonCode", com.overdrive.app.storage.SdCardFormatter.reasonCode(job.message));
            sendFormatJson(out, 200, response);
            return true;
        }

        if (path.equals("/api/storage/external/format") && method.equals("POST")) {
            // The identity token names the card; the step-up confirms who asks.
            if (!StepUpGate.requireBundle("storage", Messages.get("stepup.format_the_sd_card"), out)) return true;
            formatSdCard(body, out);
            return true;
        }
        
        return false;
    }
    
    /** Queue once and answer immediately; the native bridge times out at 10 seconds. */
    private static void formatSdCard(String body, OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject request = new JSONObject(body == null ? "{}" : body);
            if (!request.optBoolean("confirmed", false)
                    || !request.optString("expectedUuid", "").matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
                    || !request.optString("expectedIdentityToken", "").matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                response.put("success", false);
                response.put("error", "Explicit confirmation, SD UUID, and physical media token are required.");
                sendFormatJson(out, 400, response);
                return;
            }
            String uuid = request.getString("expectedUuid");
            com.overdrive.app.daemon.CameraDaemon.log("SD format: request for " + uuid);
            com.overdrive.app.storage.SdCardFormatter.Job job =
                    com.overdrive.app.storage.SdCardFormatter.getInstance().submit(
                            uuid, request.getString("expectedIdentityToken"),
                            request.optBoolean("stopFactoryDvr", false));
            response.put("success", "running".equals(job.state));
            response.put("jobId", job.id);
            response.put("state", job.state);
            response.put("message", job.message);
            response.put("reasonCode", com.overdrive.app.storage.SdCardFormatter.reasonCode(job.message));
            sendFormatJson(out, "running".equals(job.state) ? 202 : 409, response);
        } catch (Exception e) {
            response.put("success", false);
            response.put("error", e.getMessage() == null ? "Unable to queue SD format." : e.getMessage());
            sendFormatJson(out, 400, response);
        }
    }

    /**
     * GET /api/storage/external
     * Returns SD card status, CDR info, and cleanup configuration.
     */
    private static void getExternalStorageStatus(OutputStream out) throws Exception {
        ExternalStorageCleaner cleaner = ExternalStorageCleaner.getInstance();
        StorageManager storage = StorageManager.getInstance();
        
        // SOTA: Refresh SD card detection if not currently available
        // This handles the case where SD card was inserted after app start.
        // Throttled — see AUTO_REFRESH_MIN_INTERVAL_MS.
        long now = System.currentTimeMillis();
        if (!cleaner.isSdCardAvailable()
                && (now - lastAutoRefreshMs) > AUTO_REFRESH_MIN_INTERVAL_MS) {
            lastAutoRefreshMs = now;
            cleaner.refresh();
            // Off the request thread (seconds on slow units); the next poll sees it.
            storage.refreshSdCardAsync();
        }
        
        JSONObject response = new JSONObject();
        response.put("success", true);
        
        // SD Card info
        response.put("sdCardAvailable", cleaner.isSdCardAvailable());
        response.put("sdCardPath", cleaner.getSdCardPath());
        
        if (cleaner.isSdCardAvailable()) {
            long sdFree = cleaner.getSdCardFreeSpace();
            long sdTotal = cleaner.getSdCardTotalSpace();
            response.put("sdCardFree", sdFree);
            response.put("sdCardTotal", sdTotal);
            response.put("sdCardFreeFormatted", ExternalStorageCleaner.formatSize(sdFree));
            response.put("sdCardTotalFormatted", ExternalStorageCleaner.formatSize(sdTotal));
            response.put("sdCardUsedPercent", sdTotal > 0 ? 
                Math.round((sdTotal - sdFree) * 100.0 / sdTotal) : 0);
        }
        
        // CDR info
        response.put("cdrPath", cleaner.getCdrPath());
        
        if (cleaner.getCdrPath() != null) {
            long cdrUsage = cleaner.getCdrUsage();
            int cdrCount = cleaner.getCdrFileCount();
            long protectedSize = cleaner.getProtectedSize();
            long deletableSize = cleaner.getDeletableSize();
            
            response.put("cdrUsage", cdrUsage);
            response.put("cdrUsageFormatted", ExternalStorageCleaner.formatSize(cdrUsage));
            response.put("cdrFileCount", cdrCount);
            response.put("cdrProtectedSize", protectedSize);
            response.put("cdrProtectedFormatted", ExternalStorageCleaner.formatSize(protectedSize));
            response.put("cdrDeletableSize", deletableSize);
            response.put("cdrDeletableFormatted", ExternalStorageCleaner.formatSize(deletableSize));
        }
        
        // Cleanup configuration
        response.put("cleanupEnabled", cleaner.isEnabled());
        // Choosing the SD card for recordings or Sentry turns it on (StorageManager.autoEnableCdrCleanup).
        response.put("sdTurnsCleanupOn", !cleaner.isEnabled() && !cleaner.wasTurnedOffByUser());
        response.put("reservedSpaceMb", cleaner.getReservedSpaceMb());
        response.put("protectedHours", cleaner.getProtectedHours());
        response.put("minFilesKeep", cleaner.getMinFilesKeep());
        response.put("monitoringActive", cleaner.isMonitoringActive());
        
        // Statistics
        response.put("totalBytesFreed", cleaner.getTotalBytesFreed());
        response.put("totalBytesFreedFormatted", ExternalStorageCleaner.formatSize(cleaner.getTotalBytesFreed()));
        response.put("totalFilesDeleted", cleaner.getTotalFilesDeleted());
        response.put("lastCleanupTime", cleaner.getLastCleanupTime());
        
        // SOTA: Show if Overdrive is using SD card (auto-enable recommendation)
        boolean overdriveUsesSdCard = storage.getRecordingsStorageType() == StorageManager.StorageType.SD_CARD ||
                                       storage.getSurveillanceStorageType() == StorageManager.StorageType.SD_CARD;
        response.put("overdriveUsesSdCard", overdriveUsesSdCard);
        response.put("recommendAutoCleanup", overdriveUsesSdCard && !cleaner.isEnabled());
        
        sendJson(out, 200, response);
    }

    /** The change lets the cleaner delete more BYD dashcam files than it does now. */
    static boolean cleansMore(JSONObject c, ExternalStorageCleaner cleaner) {
        return (c.optBoolean("enabled", false) && !cleaner.isEnabled())
                || c.optLong("reservedSpaceMb", Long.MIN_VALUE) > cleaner.getReservedSpaceMb()
                || c.optInt("protectedHours", Integer.MAX_VALUE) < cleaner.getProtectedHours()
                || c.optInt("minFilesKeep", Integer.MAX_VALUE) < cleaner.getMinFilesKeep();
    }

    /**
     * POST /api/storage/external/config
     * Update cleanup configuration.
     * Body: { enabled, reservedSpaceMb, protectedHours, minFilesKeep }
     */
    private static void updateConfig(String body, OutputStream out) throws Exception {
        ExternalStorageCleaner cleaner = ExternalStorageCleaner.getInstance();
        
        try {
            JSONObject config = new JSONObject(body);
            if (cleansMore(config, cleaner)
                    && !StepUpGate.requireBundle("storage", Messages.get("stepup.delete_old_dashcam_files"), out)) return;

            // Batch the up-to-four field updates into ONE persist: apply each
            // field without saving (the *NoSave setters clamp + mutate only),
            // then saveConfig() once. Avoids four sequential UCM file-lock
            // round-trips per POST. The monitoring side-effect of `enabled`
            // (start/stopMonitoring) is decoupled from the persist and applied
            // after the single save.
            boolean enabledChanged = false;
            boolean enabledValue = cleaner.isEnabled();
            if (config.has("enabled")) {
                enabledValue = config.getBoolean("enabled");
                cleaner.setEnabledNoSave(enabledValue);
                cleaner.noteUserChoice(enabledValue);
                enabledChanged = true;
            }
            if (config.has("reservedSpaceMb")) {
                cleaner.setReservedSpaceMbNoSave(config.getLong("reservedSpaceMb"));
            }
            if (config.has("protectedHours")) {
                cleaner.setProtectedHoursNoSave(config.getInt("protectedHours"));
            }
            if (config.has("minFilesKeep")) {
                cleaner.setMinFilesKeepNoSave(config.getInt("minFilesKeep"));
            }
            cleaner.saveConfig();
            if (enabledChanged) {
                cleaner.applyMonitoringState();
            }
            
            JSONObject response = new JSONObject();
            response.put("success", true);
            response.put("message", Messages.get("messages.external_storage_config_updated"));
            response.put("cleanupEnabled", cleaner.isEnabled());
            response.put("reservedSpaceMb", cleaner.getReservedSpaceMb());
            response.put("protectedHours", cleaner.getProtectedHours());
            response.put("minFilesKeep", cleaner.getMinFilesKeep());
            
            sendJson(out, 200, response);
            
        } catch (Exception e) {
            JSONObject error = new JSONObject();
            error.put("success", false);
            error.put("error", Messages.get("errors.external_storage_invalid_config_with_detail", e.getMessage()));
            sendJson(out, 400, error);
        }
    }
    
    /**
     * POST /api/storage/external/cleanup
     * Trigger manual cleanup.
     * Body (optional): { bytesToFree } - if not specified, uses reserved space calculation
     */
    private static void triggerCleanup(String body, OutputStream out) throws Exception {
        ExternalStorageCleaner cleaner = ExternalStorageCleaner.getInstance();

        // Refuse to force-delete OEM dashcam files when the feature is disabled.
        // Previously this endpoint silently bypassed the user's opt-out; an empty
        // POST or any caller could nuke 500MB+ of OEM recordings even when the
        // user had cleanup off.
        if (!cleaner.isEnabled()) {
            JSONObject err = new JSONObject();
            err.put("success", false);
            err.put("error", Messages.get("errors.external_storage_cleanup_disabled"));
            err.put("hint", "Enable cleanup first via POST /api/storage/external/config");
            sendJson(out, 403, err);
            return;
        }

        ExternalStorageCleaner.CleanupResult result;

        if (body != null && !body.isEmpty()) {
            try {
                JSONObject params = new JSONObject(body);
                long bytesToFree = params.optLong("bytesToFree", 0);
                if (bytesToFree > 0) {
                    result = cleaner.forceCleanup(bytesToFree);
                } else {
                    result = cleaner.ensureReservedSpace();
                }
            } catch (Exception e) {
                result = cleaner.ensureReservedSpace();
            }
        } else {
            // Empty body → run reserved-space-driven cleanup, not a hardcoded
            // 500MB force-delete. The previous default was a footgun: an
            // accidental empty POST silently deleted 500MB of OEM files even
            // when the SD card had plenty of free space.
            result = cleaner.ensureReservedSpace();
        }
        
        JSONObject response = new JSONObject();
        response.put("success", result.isSuccess());
        
        if (result.isSuccess()) {
            response.put("bytesFreed", result.bytesFreed);
            response.put("freedFormatted", ExternalStorageCleaner.formatSize(result.bytesFreed));
            response.put("filesDeleted", result.filesDeleted);
            
            JSONArray deletedArray = new JSONArray();
            for (String fileName : result.deletedFiles) {
                deletedArray.put(fileName);
            }
            response.put("deletedFiles", deletedArray);
            
            // Include updated stats
            response.put("sdCardFree", cleaner.getSdCardFreeSpace());
            response.put("sdCardFreeFormatted", ExternalStorageCleaner.formatSize(cleaner.getSdCardFreeSpace()));
        } else {
            response.put("error", result.error);
        }
        
        sendJson(out, 200, response);
    }
    
    /**
     * GET /api/storage/external/preview
     * Preview what would be deleted.
     * Query params: bytesToFree (optional, default 500MB)
     */
    private static void previewCleanup(Map<String, String> params, OutputStream out) throws Exception {
        ExternalStorageCleaner cleaner = ExternalStorageCleaner.getInstance();
        
        long bytesToFree = 500 * 1024 * 1024; // Default 500MB
        if (params.containsKey("bytesToFree")) {
            try {
                bytesToFree = Long.parseLong(params.get("bytesToFree"));
            } catch (NumberFormatException ignored) {}
        }
        
        List<ExternalStorageCleaner.FileInfo> preview = cleaner.previewCleanup(bytesToFree);
        
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("targetBytes", bytesToFree);
        response.put("targetFormatted", ExternalStorageCleaner.formatSize(bytesToFree));
        
        JSONArray filesArray = new JSONArray();
        long totalSize = 0;
        
        for (ExternalStorageCleaner.FileInfo file : preview) {
            JSONObject fileObj = new JSONObject();
            fileObj.put("name", file.name);
            fileObj.put("size", file.size);
            fileObj.put("sizeFormatted", ExternalStorageCleaner.formatSize(file.size));
            fileObj.put("lastModified", file.lastModified);
            fileObj.put("path", file.path);
            filesArray.put(fileObj);
            totalSize += file.size;
        }
        
        response.put("files", filesArray);
        response.put("fileCount", preview.size());
        response.put("totalSize", totalSize);
        response.put("totalSizeFormatted", ExternalStorageCleaner.formatSize(totalSize));
        
        sendJson(out, 200, response);
    }
    
    /**
     * POST /api/storage/external/refresh
     * Refresh SD card and CDR path detection.
     */
    private static void refreshPaths(OutputStream out) throws Exception {
        ExternalStorageCleaner cleaner = ExternalStorageCleaner.getInstance();
        cleaner.refresh();
        // Explicit user-driven rescan — bypasses and re-arms the auto-refresh
        // throttle so this always does real work, and so the next GET doesn't
        // immediately repeat the discovery we just performed.
        lastAutoRefreshMs = System.currentTimeMillis();

        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("sdCardAvailable", cleaner.isSdCardAvailable());
        response.put("sdCardPath", cleaner.getSdCardPath());
        response.put("cdrPath", cleaner.getCdrPath());
        
        sendJson(out, 200, response);
    }
    
    /**
     * Send JSON response.
     */
    private static void sendFormatJson(OutputStream out, int status, JSONObject json) throws Exception {
        HttpResponse.sendJsonNoCors(out, status, json.toString());
    }

    private static void sendJson(OutputStream out, int status, JSONObject json) throws Exception {
        String body = json.toString();
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        
        String statusText = status == 200 ? "OK" : status == 400 ? "Bad Request" : "Error";
        String response = "HTTP/1.1 " + status + " " + statusText + "\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: " + bodyBytes.length + "\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "\r\n";
        
        out.write(response.getBytes(StandardCharsets.UTF_8));
        out.write(bodyBytes);
        out.flush();
    }
}
