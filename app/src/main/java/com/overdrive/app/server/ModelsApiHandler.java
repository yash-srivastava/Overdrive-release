package com.overdrive.app.server;

import com.overdrive.app.battery.BatteryChemistryMetadata;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.config.VehicleModelSelection;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Models API Handler — manages 3D vehicle models for the vehicle-control page.
 *
 * The default model (seal.glb) ships inside the APK. Other BYD models are
 * downloaded on demand from a public GitHub release and persisted to
 * {@link #MODELS_DIR} so subsequent loads are offline.
 *
 * Endpoints:
 *   GET  /api/models/list              — manifest entries + per-model download status
 *   POST /api/models/download?id=ID    — start a background download (idempotent)
 *   GET  /api/models/status?id=ID      — poll progress for an in-flight download
 *
 * Downloads run on a small dedicated pool. Progress state lives in {@link #downloads}
 * and is keyed by model id. Files are written to a .tmp sibling first and renamed
 * atomically only after the SHA-256 matches the manifest, so a half-download never
 * pollutes the cache and a hash mismatch never replaces a good file.
 */
public class ModelsApiHandler {

    private static final String TAG = "ModelsApiHandler";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    public static final String MODELS_DIR = com.overdrive.app.util.ScratchRoot.path("overdrive/models");

    // Manifest path inside the extracted web assets — bundled copy ships with the APK
    // and is the offline-safe baseline.
    private static final String MANIFEST_BUNDLED_PATH = com.overdrive.app.util.ScratchRoot.path("web/shared/models/manifest.json");
    // Cached remote manifest. Persisted across app updates so an offline boot still
    // shows the most recently-seen model list. Promoted in front of the bundled copy
    // by readManifest() whenever its top-level "version" is newer.
    private static final String MANIFEST_REMOTE_CACHE = com.overdrive.app.util.ScratchRoot.path("overdrive/models/manifest.json");
    // GitHub release manifest URL — same baseUrl convention as the GLBs themselves.
    private static final String MANIFEST_REMOTE_URL =
            "https://github.com/yash-srivastava/Overdrive-release/releases/download/models-v1/manifest.json";

    // Two concurrent downloads is plenty — the BYD AVN's storage and LTE both serialize anyway.
    private static final ExecutorService downloadExec = Executors.newFixedThreadPool(2,
            com.overdrive.app.daemon.DaemonThreads.factory("ModelDownload", com.overdrive.app.daemon.DaemonThreads.Work.CLOUD));

    // Per-model download state. Concurrent because handler threads read while downloader writes.
    private static final ConcurrentHashMap<String, DownloadState> downloads = new ConcurrentHashMap<>();
    // Avoid re-hashing every cached GLB on repeated /list and /status calls.
    // The key includes file metadata plus the manifest hash, so either an APK
    // manifest update or an on-disk replacement forces a fresh validation.
    private static final ConcurrentHashMap<String, Boolean> cachedModelValidations =
            new ConcurrentHashMap<>();
    private static final Object MODEL_SELECTION_LOCK = new Object();

    static {
        // A folder made owner-only by an earlier version stays that way until the next download; open it now.
        openToApps(new File(MODELS_DIR));
    }

    public static final class SelectedModelConfigUnavailableException
            extends IllegalStateException {
        SelectedModelConfigUnavailableException(Throwable cause) {
            super("Durable selected-model config is unavailable", cause);
        }
    }

    // Last successful manifest fetch's ETag — used to send If-None-Match on subsequent
    // refreshes. In-memory only; lost on process restart, which just means one extra
    // full fetch on the next refresh (still cheap, ~3KB body). Volatile because the
    // refresh handler can run concurrently from multiple WebView clients.
    private static volatile String lastManifestEtag = null;
    private static volatile long lastSuccessfulRefreshMs = 0;

    private static class DownloadState {
        volatile String state = "idle";        // idle | downloading | done | error
        volatile long bytesDownloaded = 0;
        volatile long totalBytes = 0;
        volatile String error = null;          // English, for logs
        volatile String errorCode = null;      // storage | http | corrupt | network | failed (web maps it)

        JSONObject toJson() throws Exception {
            JSONObject j = new JSONObject();
            j.put("state", state);
            j.put("bytesDownloaded", bytesDownloaded);
            j.put("totalBytes", totalBytes);
            int pct = totalBytes > 0 ? (int) ((bytesDownloaded * 100) / totalBytes) : 0;
            j.put("percent", pct);
            if (error != null) j.put("error", error);
            if (errorCode != null) j.put("errorCode", errorCode);
            return j;
        }
    }

    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        // Strip query string for matching, keep raw `path` for parsing ?id=
        String pathOnly = path.contains("?") ? path.substring(0, path.indexOf("?")) : path;

        if (pathOnly.equals("/api/models/list") && method.equals("GET")) {
            handleList(out);
            return true;
        }
        // Accept GET as well as POST. The endpoint is idempotent (in-flight
        // downloads return {ok:true,inFlight:true} on subsequent calls) and
        // making it method-agnostic protects against stale cached JS, browser
        // prefetchers, and ad-hoc curl debugging.
        if (pathOnly.equals("/api/models/download")
                && (method.equals("POST") || method.equals("GET"))) {
            handleDownload(out, queryParam(path, "id"));
            return true;
        }
        if (pathOnly.equals("/api/models/status") && method.equals("GET")) {
            handleStatus(out, queryParam(path, "id"));
            return true;
        }
        // User's persisted model + color selection. Stored in unified config so the
        // same selection follows the user across AVN and phone-over-tunnel access.
        if (pathOnly.equals("/api/models/selected") && method.equals("GET")) {
            handleGetSelected(out);
            return true;
        }
        if (pathOnly.equals("/api/models/selected") && method.equals("POST")) {
            handleSetSelected(out, body);
            return true;
        }
        // Vehicle render for a model id — the same drawable the native Dashboard uses.
        if (pathOnly.equals("/api/models/art") && method.equals("GET")) {
            handleGetArt(out, queryParam(path, "id"));
            return true;
        }
        // Effective manifest (cached-remote if newer, else bundled). The JS calls this
        // instead of reading the bundled .json directly so users with a remote-cached
        // copy see the up-to-date model list across reloads.
        if (pathOnly.equals("/api/models/manifest") && method.equals("GET")) {
            handleGetManifest(out);
            return true;
        }
        // Fire-and-forget revalidate. JS calls this on every page load; we fetch
        // the remote manifest, replace the cache if version > current, and respond
        // with whichever wins. Network failures fall through to the cached/bundled
        // copy so this never blocks the UI.
        if (pathOnly.equals("/api/models/manifest/refresh") && method.equals("POST")) {
            handleRefreshManifest(out);
            return true;
        }
        return false;
    }

    private static void handleGetManifest(OutputStream out) throws Exception {
        JSONObject manifest = readManifest();
        if (manifest == null) {
            HttpResponse.sendJsonError(out, Messages.get("errors.models_no_manifest"));
            return;
        }
        HttpResponse.sendJson(out, manifest.toString());
    }

    /** Outcome of one remote-manifest fetch attempt. */
    private static class RemoteFetchResult {
        enum Status { OK, NOT_MODIFIED, FAILED }
        final Status status;
        final JSONObject manifest;  // populated only on OK
        final String etag;          // populated when server returned one (OK or NOT_MODIFIED)
        RemoteFetchResult(Status s, JSONObject m, String e) { status = s; manifest = m; etag = e; }
    }

    private static void handleRefreshManifest(OutputStream out) throws Exception {
        JSONObject before = readManifest();
        int beforeVersion = before != null ? before.optInt("version", 0) : 0;
        RemoteFetchResult result = fetchRemoteManifest(lastManifestEtag);
        boolean updated = false;
        boolean stale = false;

        if (result.status == RemoteFetchResult.Status.OK && result.manifest != null) {
            int remoteVersion = result.manifest.optInt("version", 0);
            // Strictly-newer rule: equal versions mean no-op, older means someone rolled
            // the release back and we shouldn't clobber a locally-cached newer copy.
            if (remoteVersion > beforeVersion) {
                if (writeRemoteCache(result.manifest)) {
                    updated = true;
                    logger.info(TAG + ": manifest updated v" + beforeVersion + " -> v" + remoteVersion);
                }
            }
            if (result.etag != null) lastManifestEtag = result.etag;
            lastSuccessfulRefreshMs = System.currentTimeMillis();
        } else if (result.status == RemoteFetchResult.Status.NOT_MODIFIED) {
            // 304 — server confirmed our cached copy is current. No body transferred,
            // no cache write. Successful refresh, just nothing to update.
            lastSuccessfulRefreshMs = System.currentTimeMillis();
        } else {
            // FAILED — network down, GitHub unreachable, malformed response, etc.
            // Surface to the JS so the dropdown can show a stale indicator. The user
            // still has a working app; this just means new models may not be visible.
            stale = true;
        }

        JSONObject response = new JSONObject();
        response.put("updated", updated);
        response.put("stale", stale);
        response.put("version", updated ? result.manifest.optInt("version", 0) : beforeVersion);
        response.put("lastSuccessfulRefreshMs", lastSuccessfulRefreshMs);
        // Return the manifest only when it actually changed — saves payload on the
        // common no-change path. JS already has the current manifest from /api/models/manifest.
        if (updated) response.put("manifest", result.manifest);
        HttpResponse.sendJson(out, response.toString());
    }

    private static RemoteFetchResult fetchRemoteManifest(String ifNoneMatch) {
        HttpURLConnection conn = null;
        try {
            conn = openWithRedirects(MANIFEST_REMOTE_URL, 5, ifNoneMatch);
            int code = conn.getResponseCode();

            if (code == 304) {
                // Caller's cached copy is current. No body to read.
                return new RemoteFetchResult(RemoteFetchResult.Status.NOT_MODIFIED, null, ifNoneMatch);
            }
            if (code / 100 != 2) {
                logger.warn(TAG + ": remote manifest HTTP " + code);
                return new RemoteFetchResult(RemoteFetchResult.Status.FAILED, null, null);
            }

            String etag = conn.getHeaderField("ETag");
            try (InputStream in = conn.getInputStream();
                 java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
                String json = new String(baos.toByteArray(), "UTF-8");
                JSONObject parsed = (JSONObject) new JSONTokener(json).nextValue();
                if (!parsed.has("version") || parsed.optJSONArray("models") == null) {
                    logger.warn(TAG + ": remote manifest missing required fields");
                    return new RemoteFetchResult(RemoteFetchResult.Status.FAILED, null, null);
                }
                return new RemoteFetchResult(RemoteFetchResult.Status.OK, parsed, etag);
            }
        } catch (Exception e) {
            logger.warn(TAG + ": remote manifest fetch failed: " + e.getMessage());
            return new RemoteFetchResult(RemoteFetchResult.Status.FAILED, null, null);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean writeRemoteCache(JSONObject manifest) {
        File cache = new File(MANIFEST_REMOTE_CACHE);
        File parent = cache.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        openToApps(parent);

        File tmp = new File(parent, cache.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(manifest.toString(2).getBytes("UTF-8"));
            fos.getFD().sync();
            if (cache.exists()) cache.delete();
            if (!tmp.renameTo(cache)) {
                tmp.delete();
                return false;
            }
            cache.setReadable(true, false);
            return true;
        } catch (Exception e) {
            logger.warn(TAG + ": writeRemoteCache failed: " + e.getMessage());
            tmp.delete();
            return false;
        }
    }

    private static void handleGetSelected(OutputStream out) throws Exception {
        JSONObject vehicle = UnifiedConfigManager.getVehicle();
        // Validate modelId against the manifest — if a previously-saved model has been
        // removed in a later release, fall back to the manifest's default rather than
        // returning a dead id that will fail at load time.
        JSONObject manifest = readManifest();
        String defaultId = manifest != null ? manifest.optString("default", "seal") : "seal";
        String rawModelId = vehicle.optString("modelId", "");
        String modelSource = VehicleModelSelection.normalizeSource(
                vehicle.optString("modelSource", ""), rawModelId);
        String selectedModelId = VehicleModelSelection.resolvedModelId(
                rawModelId, modelSource);
        if (selectedModelId != null
                && manifest != null
                && findModel(manifest, selectedModelId) == null) {
            selectedModelId = null;
            modelSource = VehicleModelSelection.SOURCE_UNSET;
        }
        String modelId = selectedModelId != null
                ? selectedModelId
                : displayFallback(rawModelId, manifest, defaultId);
        JSONObject response = new JSONObject();
        response.put("modelId", modelId);
        response.put("selectedModelId",
                selectedModelId != null ? selectedModelId : JSONObject.NULL);
        response.put("modelSource", modelSource);
        response.put("color", vehicle.optString("color", "#E8E8EC"));
        // The interior colour of the car pictures (OverDrive Launcher, dashboard); "" is the model's own.
        response.put("interior", vehicle.optString("interior", ""));
        // driveSide controls which front-axis door each BYD HAL area code
        // labels as "Front-left" vs "Front-right" in notifications. The
        // notifications page reads this field to paint the LHD/RHD picker.
        response.put("driveSide", vehicle.optString("driveSide", "rhd"));
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * The car to draw when the owner hasn't confirmed one: the config's own model when the manifest has it (the
     * platform's default, written unconfirmed: the Sealion 7 on DiLink 5, the Seal elsewhere), else the manifest's
     * default. The OverDrive Launcher draws the config's model too, so every car picture shows the same car; without
     * this a DiLink 5 car's web page and cluster showed a Seal while its launcher showed a Sealion 7.
     * {@code selectedModelId} stays null: camera and battery logic never take this for the owner's choice.
     */
    public static String displayFallback(String rawModelId, JSONObject manifest, String defaultId) {
        String raw = rawModelId != null ? rawModelId.trim() : "";
        if (!raw.isEmpty() && (manifest == null || findModel(manifest, raw) != null)) return raw;
        return defaultId;
    }

    /**
     * Stream the vehicle render for {@code id} as image/webp. VehicleArt maps
     * every id it doesn't recognise (including null) onto a generic drawable,
     * so this only 404s when our resource table can't be reached at all.
     */
    private static void handleGetArt(OutputStream out, String id) throws Exception {
        android.content.res.Resources res = appResources();
        if (res == null) {
            HttpResponse.sendError(out, 503, "App resources unavailable");
            return;
        }
        int drawableId = com.overdrive.app.ui.vehicle.VehicleArt.INSTANCE.drawableFor(id);
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        try (InputStream in = res.openRawResource(drawableId)) {
            byte[] chunk = new byte[8192];
            int count;
            while ((count = in.read(chunk)) != -1) {
                buffer.write(chunk, 0, count);
            }
        } catch (Exception e) {
            logger.warn(TAG + ": art read failed for id=" + id + ": " + e.getMessage());
            HttpResponse.sendError(out, 404, "Art not found");
            return;
        }
        HttpResponse.sendImageBytes(out, buffer.toByteArray(), "image/webp");
    }

    private static volatile android.content.res.Resources appResources = null;

    /**
     * Our own resource table.
     *
     * <p>In the app process the shared context already owns it. In the uid-2000
     * daemon it does not: its context is created for com.android.shell, so
     * {@code getResources()} returns SHELL's table and every
     * {@code R.drawable.*} lookup throws NotFoundException. Wrapping the
     * daemon's APK-backed AssetManager in a Resources gives the real table.
     */
    private static android.content.res.Resources appResources() {
        android.content.res.Resources cached = appResources;
        if (cached != null) return cached;

        // Probe rather than compare package names: the daemon's context wrapper
        // reports our package even when its resources belong to shell.
        android.content.Context ctx = CameraDaemon.getAppContext();
        if (ctx != null) {
            try {
                android.content.res.Resources direct = ctx.getResources();
                direct.getResourceName(com.overdrive.app.R.drawable.vehicle_fallback);
                appResources = direct;
                return direct;
            } catch (Throwable ignored) {
                // Not our table — fall through to the APK-backed one.
            }
        }

        android.content.res.AssetManager assets =
                com.overdrive.app.daemon.CameraDaemon.getApkAssets();
        if (assets == null) return null;
        try {
            android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
            metrics.setToDefaults();
            android.content.res.Configuration config = new android.content.res.Configuration();
            config.setToDefaults();
            android.content.res.Resources built =
                    new android.content.res.Resources(assets, metrics, config);
            appResources = built;
            return built;
        } catch (Throwable t) {
            logger.warn(TAG + ": could not build APK resources: " + t.getMessage());
            return null;
        }
    }

    private static void handleSetSelected(OutputStream out, String body) throws Exception {
        if (body == null || body.isEmpty()) {
            HttpResponse.sendJsonError(out, Messages.get("errors.models_empty_body"));
            return;
        }
        JSONObject incoming;
        try {
            incoming = (JSONObject) new JSONTokener(body).nextValue();
        } catch (Exception e) {
            HttpResponse.sendJsonError(out, Messages.get("errors.models_invalid_json"));
            return;
        }
        JSONObject patch = new JSONObject();
        boolean modelSelectionChanged = false;
        final boolean selectedModelPhev;
        JSONObject manifest = incoming.has("modelId") || incoming.optBoolean("clearModelSelection", false)
                ? readManifest() : null;
        if (incoming.has("modelId")) {
            String id = incoming.optString("modelId");
            // Validate against manifest so a typo or stale client can't poison the config.
            JSONObject selectedModel = manifest != null ? findModel(manifest, id) : null;
            if (manifest != null && selectedModel == null) {
                HttpResponse.sendJsonError(out, Messages.get("errors.models_unknown_id_with_id", id));
                return;
            }
            patch.put("modelId", id);
            patch.put("modelSource", VehicleModelSelection.SOURCE_USER);
            modelSelectionChanged = true;
            selectedModelPhev =
                selectedModel != null && selectedModel.optBoolean("phev", false);
        } else if (incoming.optBoolean("clearModelSelection", false)) {
            selectedModelPhev = false;
            String defaultId = manifest != null
                    ? manifest.optString("default", "seal")
                    : "seal";
            patch.put("modelId", defaultId);
            patch.put("modelSource", VehicleModelSelection.SOURCE_UNSET);
            modelSelectionChanged = true;
        } else {
            selectedModelPhev = false;
        }
        boolean nominalChangeRequested =
            incoming.has("nominalKwh") && !incoming.isNull("nominalKwh");
        // A model pick with "nominalKwh": null saves no typed kWh (an earlier one is cleared), so
        // the car picks among the model's pack sizes.
        boolean nominalClearRequested = modelSelectionChanged
            && incoming.has("nominalKwh") && incoming.isNull("nominalKwh");
        double requestedNominalKwh = Double.NaN;
        if (nominalChangeRequested) {
            if (!modelSelectionChanged) {
                HttpResponse.sendJsonError(
                    out, "nominalKwh requires a model selection");
                return;
            }
            try {
                requestedNominalKwh = incoming.getDouble("nominalKwh");
            } catch (Exception invalidNominal) {
                HttpResponse.sendJsonError(out, "nominalKwh must be a number");
                return;
            }
            double floor = selectedModelPhev ? 5.0 : 15.0;
            if (!Double.isFinite(requestedNominalKwh)
                    || requestedNominalKwh < floor
                    || requestedNominalKwh > 120.0) {
                HttpResponse.sendJsonError(out,
                    Messages.get("errors.models_nominal_kwh_range_with_floor", String.valueOf((int) floor)));
                return;
            }
            patch.put("nominalKwh", requestedNominalKwh);
        }
        if (nominalClearRequested) patch.put("nominalKwh", JSONObject.NULL);
        if (incoming.has("color")) {
            String color = incoming.optString("color", "");
            // Sanity-check: must be a 7-char hex color (#RRGGBB). Anything else gets rejected
            // so the value going to localStorage callers is always renderable.
            if (!color.matches("^#[0-9A-Fa-f]{6}$")) {
                HttpResponse.sendJsonError(out, Messages.get("errors.models_invalid_color"));
                return;
            }
            patch.put("color", color);
        }
        if (incoming.has("interior")) {
            // "#RRGGBB", or "" / "default" for the model's own interior
            String interior = incoming.isNull("interior") ? "" : incoming.optString("interior", "");
            if (interior.equalsIgnoreCase("default")) interior = "";
            if (!interior.isEmpty() && !interior.matches("^#[0-9A-Fa-f]{6}$")) {
                HttpResponse.sendJsonError(out, Messages.get("errors.models_invalid_color"));
                return;
            }
            patch.put("interior", interior);
        }
        if (incoming.has("driveSide")) {
            String side = incoming.optString("driveSide", "").toLowerCase(java.util.Locale.ROOT);
            if (!side.equals("lhd") && !side.equals("rhd")) {
                HttpResponse.sendJsonError(out, Messages.get("errors.models_invalid_drive_side"));
                return;
            }
            patch.put("driveSide", side);
        }
        if (patch.length() == 0) {
            HttpResponse.sendJsonError(out, Messages.get("errors.models_nothing_to_update"));
            return;
        }
        // What the save changes, for the log line below (a pick that never reaches the daemon leaves none).
        JSONObject before;
        try {
            before = UnifiedConfigManager.getVehicle();
        } catch (Throwable unreadable) {
            before = new JSONObject();
        }
        // Picking the car the page shows for the stored model (the owner's pick, or an unset default such as the
        // Sealion 7 on DiLink 5) only makes it the owner's: no capacity lookup, no battery-health reset or re-seed.
        // Sent with a capacity, it stays a model change.
        final boolean confirmsModel = incoming.has("modelId") && !nominalChangeRequested
            && !nominalClearRequested
            && patch.optString("modelId", "").equals(displayFallback(storedModelIdStrict(), readManifest(), null));
        final boolean changesModelSelection = modelSelectionChanged && !confirmsModel;
        final boolean changesNominal = nominalChangeRequested || nominalClearRequested;
        final double replacementNominal = nominalChangeRequested ? requestedNominalKwh : 0;
        final double selectedModelNominal = changesModelSelection
            ? nominalKwhForModelId(patch.optString("modelId", ""))
            : 0;
        final double[] selectedModelPacks = changesModelSelection
            ? packKwhForModelId(patch.optString("modelId", ""))
            : new double[0];
        synchronized (MODEL_SELECTION_LOCK) {
            com.overdrive.app.abrp.SohEstimator modelChangeEstimator = null;
            if (changesModelSelection) {
                com.overdrive.app.monitor.SocHistoryDatabase socDb =
                    com.overdrive.app.monitor.SocHistoryDatabase.getInstance();
                modelChangeEstimator =
                    socDb != null ? socDb.getSohEstimator() : null;
                // Daemon start retries a deferred init only once, so a busy config at boot would
                // block every later pick; retry here, before taking the config lock init() uses.
                if (modelChangeEstimator != null
                        && !modelChangeEstimator.isInitializationReady()) {
                    modelChangeEstimator.init();
                }
            }

            final com.overdrive.app.abrp.SohEstimator estimator =
                modelChangeEstimator;
            final boolean ok;
            try {
                // ConfigBackupService establishes the global lock order as
                // config -> estimator. Hold both through reset, config commit,
                // and reseed so no old-model estimator mutation can land in
                // either crash window.
                ok = UnifiedConfigManager.runUnderConfigLock(() -> {
                    if (!changesModelSelection) {
                        // Checked again under the lock: a model changed meanwhile needs the reset, so fail instead.
                        if (confirmsModel && !patch.optString("modelId", "").equals(storedModelIdStrict().trim())) {
                            throw new IllegalStateException("vehicle model changed during the save");
                        }
                        return UnifiedConfigManager.setVehicle(patch);
                    }
                    if (estimator == null) {
                        throw new IllegalStateException(
                            "SOH estimator is unavailable for model invalidation");
                    }
                    // Capture all config-derived estimator inputs before
                    // acquiring its mutation lock. The stable order is always
                    // config -> estimator.
                    boolean clearTrimNominal = !changesNominal && changesExplicitTrim(
                        manifest, storedModelIdStrict(), patch.optString("modelId", ""));
                    if (clearTrimNominal) {
                        try {
                            patch.put("nominalKwh", JSONObject.NULL);
                        } catch (org.json.JSONException invalidPatch) {
                            throw new IllegalStateException("Could not clear previous trim capacity", invalidPatch);
                        }
                    }
                    final double configuredUserNominal = changesNominal || clearTrimNominal
                        ? replacementNominal : UnifiedConfigManager.readVehicleNominalKwhStrict();
                    final boolean[] configSaved = {false};
                    estimator.runWithEstimatorLock(() -> {
                        if (!estimator.isInitializationReady()) {
                            throw new IllegalStateException(
                                "SOH estimator is unavailable for model invalidation");
                        }
                        // Establish the durable invalidation before publishing
                        // the new model. A crash can therefore leave either the
                        // old model with cleared SOH or the new model with
                        // cleared SOH, never the new model with old-pack state.
                        estimator.resetFromConfigSnapshot(configuredUserNominal);
                        configSaved[0] = UnifiedConfigManager.setVehicle(patch);
                        if (!configSaved[0]) return;
                        try {
                            android.content.Context appCtx =
                                com.overdrive.app.daemon.CameraDaemon.getAppContext();
                            estimator.autoDetectCarModelFromConfigSnapshot(
                                appCtx, selectedModelNominal, selectedModelPacks, selectedModelPhev);
                            estimator.seedInitialEstimate();
                        } catch (Throwable t) {
                            logger.warn(TAG + ": SOH re-seed after model change deferred: "
                                + t.getMessage());
                        }
                    });
                    return configSaved[0];
                });
            } catch (Throwable t) {
                logger.warn(TAG + ": model change transaction failed: "
                    + t.getMessage());
                HttpResponse.sendJsonError(
                    out, Messages.get("errors.models_persist_failed"));
                return;
            }
            if (!ok) {
                HttpResponse.sendJsonError(out, Messages.get("errors.models_persist_failed"));
                return;
            }
        }

        logger.info(TAG + ": vehicle saved: " + vehicleChange(before, patch));
        HttpResponse.sendJson(out, "{\"ok\":true}");
    }

    /**
     * The durable config's vehicle.modelId, whatever its source; "" when absent or unreadable. GET /api/models/selected
     * shows this model whenever the manifest has it ({@link #displayFallback} for an unset one).
     */
    private static String storedModelIdStrict() {
        try {
            JSONObject vehicle = UnifiedConfigManager.readDurableConfigStrict().optJSONObject("vehicle");
            return vehicle != null ? vehicle.optString("modelId", "") : "";
        } catch (Exception unreadable) {
            return "";
        }
    }

    /** The vehicle settings in {@code patch}, each with its value {@code before} it: "color #E8E8EC -> #1E3A5F". */
    static String vehicleChange(JSONObject before, JSONObject patch) {
        StringBuilder sb = new StringBuilder();
        for (String key : new String[] {"modelId", "modelSource", "color", "interior", "driveSide", "nominalKwh"}) {
            if (!patch.has(key)) continue;
            String now = String.valueOf(patch.opt(key));
            String was = before != null && before.has(key) ? String.valueOf(before.opt(key)) : "unset";
            // "" is the model's own interior
            if (now.isEmpty()) now = "default";
            if (was.isEmpty()) was = "default";
            if (sb.length() > 0) sb.append(", ");
            sb.append(key).append(' ').append(was.equals(now) ? now + " (unchanged)" : was + " -> " + now);
        }
        return sb.toString();
    }

    /**
     * The models folder as the apps need it: the main app's own renderer (the dashboard's car, Custom Layouts) reads a
     * downloaded model straight from it, so the folder must be searchable by others, not just the file readable. The
     * daemon's umask may make a fresh folder owner-only, which left a downloaded model (the Sealion 7 and every other
     * model but the bundled Seal) on its stock picture there. Best effort: a folder the daemon doesn't own stays as is.
     */
    static void openToApps(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        try {
            dir.setReadable(true, false);
            dir.setExecutable(true, false);
        } catch (Throwable t) {
            logger.warn(TAG + ": could not open " + dir + " to apps: " + t.getMessage());
        }
    }

    /** Returns true when the GLB exists in the persistent download cache. */
    public static File cachedModelFile(String fileName) {
        if (fileName == null || fileName.contains("/") || fileName.contains("..")) return null;
        File f = new File(MODELS_DIR, fileName);
        return f.exists() && f.isFile() ? f : null;
    }

    /**
     * Returns a cached GLB only when it still matches the effective manifest.
     *
     * <p>This matters across app updates: model releases can replace a GLB
     * without changing its filename. An existence-only cache hit would keep
     * serving the old geometry forever even after the APK ships a newer
     * manifest. Size and SHA-256 validation make the next model load download
     * the replacement automatically.
     */
    private static File validatedCachedModelFile(JSONObject entry) {
        if (entry == null) return null;
        String fileName = entry.optString("file", "");
        File file = cachedModelFile(fileName);
        if (file == null) return null;

        long expectedSize = entry.optLong("sizeBytes", 0);
        String expectedSha = entry.optString("sha256", "");
        String validationKey = file.getAbsolutePath()
                + "|" + file.length()
                + "|" + file.lastModified()
                + "|" + expectedSize
                + "|" + expectedSha.toLowerCase(java.util.Locale.ROOT);
        Boolean cachedResult = cachedModelValidations.get(validationKey);
        if (cachedResult == null) {
            boolean valid = cacheMatchesManifest(
                    file, expectedSize, expectedSha);
            if (cachedModelValidations.size() > 128) {
                cachedModelValidations.clear();
            }
            cachedModelValidations.put(validationKey, valid);
            cachedResult = valid;
            if (!valid) {
                logger.warn(TAG + ": cached model is stale or corrupt: "
                        + fileName);
            }
        }
        return cachedResult ? file : null;
    }

    /** Package-visible for upgrade/cache validation tests. */
    static boolean cacheMatchesManifest(
            File file, long expectedSize, String expectedSha) {
        if (file == null || !file.exists() || !file.isFile()) return false;
        if (expectedSize > 0 && file.length() != expectedSize) return false;
        if (expectedSha == null || expectedSha.isEmpty()) return true;

        try (InputStream in = new FileInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[16384];
            int count;
            while ((count = in.read(buffer)) != -1) {
                md.update(buffer, 0, count);
            }
            return bytesToHex(md.digest()).equalsIgnoreCase(expectedSha);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Look up the canonical pack capacity (kWh) for the user-selected
     * vehicle model from the bundled/cached manifest. Returns 0 when the
     * user hasn't picked a model, the model has no capacity declared,
     * or the manifest can't be read. Used by SohEstimator as a stronger-
     * than-heuristic capacity hint.
     *
     * <p>This is always the GROSS nameplate ({@code nominalKwh}) for every
     * drivetrain. The PHEV {@code remainKwh} is corrected to the gross frame at
     * the read boundary (see {@code BydDataCollector.PHEV_ENERGY_HALF_SCALE_CORRECTION}
     * — the BYD HAL reports PHEV energy at half scale), so the SOH/live formula's
     * {@code remainKwh / SOC} is already gross-framed and its nominal must be gross
     * too. (There is no separate "usable frame" — that was a rationalization of the
     * same half-scale HAL artifact and has been removed.)
     */
    public static double nominalKwhForSelectedModel() {
        final String modelId;
        try {
            modelId = UnifiedConfigManager.getSelectedVehicleModelIdStrict();
        } catch (Exception unavailable) {
            throw new SelectedModelConfigUnavailableException(unavailable);
        }
        return nominalKwhForModelId(modelId);
    }

    /** Best-effort drivetrain hint for capacity validation. Unknown stays false. */
    public static boolean isSelectedModelPhev() {
        try {
            String modelId = UnifiedConfigManager.getSelectedVehicleModelIdStrict();
            if (modelId == null || modelId.isEmpty()) return false;
            JSONObject manifest = readManifest();
            JSONObject model = manifest != null ? findModel(manifest, modelId) : null;
            return model != null && model.optBoolean("phev", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static double nominalKwhForModelId(String modelId) {
        if (modelId == null || modelId.isEmpty()) return 0;
        JSONObject manifest = readManifest();
        if (manifest == null) return 0;
        JSONObject m = findModel(manifest, modelId);
        if (m == null) return 0;
        return m.optDouble("nominalKwh", 0);
    }

    /**
     * Gross nameplate capacity (kWh) for the selected model — the {@code nominalKwh}
     * field. Identical to {@link #nominalKwhForSelectedModel()} now that the SOH
     * pipeline is gross-framed on every drivetrain; kept as a distinct name for
     * call sites (e.g. the capacity-Ah anchor) that explicitly mean "gross
     * nameplate for the physical coulomb-count comparison".
     */
    public static double grossNameplateKwhForSelectedModel() {
        return nominalKwhForSelectedModel();
    }

    /**
     * Pack sizes (kWh) the selected model is sold with ({@code packKwh}); empty when the manifest
     * lists none. {@code nominalKwh} stays the default. Same strict read as the nominal lookup.
     */
    public static double[] packKwhForSelectedModel() {
        final String modelId;
        try {
            modelId = UnifiedConfigManager.getSelectedVehicleModelIdStrict();
        } catch (Exception unavailable) {
            throw new SelectedModelConfigUnavailableException(unavailable);
        }
        return packKwhForModelId(modelId);
    }

    private static double[] packKwhForModelId(String modelId) {
        if (modelId == null || modelId.isEmpty()) return new double[0];
        JSONObject manifest = readManifest();
        JSONObject m = manifest != null ? findModel(manifest, modelId) : null;
        JSONArray listed = m != null ? m.optJSONArray("packKwh") : null;
        if (listed == null) return new double[0];
        double[] out = new double[listed.length()];
        int n = 0;
        for (int i = 0; i < listed.length(); i++) {
            double kwh = listed.optDouble(i, Double.NaN);
            if (Double.isFinite(kwh) && kwh > 0) out[n++] = kwh;
        }
        return java.util.Arrays.copyOf(out, n);
    }

    /**
     * Manufacturer-sourced battery chemistry for the resolved physical vehicle
     * model. A bare manifest label is insufficient: the resolver also verifies
     * official-BYD provenance and the represented nominal-capacity scope. The
     * renderer's cosmetic default is ignored by
     * {@link UnifiedConfigManager#getSelectedVehicleModelId()}, so an unconfigured
     * install returns {@code unknown} rather than assuming its battery is LFP.
     */
    public static String batteryChemistryForSelectedModel() {
        try {
            String modelId = UnifiedConfigManager.getSelectedVehicleModelId();
            if (modelId == null || modelId.isEmpty()) return "unknown";
            JSONObject manifest = readManifest();
            if (manifest == null) return "unknown";
            JSONObject model = findModel(manifest, modelId);
            if (model == null) return "unknown";
            return BatteryChemistryMetadata.resolve(manifest, model);
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static void handleList(OutputStream out) throws Exception {
        JSONObject manifest = readManifest();
        if (manifest == null) {
            HttpResponse.sendJsonError(out, Messages.get("errors.models_manifest_unavailable"));
            return;
        }
        JSONArray models = manifest.optJSONArray("models");
        if (models == null) models = new JSONArray();

        JSONArray result = new JSONArray();
        for (int i = 0; i < models.length(); i++) {
            JSONObject m = models.getJSONObject(i);
            JSONObject o = new JSONObject();
            String id = m.optString("id");
            String file = m.optString("file");
            o.put("id", id);
            o.put("name", m.optString("name", id));
            o.put("file", file);
            o.put("sizeBytes", m.optLong("sizeBytes", 0));
            o.put("bundled", m.optBoolean("bundled", false));

            File cached = validatedCachedModelFile(m);
            o.put("downloaded", m.optBoolean("bundled", false) || cached != null);
            o.put("cachedSizeBytes", cached != null ? cached.length() : 0);

            DownloadState ds = downloads.get(id);
            if (ds != null) o.put("status", ds.toJson());

            result.put(o);
        }

        JSONObject response = new JSONObject();
        response.put("models", result);
        response.put("default", manifest.optString("default", "seal"));
        HttpResponse.sendJson(out, response.toString());
    }

    private static void handleStatus(OutputStream out, String id) throws Exception {
        if (id == null || id.isEmpty()) {
            HttpResponse.sendJsonError(out, Messages.get("errors.models_id_required"));
            return;
        }
        DownloadState ds = downloads.get(id);
        JSONObject response = new JSONObject();
        if (ds == null) {
            // No record — either never started or evicted; report as idle.
            response.put("state", "idle");
            response.put("percent", 0);
        } else {
            response = ds.toJson();
        }
        // Always include up-to-date downloaded flag so JS doesn't have to call /list separately.
        JSONObject manifest = readManifest();
        if (manifest != null) {
            JSONObject entry = findModel(manifest, id);
            if (entry != null) {
                File cached = validatedCachedModelFile(entry);
                response.put("downloaded", entry.optBoolean("bundled", false) || cached != null);
            }
        }
        HttpResponse.sendJson(out, response.toString());
    }

    private static void handleDownload(OutputStream out, String id) throws Exception {
        if (id == null || id.isEmpty()) {
            HttpResponse.sendJsonError(out, Messages.get("errors.models_id_required"));
            return;
        }
        JSONObject manifest = readManifest();
        if (manifest == null) {
            HttpResponse.sendJsonError(out, Messages.get("errors.models_manifest_unavailable"));
            return;
        }
        JSONObject entry = findModel(manifest, id);
        if (entry == null) {
            HttpResponse.sendJsonError(out, Messages.get("errors.models_unknown_id_with_id", id));
            return;
        }

        // Already-cached short-circuit — surface as "done" so the JS poller can resolve immediately
        // even if it bypassed the /list check (e.g. user mashed the dropdown).
        File cached = validatedCachedModelFile(entry);
        if (cached != null || entry.optBoolean("bundled", false)) {
            DownloadState ds = new DownloadState();
            ds.state = "done";
            ds.totalBytes = cached != null ? cached.length() : entry.optLong("sizeBytes", 0);
            ds.bytesDownloaded = ds.totalBytes;
            downloads.put(id, ds);
            HttpResponse.sendJson(out, "{\"ok\":true,\"alreadyCached\":true}");
            return;
        }

        // Idempotency: if a download is already in flight for this id, just acknowledge.
        DownloadState existing = downloads.get(id);
        if (existing != null && "downloading".equals(existing.state)) {
            HttpResponse.sendJson(out, "{\"ok\":true,\"inFlight\":true}");
            return;
        }

        DownloadState fresh = new DownloadState();
        fresh.state = "downloading";
        fresh.totalBytes = entry.optLong("sizeBytes", 0);
        downloads.put(id, fresh);

        String baseUrl = manifest.optString("baseUrl", "");
        String fileName = entry.optString("file");
        String expectedSha = entry.optString("sha256", "");
        long expectedSize = entry.optLong("sizeBytes", 0);

        downloadExec.execute(() -> doDownload(id, baseUrl + fileName, fileName, expectedSize, expectedSha, fresh));

        HttpResponse.sendJson(out, "{\"ok\":true,\"started\":true}");
    }

    private static void doDownload(String id, String url, String fileName, long expectedSize,
                                   String expectedSha, DownloadState ds) {
        File modelsDir = new File(MODELS_DIR);
        if (!modelsDir.exists() && !modelsDir.mkdirs()) {
            ds.errorCode = "storage";
            ds.state = "error";
            ds.error = "Cannot create " + MODELS_DIR;
            logger.warn(TAG + ": mkdir failed for " + MODELS_DIR);
            return;
        }
        openToApps(modelsDir);

        File tmp = null;
        File dest = new File(modelsDir, fileName);

        HttpURLConnection conn = null;
        try {
            // Follow GitHub's redirect (releases hand off to objects.githubusercontent.com).
            conn = openWithRedirects(url, 5);
            if (conn.getResponseCode() / 100 != 2) {
                ds.errorCode = "http";
                ds.state = "error";
                ds.error = "HTTP " + conn.getResponseCode();
                return;
            }
            long contentLength = conn.getContentLengthLong();
            if (contentLength > 0) ds.totalBytes = contentLength;

            MessageDigest md = MessageDigest.getInstance("SHA-256");
            // Several profile IDs may download the same mesh at the same time.
            tmp = File.createTempFile(fileName + ".", ".tmp", modelsDir);

            try (InputStream in = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                    md.update(buf, 0, n);
                    ds.bytesDownloaded += n;
                }
                fos.getFD().sync();
            }

            // Verify size + hash before promoting the tmp file. Either failure is treated
            // as a corrupted download — the partial file is dropped and the user can retry.
            if (expectedSize > 0 && tmp.length() != expectedSize) {
                ds.errorCode = "corrupt";
                ds.state = "error";
                ds.error = "Size mismatch (got " + tmp.length() + ", expected " + expectedSize + ")";
                return;
            }
            if (expectedSha != null && !expectedSha.isEmpty()) {
                String actualSha = bytesToHex(md.digest());
                if (!actualSha.equalsIgnoreCase(expectedSha)) {
                    ds.errorCode = "corrupt";
                    ds.state = "error";
                    ds.error = "SHA-256 mismatch";
                    logger.warn(TAG + ": hash mismatch for " + id + ": got=" + actualSha + " want=" + expectedSha);
                    return;
                }
            }

            tmp.setReadable(true, false);
            if (!tmp.renameTo(dest)) {
                ds.errorCode = "storage";
                ds.state = "error";
                ds.error = "Rename failed";
                return;
            }
            cachedModelValidations.clear();
            ds.state = "done";
            logger.info(TAG + ": downloaded " + id + " -> " + dest.getAbsolutePath() + " (" + dest.length() + " bytes)");
            notifyDownloaded(id); // lv2-drive: tell the rails "models" extension
        } catch (Exception e) {
            ds.errorCode = downloadErrorCode(e);
            ds.state = "error";
            ds.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            logger.warn(TAG + ": download failed for " + id + ": " + e.getMessage());
        } finally {
            if (tmp != null) tmp.delete();
            if (conn != null) conn.disconnect();
        }
    }

    /** "network" when the connection itself failed, else "failed". */
    static String downloadErrorCode(Exception e) {
        return (e instanceof java.net.SocketException
                || e instanceof java.net.SocketTimeoutException
                || e instanceof java.net.UnknownHostException
                || e instanceof javax.net.ssl.SSLException) ? "network" : "failed";
    }

    private static HttpURLConnection openWithRedirects(String urlStr, int maxRedirects) throws Exception {
        return openWithRedirects(urlStr, maxRedirects, null);
    }

    /**
     * Manual redirect chain. We resend If-None-Match on every hop because GitHub
     * 302s to release-assets.githubusercontent.com which is the host that actually
     * checks the ETag — the github.com origin doesn't see that header otherwise.
     */
    private static HttpURLConnection openWithRedirects(String urlStr, int maxRedirects,
                                                       String ifNoneMatch) throws Exception {
        // HttpURLConnection only follows redirects within the same protocol;
        // GitHub releases redirect from https://github.com/... to
        // https://release-assets.githubusercontent.com/... — same protocol, but
        // some Android versions still drop the hop. Follow them manually for safety.
        for (int i = 0; i < maxRedirects; i++) {
            URL url = new URL(urlStr);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "Overdrive/1.0");
            if (ifNoneMatch != null && !ifNoneMatch.isEmpty()) {
                conn.setRequestProperty("If-None-Match", ifNoneMatch);
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new Exception("Redirect with no Location");
                }
                urlStr = loc;
                continue;
            }
            return conn;
        }
        throw new Exception("Too many redirects");
    }

    /**
     * Effective manifest = whichever has the higher "version" between the
     * APK-bundled copy and the remote-cached copy. This way an APK update that
     * ships a newer bundled manifest still wins over an older cache, and a
     * remote update wins over the bundled baseline. If both fail to parse we
     * return null so callers know to fail gracefully.
     */
    private static JSONObject readManifest() {
        JSONObject bundled = readManifestFile(new File(MANIFEST_BUNDLED_PATH));
        JSONObject cached  = readManifestFile(new File(MANIFEST_REMOTE_CACHE));
        if (bundled == null) return cached;
        if (cached  == null) return bundled;
        int bv = bundled.optInt("version", 0);
        int cv = cached.optInt("version", 0);
        return cv > bv ? cached : bundled;
    }

    private static JSONObject readManifestFile(File f) {
        if (!f.exists()) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int totalRead = 0;
            while (totalRead < buf.length) {
                int n = fis.read(buf, totalRead, buf.length - totalRead);
                if (n == -1) break;
                totalRead += n;
            }
            String json = new String(buf, 0, totalRead, "UTF-8");
            JSONObject parsed = (JSONObject) new JSONTokener(json).nextValue();
            // Reject manifests that don't declare a version — without one we can't
            // make the bundled-vs-cached precedence call.
            if (!parsed.has("version") || parsed.optJSONArray("models") == null) {
                logger.warn(TAG + ": manifest at " + f.getAbsolutePath() + " missing required fields");
                return null;
            }
            return parsed;
        } catch (Exception e) {
            logger.warn(TAG + ": failed to read manifest at " + f.getAbsolutePath() + ": " + e.getMessage());
            return null;
        }
    }

    /** Human-readable name of the configured physical vehicle, or null when it is unset. */
    public static String selectedVehicleModelName() {
        try {
            // This accessor excludes the cosmetic renderer default on an unconfigured install.
            return modelNameForId(readManifest(), UnifiedConfigManager.getSelectedVehicleModelId());
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String modelNameForId(JSONObject manifest, String modelId) {
        if (manifest == null || modelId == null || modelId.trim().isEmpty()) return null;
        JSONObject model = findModel(manifest, modelId.trim());
        if (model == null) return null;
        String name = model.optString("name", "").trim();
        return name.isEmpty() ? null : name;
    }

    // A different explicit trim has its own pack and must not inherit the previous car's override.
    static boolean changesExplicitTrim(JSONObject manifest, String previousId, String selectedId) {
        if (manifest == null || selectedId.equals(previousId)) return false;
        JSONObject previous = findModel(manifest, previousId);
        JSONObject selected = findModel(manifest, selectedId);
        return (previous != null && !previous.optString("trim").isEmpty())
            || (selected != null && !selected.optString("trim").isEmpty());
    }

    private static JSONObject findModel(JSONObject manifest, String id) {
        JSONArray arr = manifest.optJSONArray("models");
        if (arr == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject m = arr.optJSONObject(i);
            if (m != null && id.equals(m.optString("id"))) return m;
        }
        return null;
    }

    private static String queryParam(String path, String key) {
        int q = path.indexOf('?');
        if (q < 0) return null;
        String query = path.substring(q + 1);
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            if (key.equals(pair.substring(0, eq))) {
                try {
                    return java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return null;
                }
            }
        }
        return null;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    // ── lv2-drive: hooks for the rails "models" extension (com.overdrive.app.rails.models) ──────────────────────

    /** Hears a model download that finished and passed its size and SHA-256 checks. Called on a download thread. */
    public interface DownloadListener {
        void onModelDownloaded(String id);
    }

    private static volatile DownloadListener downloadListener;

    public static void setDownloadListener(DownloadListener listener) {
        downloadListener = listener;
    }

    private static void notifyDownloaded(String id) {
        // Custom Layouts' feed shows the bundled stand-in until the selected model is on disk: it reads the model
        // again now rather than at its next 30 s re-read.
        try {
            com.overdrive.app.customlayouts.daemon.feed.CustomLayoutsFeed.invalidate();
        } catch (Throwable t) {
            logger.warn(TAG + ": Custom Layouts refresh failed: " + t.getMessage());
        }
        DownloadListener l = downloadListener;
        if (l == null) return;
        try {
            l.onModelDownloaded(id);
        } catch (Throwable t) {
            logger.warn(TAG + ": download listener failed: " + t.getMessage());
        }
    }

    /** The manifest file {@link #readManifest()} uses, or null when neither copy parses. */
    public static File effectiveManifestFile() {
        File bundledFile = new File(MANIFEST_BUNDLED_PATH);
        File cachedFile = new File(MANIFEST_REMOTE_CACHE);
        JSONObject bundled = readManifestFile(bundledFile);
        JSONObject cached = readManifestFile(cachedFile);
        if (bundled == null) return cached != null ? cachedFile : null;
        if (cached == null) return bundledFile;
        return cached.optInt("version", 0) > bundled.optInt("version", 0) ? cachedFile : bundledFile;
    }

    /** The downloaded GLB of model {@code id} when it matches the manifest; null for bundled, unknown or missing models. */
    public static File downloadedModelFile(String id) {
        JSONObject manifest = readManifest();
        JSONObject entry = manifest != null && id != null ? findModel(manifest, id) : null;
        if (entry == null || entry.optBoolean("bundled", false)) return null;
        return validatedCachedModelFile(entry);
    }

    /**
     * Starts downloading model {@code id}, as POST /api/models/download does. Returns "ready" (already on the
     * device), "started", "inFlight", "unknown" (no such model) or "unavailable" (no manifest).
     */
    public static String startDownload(String id) {
        JSONObject manifest = readManifest();
        if (manifest == null) return "unavailable";
        JSONObject entry = id != null ? findModel(manifest, id) : null;
        if (entry == null) return "unknown";
        if (entry.optBoolean("bundled", false) || validatedCachedModelFile(entry) != null) return "ready";
        DownloadState fresh = new DownloadState();
        fresh.state = "downloading";
        fresh.totalBytes = entry.optLong("sizeBytes", 0);
        synchronized (downloads) {
            DownloadState existing = downloads.get(id);
            if (existing != null && "downloading".equals(existing.state)) return "inFlight";
            downloads.put(id, fresh);
        }
        String fileName = entry.optString("file");
        downloadExec.execute(() -> doDownload(id, manifest.optString("baseUrl", "") + fileName, fileName,
                entry.optLong("sizeBytes", 0), entry.optString("sha256", ""), fresh));
        return "started";
    }
}
