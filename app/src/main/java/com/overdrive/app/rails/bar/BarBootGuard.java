package com.overdrive.app.rails.bar;

import android.content.Context;
import android.graphics.Rect;
import android.provider.Settings;
import android.util.Log;

import com.overdrive.app.util.ScratchRoot;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * Boot-time safety net for BYD's bar, in the main app's process. policy_control and display 0's overscan survive a
 * reboot, so a bar that was up when the head unit lost power would leave the car without any bar until core starts
 * and our bar draws again. At boot, before core runs, this puts BYD's original settings back from core's journal; core
 * hides them again once our bar's first frame is on screen. Needs WRITE_SECURE_SETTINGS (the daemon grants it).
 */
public final class BarBootGuard {
    private static final String TAG = "BarBootGuard";

    private BarBootGuard() {}

    /**
     * Boot broadcast, before the receiver starts core: restore BYD's bar when core's journal says it was left hidden.
     * Once per boot (the boot receiver hears several boot actions).
     */
    public static void onBoot(Context context) {
        try {
            int boot = Settings.Global.getInt(context.getContentResolver(), "boot_count", -1);
            android.content.SharedPreferences prefs = context.createDeviceProtectedStorageContext()
                    .getSharedPreferences("bar_boot_guard", Context.MODE_PRIVATE);
            if (boot >= 0 && prefs.getInt("boot", -2) == boot) return;
            prefs.edit().putInt("boot", boot).apply();
            restore(context, false, "boot");
        } catch (Throwable t) {
            Log.w(TAG, "boot restore skipped: " + t);
        }
    }

    /**
     * Puts BYD's original settings back from core's journal when it says they were left hidden. With
     * {@code onlyIfStillOurs}, only while policy_control still holds the value core applied (nobody, not even the
     * dead-man's switch, has restored it yet). Returns whether it wrote anything.
     */
    static boolean restore(Context context, boolean onlyIfStillOurs, String why) {
        try {
            File f = ScratchRoot.file("bar/journal.json");
            if (!f.isFile()) {
                Log.i(TAG, why + ": no bar journal at " + f + "; nothing to restore");
                return false;
            }
            JSONObject j = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            if (!j.optBoolean("held", false)) {
                Log.i(TAG, why + ": BYD's bar was not left hidden");
                return false;
            }
            boolean policyTouched = j.optBoolean("policyTouched", false);
            if (onlyIfStillOurs) {
                // Only hide mode can leave a car without any bar; and only while core's value is still in force.
                if (!policyTouched) return false;
                String applied = j.isNull("policyApplied") ? null : j.optString("policyApplied", null);
                String now = Settings.Global.getString(context.getContentResolver(), BarSystem.POLICY_CONTROL);
                if (applied == null || !applied.equals(now)) return false;
            }
            if (policyTouched) {
                String original = j.isNull("policyOriginal") ? null : j.optString("policyOriginal", null);
                Settings.Global.putString(context.getContentResolver(), BarSystem.POLICY_CONTROL, original);
            }
            if (j.optBoolean("overscanTouched", false)) {
                JSONArray a = j.optJSONArray("overscanOriginal");
                Rect r = a != null && a.length() == 4 ? new Rect(a.optInt(0), a.optInt(1), a.optInt(2), a.optInt(3))
                        : new Rect();
                BarSystem.setOverscan(0, r);
            }
            Log.i(TAG, "BYD's bar restored (" + why + "); core hides it again once our bar is drawn");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, why + ": restore skipped: " + t);
            return false;
        }
    }
}
