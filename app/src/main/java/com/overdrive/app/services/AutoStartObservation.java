package com.overdrive.app.services;

import android.content.Context;
import android.util.Log;

import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.overlay.SetupGuideDialog;

import org.json.JSONObject;

/** Shares the last BYD dialog observation with the daemon; never a live firmware read. */
public final class AutoStartObservation {
    private static final String TAG = "AutostartObservation";
    private static final String SECTION = "autoStartObservation";

    private AutoStartObservation() {}

    /** Package replacement invalidates every observation from the previous installation. */
    public static long currentInstall(Context context) {
        try {
            return context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /** Re-apply status values ({@code reapply}): set by AutoStartReapply for its install. */
    public static final String REAPPLY_PENDING = "pending";
    public static final String REAPPLY_FAILED = "failed";
    private static final String REAPPLY_DONE = "done";

    /**
     * Called off the UI looper after the accessibility worker finishes. {@code automatic} marks
     * AutoStartReapply's own attempt: a success is "re-applied automatically", anything else leaves
     * the re-apply pending (AutoStartReapply marks it failed when it gives up).
     */
    public static void record(Context context, long install, AutoStartEnabler.Result result, boolean automatic) {
        if (install <= 0L || install != currentInstall(context)) return;
        try {
            String state;
            switch (result) {
                case SUCCESS:
                case ALREADY_OFF:
                    state = "allowed";
                    break;
                case STILL_ON:
                    state = "blocked";
                    break;
                default:
                    state = "unknown";
                    break;
            }
            // Every key is written each time: updateSection merges, so nothing from an older install survives.
            JSONObject observation = new JSONObject()
                    .put("installTime", install)
                    .put("checkedAt", System.currentTimeMillis())
                    .put("state", state)
                    .put("auto", automatic)
                    .put("reapply", !automatic ? "" : "allowed".equals(state) ? REAPPLY_DONE : REAPPLY_PENDING);
            if (!UnifiedConfigManager.updateSection(SECTION, observation)) {
                Log.w(TAG, "Could not publish auto-start observation");
            }
        } catch (Throwable failure) {
            Log.w(TAG, "Could not publish auto-start observation", failure);
        }
    }

    /**
     * AutoStartReapply's status for {@code install} ({@link #REAPPLY_PENDING} or {@link #REAPPLY_FAILED}),
     * so the web dashboard doesn't say "not verified" while the re-apply waits or after it gave up.
     * Keeps what was observed for that install; a newer install starts from nothing observed.
     * Off the UI looper (a config write).
     */
    public static void publishReapply(Context context, long install, String status) {
        if (install <= 0L || install != currentInstall(context)) return;
        try {
            JSONObject saved = UnifiedConfigManager.loadConfig().optJSONObject(SECTION);
            boolean sameInstall = saved != null && saved.optLong("installTime", 0L) == install;
            if (sameInstall && status.equals(saved.optString("reapply", ""))) return;
            JSONObject update = new JSONObject().put("installTime", install).put("reapply", status);
            // the previous install's result no longer applies: BYD resets the switch on every install
            if (!sameInstall) update.put("checkedAt", 0L).put("state", "unknown").put("auto", false);
            if (!UnifiedConfigManager.updateSection(SECTION, update)) {
                Log.w(TAG, "Could not publish auto-start re-apply status");
            }
        } catch (Throwable failure) {
            Log.w(TAG, "Could not publish auto-start re-apply status", failure);
        }
    }

    /** Reads the shared config; returns null where the BYD dialog cannot be resolved. */
    public static JSONObject read(Context context) {
        if (context == null || DiLink5Platform.isSelected()) return null;
        try {
            if (context.getPackageManager().resolveActivity(
                    SetupGuideDialog.buildAppStartManagementIntent(), 0) == null) return null;
        } catch (Throwable ignored) {
            return null;
        }
        JSONObject unknown = new JSONObject();
        try {
            unknown.put("state", "unknown");
            long install = currentInstall(context);
            if (install <= 0L) return unknown;
            JSONObject saved = UnifiedConfigManager.loadConfig().optJSONObject(SECTION);
            if (saved == null || saved.optLong("installTime", 0L) != install) return unknown;
            // The automatic re-apply's state for this install: waiting for its turn, or given up.
            String reapply = saved.optString("reapply", "");
            if (REAPPLY_PENDING.equals(reapply) || REAPPLY_FAILED.equals(reapply)) unknown.put("reapply", reapply);
            long checkedAt = saved.optLong("checkedAt", 0L);
            String state = saved.optString("state", "unknown");
            if (checkedAt <= 0L || checkedAt > System.currentTimeMillis()) return unknown;
            if (!"allowed".equals(state) && !"blocked".equals(state)) state = "unknown";
            JSONObject observed = new JSONObject().put("state", state).put("checkedAt", checkedAt);
            if (unknown.has("reapply")) observed.put("reapply", reapply);
            // Re-applied by itself after the update, not by the guide's button.
            if ("allowed".equals(state) && saved.optBoolean("auto", false)) observed.put("auto", true);
            return observed;
        } catch (Throwable ignored) {
            return unknown;
        }
    }
}
