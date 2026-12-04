package com.overdrive.app.rails.bar;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.IBinder;
import android.provider.Settings;
import android.view.Display;

import com.overdrive.app.rails.broker.RailsBroker;
import com.overdrive.app.util.ScratchRoot;
import com.overdrive.rails.ILauncherRails;
import com.overdrive.rails.bar.BarContract;
import com.overdrive.rails.bar.BarRepair;
import com.overdrive.rails.bar.IRailsBar;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * Repair BYD bar from the main app (Settings → Appearance). Through core's bar extension when core is registered, so
 * a bar that is up comes back by itself; otherwise here, with the app's WRITE_SECURE_SETTINGS: core's journal first,
 * then factory defaults for the navigation entries of policy_control and display 0's overscan. Background thread.
 */
public final class BarAppRepair { // lv2-bundle: public, so Restore BYD home repairs BYD's bar too
    private BarAppRepair() {}

    public static BarRepair repair(Context context) {
        IBinder rails = RailsBroker.get().coreRails();
        if (rails != null && rails.isBinderAlive()) {
            try {
                IBinder ext = ILauncherRails.Stub.asInterface(rails).extension(BarContract.EXTENSION);
                if (ext != null) {
                    BarRepair r = IRailsBar.Stub.asInterface(ext).repair(BarContract.REPAIR_FACTORY);
                    if (r != null) return r;
                }
            } catch (Throwable unavailable) {
                // Repair here instead.
            }
        }
        return repairHere(context);
    }

    private static BarRepair repairHere(Context context) {
        int found = 0;
        int fixed = 0;
        StringBuilder d = new StringBuilder("in the app: ");
        try {
            File f = ScratchRoot.file("bar/journal.json");
            if (f.isFile()) {
                JSONObject j = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()),
                        StandardCharsets.UTF_8));
                if (j.optBoolean("held", false)) {
                    found |= BarContract.ITEM_JOURNAL;
                    if (j.optBoolean("policyTouched", false)) {
                        Settings.Global.putString(context.getContentResolver(), BarSystem.POLICY_CONTROL,
                                j.isNull("policyOriginal") ? null : j.optString("policyOriginal", null));
                    }
                    if (j.optBoolean("overscanTouched", false)) {
                        JSONArray a = j.optJSONArray("overscanOriginal");
                        BarSystem.setOverscan(0, a != null && a.length() == 4
                                ? new Rect(a.optInt(0), a.optInt(1), a.optInt(2), a.optInt(3)) : new Rect());
                    }
                    fixed |= BarContract.ITEM_JOURNAL;
                    d.append("journal restored; ");
                }
            }
        } catch (Throwable t) {
            d.append("journal unreadable; ");
        }
        try {
            String policy = Settings.Global.getString(context.getContentResolver(), BarSystem.POLICY_CONTROL);
            int hides = BydBar.navigationHiding(policy);
            if (hides != 0) {
                found |= hides;
                Settings.Global.putString(context.getContentResolver(), BarSystem.POLICY_CONTROL,
                        BydBar.withoutNavigationHiding(policy));
                if (BydBar.navigationHiding(Settings.Global.getString(context.getContentResolver(),
                        BarSystem.POLICY_CONTROL)) == 0) {
                    fixed |= hides;
                }
            }
            DisplayManager dm = context.getSystemService(DisplayManager.class);
            Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (display != null) {
                Rect o = new Rect();
                BarSystem.overscanOf(display, o);
                if (o.left != 0 || o.top != 0 || o.right != 0 || o.bottom != 0) {
                    found |= BarContract.ITEM_OVERSCAN;
                    BarSystem.setOverscan(0, new Rect());
                    BarSystem.overscanOf(display, o);
                    if (o.left == 0 && o.top == 0 && o.right == 0 && o.bottom == 0) fixed |= BarContract.ITEM_OVERSCAN;
                }
            }
        } catch (Throwable t) {
            return BarRepair.of(BarContract.REPAIR_FAILED, found, fixed, d + "failed: " + BarSystem.describe(t));
        }
        int status = found == 0 ? BarContract.REPAIR_NOTHING
                : (fixed & found) == found ? BarContract.REPAIR_FIXED : BarContract.REPAIR_FAILED;
        return BarRepair.of(status, found, fixed, d.toString());
    }
}
