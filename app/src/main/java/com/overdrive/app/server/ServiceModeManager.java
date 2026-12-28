package com.overdrive.app.server;

import android.content.pm.PackageManager;

import com.overdrive.app.automation.ServiceModeAutomationGate;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.util.ScratchRoot;
import com.overdrive.rails.bundle.BundleContract;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Daemon-owned Service Mode lifecycle.
 *
 * <p>Selected third-party packages are disabled by the shell-UID daemon only
 * after PackageManager revalidates each package as a user-installed launchable
 * app on every apply. OverDrive's package state is never changed by Service
 * Mode, and its launcher entry only by a hidden visit.</p>
 *
 * <p>A hidden visit ("Hide OverDrive") pauses every feature, asks the app to
 * turn its own launcher entry off (the shell may not change one component) and,
 * from Android 10, sets the global app-info icons setting to 0. It records both before the first
 * change, re-asserts them on every tick, and restores each exactly at the end,
 * retrying until each is verified.</p>
 *
 * <p>The serviceMode section and the serviceModePreset section (the last
 * visit's choices, which outlive it) are private runtime state. They are
 * excluded from backups and rejected by the generic settings writer; only this
 * manager may update them.</p>
 */
public final class ServiceModeManager {
    private static final String TAG = "ServiceMode";
    private static final String SECTION = "serviceMode";
    private static final String PRESET_SECTION = "serviceModePreset";
    private static final String APP_PACKAGE = "com.overdrive.app";
    /** Launchers show an "App info" icon for an app without a launcher entry unless this global is 0. */
    static final String SHOW_HIDDEN_ICON_APPS = "show_hidden_icon_apps_enabled";
    private static final String SNAPSHOT_ICONS = "showHiddenIconApps";
    private static final String SNAPSHOT_GLOBAL_APPLIES = "globalApplies";
    /** Those "App info" icons, and the setting, exist from Android 10 (LauncherApps, Q). */
    private static final int SDK_APP_INFO_ICONS = 29;
    /** Every feature a visit can pause, in the page's order. */
    private static final String[] FEATURES = {
            "automations", "keymap", "proximity", "roadsense", "rear_view", "widgets", "seat_positions",
            "dashcam", "vehicle_assistance", "deterrence", "remote_communication",
            "voice_assistant", "navigation", "updates", "hotspot_autostart"};
    private static final int ENTRY_OFF = PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
    /** Saved while the app reports a task it could not remove from Recents: each tick asks it again. */
    private static final String ENTRY_TASKS_LEFT = "entryTasksLeft";
    /** Why a visit ended: by hand, from the phone page, from Telegram, by the on-car combo, or by its end date. */
    public static final String END_MANUAL = "manual";
    public static final String END_PHONE = "phone";
    public static final String END_TELEGRAM = "telegram";
    public static final String END_COMBO = "combo";
    public static final String END_EXPIRED = "expired";
    // The exit combo's rules; the app's on-car watcher (ExitCombo) keeps a copy, which ServiceModeExitKeysTest checks.
    /** The on-car exit combo by default: Next three times, then Previous three times. */
    static final int[] DEFAULT_EXIT_KEYS = {87, 87, 87, 88, 88, 88};
    /** At least this many presses: fewer would let anyone in the car end a hidden visit by chance. */
    static final int MIN_EXIT_KEYS = 3;
    static final int MAX_EXIT_KEYS = 16;
    // Key Mapping accepts key codes up to 1000 (KeymapApiHandler).
    static final int MAX_KEY_CODE = 1000;
    private static final int DEFAULT_PRESET_DAYS = 7;
    private static final int MAX_DAYS = 366;
    // Rescue instructions live outside OverDrive's APK/data, so an uninstall
    // does not erase the only record of the original package states.
    private static final String RESCUE_SCRIPT = "/sdcard/Download/OverDrive-ServiceMode-restore.sh";
    // Scratch-root files, resolved per call so a relocated root (ScratchRoot.ALT_DIR) is honoured.
    private static String privateRescueScript() { return ScratchRoot.path("overdrive-service-mode-rescue.sh"); }
    private static String guardScript() { return ScratchRoot.path("overdrive-service-mode-guard.sh"); }
    private static String guardMarker() { return ScratchRoot.path("overdrive-service-mode-active"); }
    private static String guardLock() { return ScratchRoot.path("overdrive-service-mode-guard.lock"); }
    // A live pid is only the guardian if its command line names the guard script.
    private static final String GUARD_ALIVE_TEST = "[ -n \"$1\" ] && kill -0 \"$1\" 2>/dev/null"
            + " && tr '\\000' ' ' < \"/proc/$1/cmdline\" 2>/dev/null"
            + " | grep -q 'overdrive-service-mode-guard[.]sh'";
    private static volatile boolean guardInitialized;
    private static final long MAX_DURATION_MS = TimeUnit.DAYS.toMillis(366);
    private static final long POLL_INTERVAL_SECONDS = 15L;
    /**
     * A hidden visit's entry found off is asked again (a content call, an app_process, under LOCK) after this long;
     * at the very next tick after any hide or failure.
     */
    static final long ENTRY_VERIFY_MS = 60_000L;
    /**
     * A hidden app found disabled, when each read of it is a shell dumpsys (another user below Android 11), is read
     * again after this long; at once after any change or failure; End always reads.
     */
    static final long APP_VERIFY_MS = 60_000L;
    // When each such app was last found disabled (elapsed, ms). Guarded by LOCK.
    private static final java.util.Map<String, Long> appVerifiedAtMs = new java.util.HashMap<>();
    // When the entry was last found off (elapsed, ms), -1 when it must be asked at the next tick. Guarded by LOCK.
    private static long entryVerifiedAtMs = -1L;
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);
    private static final Object LOCK = new Object();
    private static volatile ScheduledExecutorService scheduler;
    private static volatile ServiceModePlatform platform = ServiceModePlatform.DEVICE;
    // Tests run the worker's ticks themselves (tickForTest) instead of a background thread.
    private static volatile boolean manualTicks;
    // A start() that could not read the state reads it again: every 2 s for a minute, then at the
    // worker's interval, until it reads. Otherwise a visit saved before a restart would neither be
    // gated nor re-asserted nor expire until something called start() again. Guarded by LOCK.
    private static final long READ_RETRY_MS = 2_000L;
    private static final int FAST_READ_RETRIES = 30;
    private static ScheduledExecutorService readRetryScheduler;
    private static java.util.concurrent.ScheduledFuture<?> readRetry;
    private static int failedReads;
    // Tests (ticks by hand): the delay of the re-read asked for, run by runReadRetryForTest; -1 when none.
    private static long manualReadRetryMs = -1L;

    private ServiceModeManager() {}

    /** A feature that can't run beside Service Mode ({@link #setStartGuard}). */
    public interface StartGuard {
        /** Why Service Mode can't start now (shown to the owner), or null when it may. Quick; any thread. */
        String refusal();
    }

    private static final String START_GUARD = "start_guard";

    /**
     * The guard asked before Service Mode starts; null removes it. With none, Service Mode starts as before. Kept for
     * its callers; it is the {@link ServiceModeParticipants} participant {@code start_guard}.
     */
    public static void setStartGuard(StartGuard guard) {
        if (guard == null) {
            ServiceModeParticipants.unregister(START_GUARD);
            return;
        }
        ServiceModeParticipants.register(START_GUARD, new ServiceModeParticipants.Participant() {
            @Override public String refusal() {
                return guard.refusal();
            }
        });
    }

    /** Whether Service Mode is on now (its saved state; false when that can't be read). */
    public static boolean isActive() {
        try {
            return readSectionQuietly().optBoolean("enabled", false);
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /** Whether a hidden visit ("Hide OverDrive") is on now, also while it ends (saved state; false when unreadable). */
    public static boolean isHiddenVisit() {
        try {
            JSONObject state = readSectionQuietly();
            return state.optBoolean("enabled", false) && state.optBoolean("hidden", false);
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /** Whether [section] is Service Mode's own: only this manager writes it, generic writers refuse it. */
    public static boolean ownsSection(String section) {
        return SECTION.equals(section) || PRESET_SECTION.equals(section);
    }

    /**
     * What a visit starts from when there is no picker (Telegram), and what the page shows: {hidden, keep,
     * hiddenPackages, disabledFeatures, days, exitKeys}, each with its default when never chosen. Each start saves
     * its choices here (the exit combo stays), and an end keeps them.
     */
    public static JSONObject getPreset() throws JSONException {
        return presetFrom(readPresetQuietly());
    }

    /**
     * Saves [changes] over the preset, each value checked as a start checks it; keys left out keep their value.
     * Returns the preset.
     */
    public static JSONObject savePreset(JSONObject changes) throws Exception {
        if (changes == null) throw invalidPreset("{}");
        synchronized (LOCK) {
            JSONObject stored = platform.readSection(PRESET_SECTION);
            JSONObject preset = presetFrom(stored == null ? new JSONObject() : stored);
            Iterator<String> keys = changes.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = changes.opt(key);
                switch (key) {
                    case "hidden":
                        if (!(value instanceof Boolean)) throw invalidPreset(key);
                        preset.put(key, value);
                        break;
                    case "keep":
                        preset.put(key, normalizeKeep(value));
                        break;
                    case "hiddenPackages":
                        if (!(value instanceof JSONArray)) throw invalidPreset(key);
                        // A visit's own apps are disabled, so no longer launchable: they stay acceptable,
                        // as does an app the preset already holds.
                        Set<String> chosen = new HashSet<>();
                        addAll(chosen, preset.optJSONArray("hiddenPackages"));
                        JSONObject visit = readSectionQuietly();
                        if (visit.optBoolean("enabled", false)) addAll(chosen, visit.optJSONArray("hiddenPackages"));
                        preset.put(key, normalizePackages((JSONArray) value, launchablePackages(), chosen));
                        break;
                    case "disabledFeatures":
                        if (!(value instanceof JSONArray)) throw invalidPreset(key);
                        preset.put(key, normalizeFeatures((JSONArray) value));
                        break;
                    case "days":
                        if (!(value instanceof Integer) || (Integer) value < 1 || (Integer) value > MAX_DAYS) {
                            throw invalidPreset(key);
                        }
                        preset.put(key, value);
                        break;
                    case "exitKeys":
                        JSONArray exitKeys = exitKeys(value);
                        if (exitKeys == null) throw invalidPreset(key);
                        preset.put(key, exitKeys);
                        break;
                    default:
                        throw invalidPreset(key);
                }
            }
            if (!platform.writeSection(PRESET_SECTION, preset)) {
                throw new LocalizedFailure("service_mode.persist_failed");
            }
            return presetFrom(preset);
        }
    }

    /** Start the 15-second reconciliation worker only while Service Mode is active. */
    public static void start() {
        synchronized (LOCK) {
            JSONObject state = readSectionQuietly();
            boolean readError = state.optBoolean("__readError", false);
            boolean active = state.optBoolean("enabled", false);
            if (readError) {
                // Preserve the last-known worker and feature gates during a transient
                // config read failure; stopping here could strand an active schedule.
                // Read again shortly instead of waiting for the next start() call.
                scheduleReadRetryLocked();
            } else {
                readSucceededLocked();
                if (active) {
                    if (!manualTicks && (scheduler == null || scheduler.isShutdown())) {
                        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                            Thread thread = new Thread(runnable, "ServiceModeExpiry");
                            thread.setDaemon(true);
                            return thread;
                        });
                        scheduler.scheduleWithFixedDelay(
                                ServiceModeManager::tickSafely,
                                0L, POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
                    }
                } else if (scheduler != null) {
                    scheduler.shutdownNow();
                    scheduler = null;
                }
            }
            // App context is not necessarily ready on the HTTP-server thread.
            // Install persisted gates before it can accept its first request;
            // the background worker alone needs package-manager context.
            refreshFeatureGates(state);
        }
    }

    /** One re-read at a time: 2 s apart for the first minute, then at the worker's interval. */
    private static void scheduleReadRetryLocked() {
        if (readRetry != null || manualReadRetryMs >= 0L) return;
        long delayMs = failedReads++ < FAST_READ_RETRIES
                ? READ_RETRY_MS : TimeUnit.SECONDS.toMillis(POLL_INTERVAL_SECONDS);
        if (manualTicks) {
            manualReadRetryMs = delayMs;
            return;
        }
        if (readRetryScheduler == null) {
            readRetryScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "ServiceModeReadRetry");
                thread.setDaemon(true);
                return thread;
            });
        }
        readRetry = readRetryScheduler.schedule(
                ServiceModeManager::retryRead, delayMs, TimeUnit.MILLISECONDS);
    }

    private static void retryRead() {
        synchronized (LOCK) {
            readRetry = null;
            manualReadRetryMs = -1L;
        }
        try {
            start();
        } catch (Throwable error) {
            logger.warn("Service Mode state re-read failed: " + error.getMessage());
        }
    }

    /** The state was read: no re-read is due, and its thread may go. */
    private static void readSucceededLocked() {
        failedReads = 0;
        manualReadRetryMs = -1L;
        if (readRetry != null) {
            readRetry.cancel(false);
            readRetry = null;
        }
        if (readRetryScheduler != null) {
            // Not shutdownNow: this may run on that very thread, which must not be interrupted mid-start.
            readRetryScheduler.shutdown();
            readRetryScheduler = null;
        }
    }

    private static void ensureWorkerRunning() {
        synchronized (LOCK) {
            if (!manualTicks && (scheduler == null || scheduler.isShutdown())) {
                scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "ServiceModeExpiry");
                    thread.setDaemon(true);
                    return thread;
                });
                scheduler.scheduleWithFixedDelay(
                        ServiceModeManager::tickSafely,
                        0L, POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

    /** Return the current state and the head unit's local date/time zone. */
    public static JSONObject getStatus() throws JSONException {
        JSONObject state = readSection();
        long endsAt = state.optLong("endsAtEpochMs", 0L);
        boolean enabled = state.optBoolean("enabled", false);
        boolean restoring = enabled && (state.optBoolean("ending", false)
                || isExpired(state));

        JSONObject result = new JSONObject();
        result.put("success", true);
        result.put("enabled", enabled);
        result.put("active", enabled && !restoring);
        result.put("restoring", restoring);
        result.put("startedAtEpochMs", state.optLong("startedAtEpochMs", 0L));
        result.put("endsAtEpochMs", endsAt);
        result.put("hiddenPackages", copyArray(state.optJSONArray("hiddenPackages")));
        result.put("disabledFeatures", copyArray(state.optJSONArray("disabledFeatures")));
        result.put("lastError", state.optString("lastError", ""));
        // A hidden visit: what it keeps running, whether OverDrive's entry is verified off, and what End puts back.
        boolean hidden = enabled && state.optBoolean("hidden", false);
        JSONObject keep = effectiveKeep(state.optJSONObject("keep"));
        result.put("hidden", hidden);
        result.put("keep", keep);
        result.put("entryHidden", hidden && state.optBoolean("entryHidden", false));
        result.put("snapshot", hidden ? publicSnapshot(state.optJSONObject("snapshot")) : new JSONObject());
        result.put("alertsKept", hidden && keep.getBoolean(ServiceVisit.KEEP_ALERTS));
        // Who has HOME, and OverDrive Launcher's part in it: only during a hidden visit, which hands HOME over. And
        // whether the cluster shows the car's own: "stock", or "overdrive" while a takeover is still closing.
        if (hidden) {
            result.put("home", launcherHomeQuietly());
            result.put("cluster", clusterQuietly());
        }
        result.put("serverLocalDate", formatServerLocalDate());
        result.put("timeZoneId", TimeZone.getDefault().getID());
        result.put("rescueScriptPath", privateRescueScript());
        return result;
    }

    /** "stock", "overdrive", or JSON null when the cluster's state can't be told. */
    private static Object clusterQuietly() {
        try {
            Boolean stock = platform.clusterStock();
            return stock == null ? JSONObject.NULL : (stock ? "stock" : "overdrive");
        } catch (Throwable unknown) {
            return JSONObject.NULL;
        }
    }

    /**
     * Whether an owner PIN is set (the app lock's, or one set without it): the page asks the owner to set one, so
     * the on-car exit combo can't end a visit by accident. Only this answer leaves the car.
     */
    public static boolean ownerPinSet() {
        try {
            return com.overdrive.app.auth.PinManager.hasPinIn(
                    platform.readSection(com.overdrive.app.auth.PinManager.CONFIG_SECTION));
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /** The launcher bundle's word on HOME for the status, or JSON null when it can't be had. */
    private static Object launcherHomeQuietly() {
        try {
            JSONObject home = platform.launcherHome();
            return home == null ? JSONObject.NULL : home;
        } catch (Throwable unknown) {
            return JSONObject.NULL;
        }
    }

    /**
     * Activate Service Mode immediately and schedule restoration at the end of
     * the selected head-unit-local date. [options] may be null or {hidden, keep}:
     * Hide OverDrive, and what such a visit keeps running (ServiceVisit.KEEP_*,
     * booleans); anything else is refused.
     */
    public static JSONObject startServiceMode(
            String endDate,
            JSONArray requestedPackages,
            JSONArray requestedFeatures,
            JSONObject options) throws Exception {
        start();
        synchronized (LOCK) {
            JSONObject existing = readSection();
            if (existing.optBoolean("enabled", false)) {
                long currentEnd = existing.optLong("endsAtEpochMs", 0L);
                if (existing.optBoolean("ending", false)
                        || isExpired(existing)) {
                    // The app re-reads the saved state: save a hidden visit's end before it is told to show again.
                    if (existing.optBoolean("hidden", false) && !existing.optBoolean("ending", false)) {
                        existing.put("ending", true);
                        if (!existing.has("endReason")) existing.put("endReason", END_EXPIRED);
                        persist(existing);
                        refreshFeatureGates(existing);
                    }
                    JSONObject restored = restoreLocked(existing);
                    if (!restored.optBoolean("success", false)) {
                        restored.put("error",
                                Messages.get("service_mode.previous_still_restoring"));
                        return restored;
                    }
                } else {
                    return failure("service_mode.already_active");
                }
            }
            String refusal = ServiceModeParticipants.firstRefusal();
            if (refusal != null && !refusal.trim().isEmpty()) {
                logger.info("Service Mode not started: " + refusal);
                return failure("service_mode.blocked", refusal);
            }

            boolean hidden = hiddenOption(options);
            JSONObject keep = normalizeKeep(options == null ? null : options.opt("keep"));
            long now = platform.now();
            long endsAtEpochMs = parseEndDate(endDate);
            if (endsAtEpochMs <= now || endsAtEpochMs > now + MAX_DURATION_MS) {
                return failure("service_mode.end_date_out_of_range");
            }

            JSONArray hiddenPackages = normalizePackages(requestedPackages, launchablePackages());
            JSONArray chosenFeatures = normalizeFeatures(requestedFeatures);
            // Hide OverDrive pauses every feature but a kept dashcam; the owner's own picks stay in the preset.
            JSONArray disabledFeatures = hidden ? hiddenVisitFeatures(keep) : chosenFeatures;
            if (hiddenPackages.length() == 0 && disabledFeatures.length() == 0) {
                return failure("service_mode.nothing_selected");
            }

            int targetUser = platform.targetUser();
            platform.requireContext(targetUser);
            JSONArray originalStates = new JSONArray();
            for (int i = 0; i < hiddenPackages.length(); i++) {
                String pkg = hiddenPackages.getString(i);
                // Validate again at activation time; the picker list is not an authority.
                if (!platform.isLaunchable(pkg)) {
                    return failure("service_mode.app_no_longer_eligible", pkg);
                }
                int state = platform.packageState(pkg, targetUser);
                if (isEnabledState(state)) {
                    originalStates.put(new JSONObject()
                            .put("package", pkg)
                            .put("state", state));
                }
            }

            JSONObject state = new JSONObject();
            state.put("enabled", true);
            state.put("ending", false);
            state.put("startedAtEpochMs", now);
            state.put("endsAtEpochMs", endsAtEpochMs);
            // elapsedRealtime is monotonic within a boot and therefore still
            // expires the schedule if the wall clock is moved backwards.
            long elapsedNow = platform.elapsedRealtime();
            state.put("startedAtElapsedMs", elapsedNow);
            state.put("endsAtElapsedMs", elapsedNow + Math.max(0L, endsAtEpochMs - now));
            state.put("bootCount", currentBootCount());
            state.put("hiddenPackages", hiddenPackages);
            state.put("disabledFeatures", disabledFeatures);
            state.put("originalStates", originalStates);
            // Ending must undo the same user even after a user switch or an early-boot restart.
            state.put("targetUser", targetUser);
            if (hidden) {
                state.put("hidden", true);
                state.put("keep", keep);
                // Record what the visit will change before anything changes, so End puts back exactly that.
                String snapshotError = snapshotLocked(state, targetUser);
                if (!snapshotError.isEmpty()) {
                    return failure("service_mode.snapshot_failed", snapshotError);
                }
                state.put("entryHidden", false);
            }
            state.put("lastError", "");

            // Establish an out-of-APK recovery path BEFORE changing any package
            // or setting. The independent shell guard restores on uninstall; the
            // saved rescue script also survives a reboot with OverDrive uninstalled.
            if (needsRecoveryGuard(state)) {
                String rescueError = ensureRecoveryGuard(state);
                if (!rescueError.isEmpty()) {
                    return failure("service_mode.recovery_copy_failed", rescueError);
                }
            }
            // Persist original state before the first external package-manager action.
            persist(state);
            // The preset's keep choices change only when this start chose them.
            boolean keepChosen = options != null && options.has("keep");
            savePresetQuietly(hidden, keepChosen ? keep : null, hiddenPackages, chosenFeatures,
                    presetDays(endDate, now));
            ensureWorkerRunning();
            String applyError = applyActiveModeLocked(state);
            // Not when the apply already had to end it (its recovery marker was gone).
            if (alertsKept(state) && !state.optBoolean("ending", false)) {
                ServiceVisitAlerts.started(endsAtEpochMs);
            }
            JSONObject result = getStatus();
            result.put("success", applyError.isEmpty());
            if (!applyError.isEmpty()) result.put("error", applyError);
            return result;
        }
    }

    /** {@link #startServiceMode(String, JSONArray, JSONArray, JSONObject)} without Hide OverDrive. */
    public static JSONObject startServiceMode(
            String endDate,
            JSONArray requestedPackages,
            JSONArray requestedFeatures) throws Exception {
        return startServiceMode(endDate, requestedPackages, requestedFeatures, null);
    }

    /** End Service Mode now and restore the captured package states. */
    public static JSONObject endServiceMode() throws Exception {
        return endServiceMode(END_MANUAL);
    }

    /**
     * End Service Mode now and restore everything it changed. [reason] is one of the END_* values; an end that is
     * already under way keeps the reason it started with.
     */
    public static JSONObject endServiceMode(String reason) throws Exception {
        String why = endReason(reason);
        start();
        synchronized (LOCK) {
            JSONObject state = readSection();
            if (!state.optBoolean("enabled", false)) {
                JSONObject result = getStatus();
                result.put("success", true);
                return result;
            }
            state.put("ending", true);
            if (!state.has("endReason")) state.put("endReason", why);
            persist(state);
            refreshFeatureGates(state);
            return restoreLocked(state);
        }
    }

    private static void tickSafely() {
        try {
            synchronized (LOCK) {
                JSONObject state = readSection();
                if (!state.optBoolean("enabled", false)) {
                    refreshFeatureGates(state);
                    return;
                }

                long endsAt = state.optLong("endsAtEpochMs", 0L);
                if (state.optBoolean("ending", false)
                        || isExpired(state)) {
                    if (!state.optBoolean("ending", false)) {
                        state.put("ending", true);
                        if (!state.has("endReason")) state.put("endReason", END_EXPIRED);
                        persist(state);
                    }
                    refreshFeatureGates(state);
                    restoreLocked(state);
                } else {
                    applyActiveModeLocked(state);
                }
            }
        } catch (Throwable error) {
            logger.warn("Service Mode reconciliation failed: " + error.getMessage());
        }
    }

    /**
     * Re-assert active mode. Crucially, re-check the package's current flags
     * immediately before every pm disable-user call; a package that becomes a
     * system/updated-system app is never disabled by a later reconciliation.
     */
    private static String applyActiveModeLocked(JSONObject state) throws Exception {
        if (!state.optBoolean("enabled", false) || state.optBoolean("ending", false)) {
            refreshFeatureGates(state);
            return "";
        }

        platform.requireContext(platform.targetUser());
        refreshFeatureGates(state);
        JSONArray savedStates = state.optJSONArray("originalStates");
        boolean guarded = needsRecoveryGuard(state);
        // The guardian deletes its marker once it has restored the apps; never hide them again.
        if (guarded && !guardMarkerPresent()) {
            logger.warn("Service Mode recovery marker is gone; ending Service Mode");
            state.put("ending", true);
            persist(state);
            refreshFeatureGates(state);
            JSONObject restored = restoreLocked(state);
            return restored.optBoolean("success", false) ? "" : restored.optString("error", "");
        }
        if (guarded) {
            String guardError = ensureRecoveryGuard(state);
            if (!guardError.isEmpty()) {
                return Messages.get("service_mode.recovery_guard_unavailable", guardError);
            }
        }
        List<String> failures = new ArrayList<>();
        // A hidden visit's own steps come before any app, and are re-asserted on every tick.
        boolean entryChanged = state.optBoolean("hidden", false) && hideLocked(state, failures);
        JSONArray packages = state.optJSONArray("hiddenPackages");
        // Read through the shell (a dumpsys each, under this lock): an app found disabled is read about once a minute.
        boolean shellReads = packages != null && packages.length() > 0
                && !platform.packageReadsCheap(targetUser(state));
        long tickAt = platform.elapsedRealtime();
        if (packages != null) {
            for (int i = 0; i < packages.length(); i++) {
                String pkg = packages.optString(i, "");
                if (pkg.isEmpty()) continue;
                if (shellReads && appVerifiedLocked(pkg, tickAt)) continue;

                int currentState = getPackageEnabledState(pkg, targetUser(state));
                if (currentState < 0) {
                    appVerifiedAtMs.remove(pkg);
                    if (isPackageInstalled(pkg, targetUser(state))) {
                        failures.add(Messages.get("service_mode.package_state_unreadable", pkg));
                    }
                    continue;
                }
                // A disabled app may no longer appear in the launchable-app picker.
                // Revalidate only when re-disabling an enabled app, immediately
                // before invoking pm disable-user, including on later ticks.
                if (!isEnabledState(currentState)) {
                    if (shellReads) appVerifiedAtMs.put(pkg, tickAt);
                    continue;
                }
                // Changed below: checked again at the next tick.
                appVerifiedAtMs.remove(pkg);
                if (!platform.isLaunchable(pkg)) {
                    failures.add(Messages.get("service_mode.package_not_verified_skipped", pkg));
                    continue;
                }

                // Only ever change packages captured before the first disable.
                // The independent rescue script contains exactly that immutable
                // snapshot; adding a new package later would leave it unprotected
                // if OverDrive were uninstalled before End.
                if (findOriginalState(savedStates, pkg) < 0) continue;

                ServiceModePlatform.Shell result = platform.shell(
                        "pm disable-user " + userFlag(targetUser(state)) + " " + shellQuote(pkg));
                if (!result.ok) {
                    failures.add(Messages.get(
                            "service_mode.package_command_failed", pkg, result.out));
                } else {
                    logger.info("Disabled verified third-party app for Service Mode: " + pkg);
                }
            }
        }

        String error = joinFailures(failures);
        if (entryChanged || !error.equals(state.optString("lastError", ""))) {
            state.put("lastError", error);
            persist(state);
        }
        return error;
    }

    /** Guarded by LOCK: [pkg] was found disabled less than {@link #APP_VERIFY_MS} ago (by a shell read). */
    private static boolean appVerifiedLocked(String pkg, long now) {
        Long at = appVerifiedAtMs.get(pkg);
        return at != null && now >= at && now - at < APP_VERIFY_MS;
    }

    /**
     * Restore everything the visit changed (the gates are already off): a hidden
     * visit's entry, then its setting, then the apps. The state is cleared only
     * once every step verifies; failures remain persisted for retry.
     */
    private static JSONObject restoreLocked(JSONObject state) throws Exception {
        platform.requireContext(platform.targetUser());
        // End reads every app, whatever was verified; a later visit starts from fresh reads.
        appVerifiedAtMs.clear();
        List<String> failures = new ArrayList<>();
        boolean hidden = state.optBoolean("hidden", false);
        if (hidden) {
            String entryError = restoreEntryLocked(state);
            // Status tells whether the icon is back yet, even while something else still retries.
            if (entryError.isEmpty()) state.put("entryHidden", false);
            else failures.add(entryError);
            if (hasIconSnapshot(state)) {
                String settingError = syncIconSetting(iconSnapshot(state));
                if (!settingError.isEmpty()) {
                    failures.add(Messages.get("service_mode.icon_setting_restore_failed", settingError));
                }
            }
        }
        JSONArray originalStates = state.optJSONArray("originalStates");
        if (originalStates != null) {
            for (int i = 0; i < originalStates.length(); i++) {
                JSONObject original = originalStates.optJSONObject(i);
                if (original == null) continue;

                String pkg = original.optString("package", "");
                int previousState = original.optInt("state", -1);
                if (pkg.isEmpty() || previousState < 0) continue;

                int currentState = getPackageEnabledState(pkg, targetUser(state));
                if (currentState < 0) {
                    if (isPackageInstalled(pkg, targetUser(state))) {
                        failures.add(Messages.get("service_mode.package_state_unreadable", pkg));
                    }
                    continue;
                }
                if (isEnabledState(currentState)) continue;

                // Restoring a previously enabled app is not a disable operation.
                // It is deliberately allowed even if a later firmware update
                // reclassified the package as a system app.
                ServiceModePlatform.Shell result = platform.shell(
                        restoreCommand(pkg, previousState, targetUser(state)));
                if (!result.ok) {
                    failures.add(Messages.get(
                            "service_mode.package_command_failed", pkg, result.out));
                } else if (!isEnabledState(getPackageEnabledState(pkg, targetUser(state)))) {
                    failures.add(Messages.get("service_mode.package_still_disabled", pkg));
                } else {
                    logger.info("Restored app after Service Mode: " + pkg);
                }
            }
        }

        if (failures.isEmpty()) {
            boolean alerts = alertsKept(state);
            String reason = state.optString("endReason", isExpired(state) ? END_EXPIRED : END_MANUAL);
            JSONObject cleared = new JSONObject();
            cleared.put("enabled", false);
            cleared.put("ending", false);
            cleared.put("startedAtEpochMs", 0L);
            cleared.put("endsAtEpochMs", 0L);
            cleared.put("hiddenPackages", new JSONArray());
            cleared.put("disabledFeatures", new JSONArray());
            cleared.put("originalStates", new JSONArray());
            cleared.put("lastError", "");
            persist(cleared);
            refreshFeatureGates(cleared);
            guardInitialized = false;
            // Best-effort cleanup: an obsolete rescue file is safe (it can only
            // re-enable previously enabled apps) but need not stay in Downloads.
            // A hidden visit never wrote one there.
            String publicCopy = hidden ? "" : " " + shellQuote(RESCUE_SCRIPT);
            platform.shell("rm -f " + shellQuote(guardMarker()) + publicCopy
                    + " " + shellQuote(guardScript()) + " " + shellQuote(privateRescueScript()));
            // Told before the worker stops, which may be this very thread.
            if (alerts) {
                if (END_EXPIRED.equals(reason)) ServiceVisitAlerts.expired();
                else ServiceVisitAlerts.ended(reason);
            }
            if (scheduler != null) { scheduler.shutdownNow(); scheduler = null; }

            JSONObject result = getStatus();
            result.put("success", true);
            return result;
        }

        String error = joinFailures(failures);
        boolean newError = !error.equals(state.optString("lastError", ""));
        state.put("enabled", true);
        state.put("ending", true);
        state.put("lastError", error);
        persist(state);
        refreshFeatureGates(state);
        // A failed restore is a safety signal: told for every hidden visit, even one that keeps no alerts.
        if (newError && state.optBoolean("hidden", false)) ServiceVisitAlerts.restoreFailed(error);

        JSONObject result = getStatus();
        result.put("success", false);
        result.put("error", Messages.get("service_mode.restore_incomplete", error));
        return result;
    }

    private static void refreshFeatureGates(JSONObject state) {
        // A transient config read error must not reopen gates while a previously
        // observed Service Mode is active. Keep the last known runtime flags until
        // a complete state snapshot can be read again.
        if (state.optBoolean("__readError", false)) return;

        boolean active = state.optBoolean("enabled", false)
                && !state.optBoolean("ending", false)
                && !isExpired(state);
        boolean hidden = active && state.optBoolean("hidden", false);
        com.overdrive.app.config.ServiceVisit.apply(hidden, hidden ? state.optJSONObject("keep") : null);
        ServiceModeParticipants.dispatch(active, hidden);
        boolean wasProximityPaused = ServiceModeFeatureGate.isPaused("proximity");
        boolean wasRoadSensePaused = ServiceModeFeatureGate.isPaused("roadsense");
        boolean wasRearViewPaused = ServiceModeFeatureGate.isPaused("rear_view");
        boolean wasWidgetsPaused = ServiceModeFeatureGate.isPaused("widgets");
        boolean wasDashcamPaused = ServiceModeFeatureGate.isPaused("dashcam");
        ServiceModeFeatureGate.apply(active ? state.optJSONArray("disabledFeatures") : null);
        // Reconcile live services on a gate transition, off the state lock.
        if (wasProximityPaused != ServiceModeFeatureGate.isPaused("proximity")) {
            platform.featurePauseChanged("proximity");
        }
        if (wasRoadSensePaused != ServiceModeFeatureGate.isPaused("roadsense")) {
            platform.featurePauseChanged("roadsense");
        }
        if (wasRearViewPaused != ServiceModeFeatureGate.isPaused("rear_view")) {
            platform.featurePauseChanged("rear_view");
        }
        if (wasWidgetsPaused != ServiceModeFeatureGate.isPaused("widgets")) {
            platform.featurePauseChanged("widgets");
        }
        if (wasDashcamPaused != ServiceModeFeatureGate.isPaused("dashcam")) {
            platform.featurePauseChanged("dashcam");
        }
        boolean pauseAutomations = active
                && contains(state.optJSONArray("disabledFeatures"), "automations");
        // Do not touch Automations on an ordinary daemon start. Its <clinit>
        // loads rules, starts pollers and dispatches the boot event. On a paused
        // start, stage the flag *before* that class can initialize.
        boolean wasPaused = ServiceModeAutomationGate.isPaused();
        ServiceModeAutomationGate.setPaused(pauseAutomations);
        if (pauseAutomations || wasPaused) {
            try {
                platform.setAutomationsPaused(pauseAutomations);
            } catch (Throwable error) {
                logger.warn("Could not refresh Service Mode feature gate: " + error.getMessage());
            }
        }
    }

    private static long parseEndDate(String endDate) throws Exception {
        if (endDate == null || !endDate.matches("\\d{4}-\\d{2}-\\d{2}")) {
            throw new IllegalArgumentException(Messages.get("service_mode.invalid_end_date"));
        }
        TimeZone zone = TimeZone.getDefault();
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        format.setLenient(false);
        format.setTimeZone(zone);
        ParsePosition position = new ParsePosition(0);
        Date parsed = format.parse(endDate, position);
        if (parsed == null || position.getIndex() != endDate.length()) {
            throw new IllegalArgumentException(Messages.get("service_mode.invalid_end_date"));
        }
        Calendar calendar = Calendar.getInstance(zone, Locale.US);
        calendar.setTime(parsed);
        calendar.set(Calendar.HOUR_OF_DAY, 23);
        calendar.set(Calendar.MINUTE, 59);
        calendar.set(Calendar.SECOND, 59);
        calendar.set(Calendar.MILLISECOND, 999);
        return calendar.getTimeInMillis();
    }

    /**
     * Prefer the monotonic deadline during the boot in which the mode started.
     * The platform boot counter distinguishes a reboot even after the new boot's
     * elapsedRealtime has already passed the old start value. If unavailable or
     * changed, fall back to the wall deadline for cross-reboot continuity.
     */
    private static boolean isExpired(JSONObject state) {
        long wallDeadline = state.optLong("endsAtEpochMs", 0L);
        long elapsedStart = state.optLong("startedAtElapsedMs", -1L);
        long elapsedDeadline = state.optLong("endsAtElapsedMs", -1L);
        long elapsedNow = platform.elapsedRealtime();
        long savedBootCount = state.optLong("bootCount", -1L);
        long currentBootCount = currentBootCount();
        if (savedBootCount >= 0L && currentBootCount == savedBootCount
                && elapsedStart >= 0L && elapsedDeadline >= elapsedStart) {
            return elapsedNow >= elapsedDeadline;
        }
        return wallDeadline <= platform.now();
    }

    private static long currentBootCount() {
        return platform.bootCount();
    }

    private static String formatServerLocalDate() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        format.setTimeZone(TimeZone.getDefault());
        return format.format(new Date(platform.now()));
    }

    static JSONArray normalizePackages(
            JSONArray requested, Set<String> allowedPackages) throws JSONException {
        return normalizePackages(requested, allowedPackages, java.util.Collections.<String>emptySet());
    }

    /**
     * [chosen]: apps a visit or the preset already holds. They need not be launchable now (a visit
     * disables them), but OverDrive's own apps never pass.
     */
    private static JSONArray normalizePackages(
            JSONArray requested, Set<String> allowedPackages, Set<String> chosen) throws JSONException {
        JSONArray normalized = new JSONArray();
        Set<String> seen = new HashSet<>();
        if (requested == null) return normalized;

        for (int i = 0; i < requested.length(); i++) {
            String pkg = requested.optString(i, "").trim();
            if (pkg.isEmpty() || !pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) {
                throw new IllegalArgumentException(
                        Messages.get("service_mode.invalid_package_name"));
            }
            if (APP_PACKAGE.equals(pkg)) {
                throw new IllegalArgumentException(
                        Messages.get("service_mode.overdrive_dedicated_option"));
            }
            boolean alreadyChosen = chosen.contains(pkg) && !OverDriveApps.LAUNCHER.equals(pkg);
            if (!alreadyChosen && (!allowedPackages.contains(pkg) || !platform.isLaunchable(pkg))) {
                throw new IllegalArgumentException(
                        Messages.get("service_mode.app_not_eligible", pkg));
            }
            if (seen.add(pkg)) normalized.put(pkg);
        }
        return normalized;
    }

    private static JSONArray normalizeFeatures(JSONArray requested) {
        JSONArray normalized = new JSONArray();
        Set<String> seen = new HashSet<>();
        if (requested == null) return normalized;

        for (int i = 0; i < requested.length(); i++) {
            String feature = requested.optString(i, "").trim().toLowerCase(Locale.ROOT);
            if (!isFeature(feature)) {
                throw new IllegalArgumentException(
                        Messages.get("service_mode.unsupported_feature", feature));
            }
            if (seen.add(feature)) normalized.put(feature);
        }
        return normalized;
    }

    private static boolean isFeature(String feature) {
        for (String known : FEATURES) {
            if (known.equals(feature)) return true;
        }
        return false;
    }

    /** What a hidden visit pauses, in the page's order: every feature but a kept dashcam. */
    private static JSONArray hiddenVisitFeatures(JSONObject keep) {
        boolean keepsDashcam = keep.optBoolean(ServiceVisit.KEEP_DASHCAM, true);
        JSONArray features = new JSONArray();
        for (String feature : FEATURES) {
            if (!keepsDashcam || !"dashcam".equals(feature)) features.put(feature);
        }
        return features;
    }

    /** The package names of the apps a visit may hide now. */
    private static Set<String> launchablePackages() {
        JSONArray allowedApps = platform.launchableApps();
        Set<String> allowedPackages = new HashSet<>();
        for (int i = 0; i < allowedApps.length(); i++) {
            JSONObject app = allowedApps.optJSONObject(i);
            if (app != null) {
                String pkg = app.optString("package", "");
                if (!pkg.isEmpty()) allowedPackages.add(pkg);
            }
        }
        return allowedPackages;
    }

    // ---- Hidden visit ----

    /** Whether [options] ask for Hide OverDrive. Refuses anything but {hidden: boolean, keep: {...}}. */
    private static boolean hiddenOption(JSONObject options) {
        if (options == null) return false;
        Iterator<String> keys = options.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!"hidden".equals(key) && !"keep".equals(key)) {
                throw new IllegalArgumentException(Messages.get("service_mode.invalid_option", key));
            }
        }
        Object hidden = options.opt("hidden");
        if (hidden == null) return false;
        if (!(hidden instanceof Boolean)) {
            throw new IllegalArgumentException(Messages.get("service_mode.invalid_option", "hidden"));
        }
        return (Boolean) hidden;
    }

    /** A hidden visit's keep options with every default filled in. Refuses unknown options and non-booleans. */
    private static JSONObject normalizeKeep(Object raw) throws JSONException {
        if (raw != null && !(raw instanceof JSONObject)) {
            throw new IllegalArgumentException(Messages.get("service_mode.invalid_option", "keep"));
        }
        JSONObject given = raw == null ? new JSONObject() : (JSONObject) raw;
        Iterator<String> keys = given.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            boolean known = ServiceVisit.KEEP_DASHCAM.equals(key) || ServiceVisit.KEEP_CABIN_AUDIO.equals(key)
                    || ServiceVisit.KEEP_ALERTS.equals(key);
            if (!known || !(given.opt(key) instanceof Boolean)) {
                throw new IllegalArgumentException(Messages.get("service_mode.invalid_option", "keep." + key));
            }
        }
        return effectiveKeep(given);
    }

    /** [keep] with every option present: the choice, else ServiceVisit's default. */
    private static JSONObject effectiveKeep(JSONObject keep) throws JSONException {
        JSONObject given = keep == null ? new JSONObject() : keep;
        return new JSONObject()
                .put(ServiceVisit.KEEP_DASHCAM, given.optBoolean(ServiceVisit.KEEP_DASHCAM, true))
                .put(ServiceVisit.KEEP_CABIN_AUDIO, given.optBoolean(ServiceVisit.KEEP_CABIN_AUDIO, false))
                .put(ServiceVisit.KEEP_ALERTS, given.optBoolean(ServiceVisit.KEEP_ALERTS, true));
    }

    /** Whether [state] is a hidden visit that keeps its phone alerts. */
    private static boolean alertsKept(JSONObject state) throws JSONException {
        return state.optBoolean("hidden", false)
                && effectiveKeep(state.optJSONObject("keep")).getBoolean(ServiceVisit.KEEP_ALERTS);
    }

    /** A hidden visit always changes a setting; a visit without it only captured apps. Either needs the guard. */
    private static boolean needsRecoveryGuard(JSONObject state) {
        JSONArray originals = state.optJSONArray("originalStates");
        return state.optBoolean("hidden", false) || (originals != null && originals.length() != 0);
    }

    /**
     * Records OverDrive's entry state and, from Android 10, the app-info icons setting before a hidden visit
     * changes either; "" or why they could not be read. An entry already off can only be left over from a visit
     * whose state was lost, so End turns it on.
     */
    private static String snapshotLocked(JSONObject state, int user) throws JSONException {
        int entry = platform.entryState(user);
        // Android 9 adds no "App info" icon, so there is nothing to suppress: the setting is never read, changed,
        // restored or put in the rescue script.
        boolean globalApplies = platform.sdkInt() >= SDK_APP_INFO_ICONS;
        String icons = null;
        if (globalApplies) {
            try {
                icons = platform.getGlobal(SHOW_HIDDEN_ICON_APPS);
            } catch (Throwable unreadable) {
                String why = unreadable.getMessage();
                return why == null || why.isEmpty() ? unreadable.getClass().getSimpleName() : why;
            }
        }
        JSONObject snapshot = new JSONObject();
        snapshot.put("entryState", isEnabledState(entry) ? entry : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT);
        snapshot.put(SNAPSHOT_GLOBAL_APPLIES, globalApplies);
        if (globalApplies) snapshot.put(SNAPSHOT_ICONS, icons == null ? JSONObject.NULL : icons);
        state.put("snapshot", snapshot);
        return "";
    }

    /** The snapshot as status shows it: only what it records, nothing else. */
    private static JSONObject publicSnapshot(JSONObject snapshot) throws JSONException {
        JSONObject shown = new JSONObject();
        if (snapshot == null) return shown;
        if (snapshot.has("entryState")) shown.put("entryState", snapshot.optInt("entryState"));
        if (snapshot.has(SNAPSHOT_GLOBAL_APPLIES)) {
            shown.put(SNAPSHOT_GLOBAL_APPLIES, snapshot.optBoolean(SNAPSHOT_GLOBAL_APPLIES));
        }
        if (snapshot.has(SNAPSHOT_ICONS)) shown.put(SNAPSHOT_ICONS, snapshot.opt(SNAPSHOT_ICONS));
        return shown;
    }

    /**
     * A hidden visit's own steps, each verified: OverDrive's entry off, then the app-info icons setting at 0 (only
     * with its old value recorded). Returns whether the verified entry state, or a task still to remove from
     * Recents, changed.
     */
    private static boolean hideLocked(JSONObject state, List<String> failures) throws JSONException {
        int user = targetUser(state);
        boolean tasksLeft = state.optBoolean(ENTRY_TASKS_LEFT, false);
        long now = platform.elapsedRealtime();
        // Found off less than a minute ago, with nothing left to do: not asked again yet.
        boolean verified = !tasksLeft && state.optBoolean("entryHidden", false) && entryVerifiedAtMs >= 0L
                && now >= entryVerifiedAtMs && now - entryVerifiedAtMs < ENTRY_VERIFY_MS;
        boolean entryHidden = verified || platform.entryState(user) == ENTRY_OFF;
        if (!verified && entryHidden && !tasksLeft) entryVerifiedAtMs = now;
        // Asked again while the app still reports a task it could not remove from Recents (hide is idempotent).
        if (!entryHidden || tasksLeft) {
            // Whatever it answers, the next tick checks it.
            entryVerifiedAtMs = -1L;
            ServiceModePlatform.Entry result = platform.entry(user, "hide", ENTRY_OFF);
            if (result.ok && result.state == ENTRY_OFF) {
                if (!entryHidden) logger.info("OverDrive's launcher entry is off for the visit");
                entryHidden = true;
                // Off, but a task stayed in Recents: status says so, and the next tick asks again.
                tasksLeft = !result.error.isEmpty();
                if (tasksLeft) failures.add(Messages.get("service_mode.entry_tasks_failed", result.error));
            } else if (entryHidden) {
                failures.add(Messages.get("service_mode.entry_tasks_failed", describe(result)));
            } else {
                failures.add(Messages.get("service_mode.entry_hide_failed", describe(result)));
            }
        }
        if (hasIconSnapshot(state)) {
            String settingError = syncIconSetting("0");
            if (!settingError.isEmpty()) {
                failures.add(Messages.get("service_mode.icon_setting_failed", settingError));
            }
        }
        boolean changed = state.optBoolean("entryHidden", false) != entryHidden
                || state.optBoolean(ENTRY_TASKS_LEFT, false) != tasksLeft;
        state.put("entryHidden", entryHidden);
        if (tasksLeft) state.put(ENTRY_TASKS_LEFT, true);
        else state.remove(ENTRY_TASKS_LEFT);
        return changed;
    }

    /** Puts OverDrive's entry back as the snapshot recorded it; "" once verified. */
    private static String restoreEntryLocked(JSONObject state) {
        // Always asked here: the visit is over, and a next one starts from a fresh check.
        entryVerifiedAtMs = -1L;
        int user = targetUser(state);
        int wanted = snapshotEntryState(state);
        if (platform.entryState(user) == wanted) return "";
        ServiceModePlatform.Entry result = platform.entry(user, "show", wanted);
        if (result.ok && result.state == wanted) {
            logger.info("OverDrive's launcher entry is back after Service Mode");
            return "";
        }
        return Messages.get("service_mode.entry_restore_failed", describe(result));
    }

    /** The entry state End puts back: the snapshot's, when it is an enabled state, else DEFAULT. */
    static int snapshotEntryState(JSONObject state) {
        JSONObject snapshot = state.optJSONObject("snapshot");
        int recorded = snapshot == null ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                : snapshot.optInt("entryState", PackageManager.COMPONENT_ENABLED_STATE_DEFAULT);
        return isEnabledState(recorded) ? recorded : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
    }

    /** Whether the visit recorded the app-info icons setting: only then is it changed, restored or rescued. */
    static boolean hasIconSnapshot(JSONObject state) {
        JSONObject snapshot = state.optJSONObject("snapshot");
        return snapshot != null && snapshot.optBoolean(SNAPSHOT_GLOBAL_APPLIES, true) && snapshot.has(SNAPSHOT_ICONS);
    }

    /** The app-info icons setting before the visit; null when it was unset. */
    static String iconSnapshot(JSONObject state) {
        JSONObject snapshot = state.optJSONObject("snapshot");
        if (snapshot == null || snapshot.isNull(SNAPSHOT_ICONS)) return null;
        return snapshot.optString(SNAPSHOT_ICONS, "");
    }

    /**
     * Makes the app-info icons setting [wanted], or unsets it when null, and reads it back; "" once it reads as
     * wanted, else why not.
     */
    private static String syncIconSetting(String wanted) {
        try {
            if (Objects.equals(platform.getGlobal(SHOW_HIDDEN_ICON_APPS), wanted)) return "";
        } catch (Throwable unreadable) {
            // Write it anyway, then read it back.
        }
        boolean written = wanted == null
                ? platform.deleteGlobal(SHOW_HIDDEN_ICON_APPS)
                : platform.putGlobal(SHOW_HIDDEN_ICON_APPS, wanted);
        try {
            String now = platform.getGlobal(SHOW_HIDDEN_ICON_APPS);
            if (Objects.equals(now, wanted)) return "";
            if (!written) return "settings command failed";
            return now == null ? "still unset" : "still " + now;
        } catch (Throwable unreadable) {
            return String.valueOf(unreadable.getMessage());
        }
    }

    private static String describe(ServiceModePlatform.Entry result) {
        return result.error.isEmpty() ? "state " + result.state : result.error;
    }

    private static String endReason(String reason) {
        if (END_MANUAL.equals(reason) || END_PHONE.equals(reason) || END_TELEGRAM.equals(reason)
                || END_COMBO.equals(reason) || END_EXPIRED.equals(reason)) {
            return reason;
        }
        throw new IllegalArgumentException(
                Messages.get("service_mode.invalid_end_reason", String.valueOf(reason)));
    }

    // ---- Preset ----

    /** [stored] with every field present: each valid stored value, else its default. */
    private static JSONObject presetFrom(JSONObject stored) throws JSONException {
        JSONObject source = stored == null ? new JSONObject() : stored;
        JSONObject preset = new JSONObject();
        preset.put("hidden", source.optBoolean("hidden", false));
        preset.put("keep", effectiveKeep(source.optJSONObject("keep")));
        JSONArray packages = new JSONArray();
        JSONArray savedPackages = source.optJSONArray("hiddenPackages");
        for (int i = 0; savedPackages != null && i < savedPackages.length(); i++) {
            String pkg = savedPackages.optString(i, "");
            if (pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+") && !APP_PACKAGE.equals(pkg)
                    && !OverDriveApps.LAUNCHER.equals(pkg) && !contains(packages, pkg)) packages.put(pkg);
        }
        preset.put("hiddenPackages", packages);
        JSONArray features = new JSONArray();
        JSONArray savedFeatures = source.optJSONArray("disabledFeatures");
        for (int i = 0; savedFeatures != null && i < savedFeatures.length(); i++) {
            String feature = savedFeatures.optString(i, "");
            if (isFeature(feature) && !contains(features, feature)) features.put(feature);
        }
        preset.put("disabledFeatures", features);
        Object days = source.opt("days");
        preset.put("days", days instanceof Integer && (Integer) days >= 1 && (Integer) days <= MAX_DAYS
                ? days : DEFAULT_PRESET_DAYS);
        JSONArray exitKeys = exitKeys(source.opt("exitKeys"));
        if (exitKeys == null) {
            exitKeys = new JSONArray();
            for (int key : DEFAULT_EXIT_KEYS) exitKeys.put(key);
        }
        preset.put("exitKeys", exitKeys);
        return preset;
    }

    /** [value] as an exit combo: 3 to 16 key codes, each an int from 1 to 1000; null when it is not one. */
    private static JSONArray exitKeys(Object value) {
        if (!(value instanceof JSONArray)) return null;
        JSONArray given = (JSONArray) value;
        if (given.length() < MIN_EXIT_KEYS || given.length() > MAX_EXIT_KEYS) return null;
        JSONArray keys = new JSONArray();
        for (int i = 0; i < given.length(); i++) {
            Object code = given.opt(i);
            if (!(code instanceof Integer) || (Integer) code < 1 || (Integer) code > MAX_KEY_CODE) return null;
            keys.put(code);
        }
        return keys;
    }

    private static JSONObject readPresetQuietly() {
        try {
            JSONObject preset = platform.readSection(PRESET_SECTION);
            return preset == null ? new JSONObject() : preset;
        } catch (Throwable unreadable) {
            logger.warn("Could not read the Service Mode preset: " + unreadable.getMessage());
            return new JSONObject();
        }
    }

    /**
     * A start's choices become the preset; the exit combo stays, and so do the keep choices when [keep] is null.
     * Best effort: an unreadable preset is left as it is rather than overwritten, and a failed write only loses
     * the preset.
     */
    private static void savePresetQuietly(boolean hidden, JSONObject keep, JSONArray packages,
                                          JSONArray features, int days) {
        try {
            JSONObject stored = platform.readSection(PRESET_SECTION);
            JSONObject preset = presetFrom(stored == null ? new JSONObject() : stored);
            preset.put("hidden", hidden);
            if (keep != null) preset.put("keep", keep);
            preset.put("hiddenPackages", copyArray(packages));
            preset.put("disabledFeatures", copyArray(features));
            preset.put("days", days);
            if (!platform.writeSection(PRESET_SECTION, preset)) {
                logger.warn("Could not save the Service Mode preset");
            }
        } catch (Throwable error) {
            logger.warn("Could not save the Service Mode preset: " + error.getMessage());
        }
    }

    /** Whole days from today (head-unit local) to [endDate], from 1 to 366. */
    private static int presetDays(String endDate, long now) {
        try {
            java.time.LocalDate today = java.time.Instant.ofEpochMilli(now)
                    .atZone(TimeZone.getDefault().toZoneId()).toLocalDate();
            long days = java.time.temporal.ChronoUnit.DAYS.between(today, java.time.LocalDate.parse(endDate));
            return (int) Math.max(1L, Math.min(MAX_DAYS, days));
        } catch (Throwable unparsable) {
            return DEFAULT_PRESET_DAYS;
        }
    }

    private static IllegalArgumentException invalidPreset(String key) {
        return new IllegalArgumentException(Messages.get("service_mode.invalid_preset", key));
    }

    private static int findOriginalState(JSONArray states, String pkg) {
        if (states == null) return -1;
        for (int i = 0; i < states.length(); i++) {
            JSONObject item = states.optJSONObject(i);
            if (item != null && pkg.equals(item.optString("package", ""))) {
                return item.optInt("state", -1);
            }
        }
        return -1;
    }

    private static void addAll(Set<String> into, JSONArray values) {
        if (values == null) return;
        for (int i = 0; i < values.length(); i++) {
            String value = values.optString(i, "");
            if (!value.isEmpty()) into.add(value);
        }
    }

    private static boolean contains(JSONArray values, String wanted) {
        if (values == null) return false;
        for (int i = 0; i < values.length(); i++) {
            if (wanted.equals(values.optString(i, ""))) return true;
        }
        return false;
    }

    private static String restoreCommand(String pkg, int previousState, int user) {
        String operation = previousState == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                ? "default-state" : "enable";
        return "pm " + operation + " " + userFlag(user) + " " + shellQuote(pkg);
    }

    /** The user a session was started for; sessions saved before it was recorded use the current one. */
    static int targetUser(JSONObject state) {
        return state != null && state.has("targetUser") ? state.optInt("targetUser", -1)
                : platform.targetUser();
    }

    static String userFlag(int user) {
        return user >= 0 ? "--user " + user : "";
    }

    private static boolean isEnabledState(int state) {
        return state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                || state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    private static boolean isPackageInstalled(String pkg, int user) {
        return platform.packageInstalled(pkg, user);
    }

    private static int getPackageEnabledState(String pkg, int user) {
        try {
            return platform.packageState(pkg, user);
        } catch (IllegalArgumentException error) {
            return -1;
        } catch (Throwable error) {
            logger.warn("Could not read package state for " + pkg + ": " + error.getMessage());
            return -1;
        }
    }

    private static JSONObject readSection() throws JSONException {
        JSONObject section = platform.readSection(SECTION);
        return section == null ? new JSONObject() : section;
    }

    private static JSONObject readSectionQuietly() {
        try {
            return readSection();
        } catch (Throwable error) {
            logger.warn("Could not read Service Mode state: " + error.getMessage());
            JSONObject unavailable = new JSONObject();
            try { unavailable.put("__readError", true); } catch (JSONException ignored) { }
            return unavailable;
        }
    }

    private static void persist(JSONObject state) throws Exception {
        if (!platform.writeSection(SECTION, state)) {
            throw new LocalizedFailure("service_mode.persist_failed");
        }
    }

    private static JSONArray copyArray(JSONArray source) throws JSONException {
        return source == null ? new JSONArray() : new JSONArray(source.toString());
    }

    private static JSONObject failure(String key, Object... args) throws JSONException {
        return new JSONObject().put("success", false).put("error", Messages.get(key, args));
    }

    /** Failure shown on the page: English message for the log, {@link #localized} for the user. */
    static final class LocalizedFailure extends IllegalStateException {
        final String localized;

        LocalizedFailure(String key) {
            super(Messages.withLocale("en", () -> Messages.get(key)));
            localized = Messages.get(key);
        }
    }

    private static String joinFailures(List<String> failures) {
        if (failures == null || failures.isEmpty()) return "";
        String separator = Messages.get("service_mode.failure_separator");
        StringBuilder result = new StringBuilder();
        for (String failure : failures) {
            if (result.length() > 0) result.append(separator);
            result.append(failure);
        }
        return result.toString();
    }

    /**
     * Recovery beyond the daemon: a detached shell process watches for this app
     * being uninstalled and re-enables the captured packages (and, for a hidden
     * visit, puts the app-info icons setting and OverDrive Launcher's icon
     * back). The on-device rescue
     * reference copy is left in public Downloads until successful End; a hidden
     * visit writes none there.
     * Manual ADB recovery and the guardian must execute ONLY the private
     * shell-owned /data/local/tmp copy (never the editable Downloads file).
     * Never proceed with a NEW disable when this escrow cannot be written.
     *
     * This is best-effort: Android provides no guaranteed uninstall callback to
     * the app being removed and may kill shell processes on reboot/ADB reset.
     */
    private static String ensureRecoveryGuard(JSONObject state) {
        if (guardInitialized) return "";
        if (!needsRecoveryGuard(state)) return "";
        boolean hidden = state.optBoolean("hidden", false);
        JSONArray originals = state.optJSONArray("originalStates");
        StringBuilder recovery = new StringBuilder("#!/system/bin/sh\ncode=0\n");
        for (int i = 0; originals != null && i < originals.length(); i++) {
            JSONObject saved = originals.optJSONObject(i);
            if (saved == null) continue;
            String pkg = saved.optString("package", "");
            int enabledState = saved.optInt("state", -1);
            if (!pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
                    || APP_PACKAGE.equals(pkg) || !isEnabledState(enabledState)) continue;
            recovery.append(restoreCommand(pkg, enabledState, targetUser(state)))
                    .append(" || code=1\n")
                    .append("pm list packages " + userFlag(targetUser(state)) + " -d 2>/dev/null | grep -qx ")
                    .append(shellQuote("package:" + pkg)).append(" && code=1\n");
        }
        // A hidden visit also puts the app-info icons setting back (unset again if it was unset).
        if (hidden && hasIconSnapshot(state)) {
            String previous = iconSnapshot(state);
            recovery.append(previous == null
                    ? "settings delete global " + SHOW_HIDDEN_ICON_APPS
                    : "settings put global " + SHOW_HIDDEN_ICON_APPS + " " + shellQuote(previous))
                    .append(" || code=1\n");
        }
        // And OverDrive Launcher's icon, which the visit hides. Always: harmless when the launcher is absent or its
        // icon is on, so it never fails the rescue. Never its HOME entry: HOME falls back to the head unit's own home.
        // Then OverDrive's own entry, which only the app may change: run by hand while OverDrive is installed but its
        // daemon is down, the app shows it again (an uninstalled app doesn't answer, which fails nothing either).
        if (hidden) {
            String user = userFlag(targetUser(state));
            String call = "content call" + (user.isEmpty() ? "" : " " + user);
            recovery.append(call)
                    .append(" --uri content://").append(BundleContract.LAUNCHER_HOME_AUTHORITY)
                    .append(" --method setIconEntry --arg on >/dev/null 2>&1\n");
            recovery.append(call)
                    .append(" --uri content://").append(com.overdrive.rails.RailsContract.AUTHORITY)
                    .append(" --method ").append(ServiceVisit.PROVIDER_METHOD)
                    .append(" --arg show >/dev/null 2>&1\n");
        }
        recovery.append("exit $code\n");
        // Atomic mkdir is available even on older Android builds without flock.
        // A live guardian owns this directory across daemon restarts. Retry a
        // newly created directory briefly before treating it as stale, so a
        // concurrent launcher cannot remove a lock before the owner writes pid.
        String guardian = "#!/system/bin/sh\n"
                + "umask 077\n"
                + "lock=" + shellQuote(guardLock()) + "\n"
                + "guard_alive() { " + GUARD_ALIVE_TEST + "; }\n"
                + "if ! mkdir \"$lock\" 2>/dev/null; then\n"
                + "  n=0\n"
                + "  while [ \"$n\" -lt 3 ]; do\n"
                + "    pid=$(cat \"$lock/pid\" 2>/dev/null)\n"
                + "    guard_alive \"$pid\" && exit 0\n"
                + "    sleep 1\n"
                + "    n=$((n + 1))\n"
                + "  done\n"
                + "  rm -f \"$lock/pid\"\n"
                + "  rmdir \"$lock\" 2>/dev/null || exit 0\n"
                + "  mkdir \"$lock\" 2>/dev/null || exit 0\n"
                + "fi\n"
                + "echo $$ > \"$lock/pid\" || exit 1\n"
                + "trap 'rm -f \"$lock/pid\"; rmdir \"$lock\" 2>/dev/null' EXIT\n"
                + "while [ -e " + shellQuote(guardMarker()) + " ]; do\n"
                + "  if ! pm path " + userFlag(targetUser(state)) + " " + APP_PACKAGE + " | grep -q '^package:'; then\n"
                + "    if sh " + shellQuote(privateRescueScript()) + "; then\n"
                + "      rm -f " + shellQuote(guardMarker()) + "\n"
                + "      exit 0\n"
                + "    fi\n"
                + "  fi\n"
                + "  sleep 30\n"
                + "done\n";
        // A hidden visit leaves no file in public storage: a copy in Downloads
        // would show OverDrive in any file manager.
        String publicCopy = hidden ? "" : "mkdir -p /sdcard/Download && "
                + "printf %s " + shellQuote(recovery.toString()) + " > "
                + shellQuote(RESCUE_SCRIPT + ".new") + " && "
                + "mv -f " + shellQuote(RESCUE_SCRIPT + ".new") + " "
                + shellQuote(RESCUE_SCRIPT) + " && ";
        String command = "umask 077; " + publicCopy
                + "printf %s " + shellQuote(recovery.toString()) + " > "
                + shellQuote(privateRescueScript() + ".new") + " && "
                + "mv -f " + shellQuote(privateRescueScript() + ".new") + " "
                + shellQuote(privateRescueScript()) + " && "
                + "printf %s " + shellQuote(guardian) + " > "
                + shellQuote(guardScript() + ".new") + " && "
                + "mv -f " + shellQuote(guardScript() + ".new") + " "
                + shellQuote(guardScript()) + " && "
                + "touch " + shellQuote(guardMarker()) + " && "
                // A restarted daemon must not spawn a second live guardian.
                // The guardian's atomic mkdir also protects simultaneous starts
                // that both reach this check before either writes its pid.
                + "if guard_alive() { " + GUARD_ALIVE_TEST + "; }; "
                + "guard_alive \"$(cat " + shellQuote(guardLock() + "/pid") + " 2>/dev/null)\"; then :; else "
                + "(nohup sh " + shellQuote(guardScript())
                + " </dev/null >/dev/null 2>&1 & ); fi";
        ServiceModePlatform.Shell result = platform.shell(command);
        if (!result.ok) {
            return result.out.isEmpty()
                    ? Messages.get("service_mode.recovery_setup_failed") : result.out;
        }
        guardInitialized = true;
        return "";
    }

    private static boolean guardMarkerPresent() {
        return platform.exists(guardMarker());
    }

    static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    // ---- Test seams ----

    /** Tests: [test] in place of the head unit, with ticks run by hand; null restores the head unit. */
    static void platformForTest(ServiceModePlatform test) {
        synchronized (LOCK) {
            platform = test == null ? ServiceModePlatform.DEVICE : test;
            manualTicks = test != null;
            guardInitialized = false;
            entryVerifiedAtMs = -1L;
            appVerifiedAtMs.clear();
            if (scheduler != null) {
                scheduler.shutdownNow();
                scheduler = null;
            }
            readSucceededLocked();
        }
    }

    /** Tests: one reconciliation tick, as the worker runs it. */
    static void tickForTest() {
        tickSafely();
    }

    /** Tests: the delay of the re-read a failed read asked for, or -1 when none is due. */
    static long pendingReadRetryMsForTest() {
        synchronized (LOCK) {
            return manualReadRetryMs;
        }
    }

    /** Tests: runs the re-read that is due, as its thread would; false when none is. */
    static boolean runReadRetryForTest() {
        synchronized (LOCK) {
            if (manualReadRetryMs < 0L) return false;
        }
        retryRead();
        return true;
    }
}
