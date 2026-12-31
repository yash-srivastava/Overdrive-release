package com.overdrive.app.launcher;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.util.ShellUser;

import org.json.JSONObject;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

/** Package checks for active casts and the one-time ACC-on auto-start decision. */
public final class CastPackageRecovery {
    private static final long SETTINGS_CLEAR_GRACE_MS = 60_000L;
    private static final Set<String> pendingPackages = new HashSet<>();

    private CastPackageRecovery() {}

    /** True/false when PackageManager can answer; null when the query is unavailable. */
    public static Boolean isInstalled(String pkg) {
        if (pkg == null || pkg.trim().isEmpty() || !AppLauncher.isValidPackageName(pkg.trim())) return false;
        final Context context;
        try {
            context = ShellUser.context(CameraDaemon.getAppContext());
        } catch (Throwable unavailable) {
            return null;
        }
        if (context == null) return null;
        try {
            context.getPackageManager().getApplicationInfo(pkg.trim(), 0);
            return true;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /** Clear matching saved settings only if the package is still absent after 60 seconds. */
    public static void onMissing(String pkg) {
        if (pkg == null || pkg.trim().isEmpty() || !AppLauncher.isValidPackageName(pkg.trim())) return;
        final String packageName = pkg.trim();
        synchronized (pendingPackages) {
            if (!pendingPackages.add(packageName)) return;
        }
        Thread grace = new Thread(() -> {
            PackageMissingTracker tracker = new PackageMissingTracker(SETTINGS_CLEAR_GRACE_MS);
            tracker.observe(false, SystemClock.elapsedRealtime());
            try {
                Thread.sleep(SETTINGS_CLEAR_GRACE_MS);
                Boolean installed = isInstalled(packageName);
                if (installed != null) {
                    long now = SystemClock.elapsedRealtime();
                    tracker.observe(installed.booleanValue(), now);
                    if (tracker.isExpired(now)) clearSavedSettings(packageName);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                synchronized (pendingPackages) {
                    pendingPackages.remove(packageName);
                }
            }
        }, "CastPackageRemovalGrace");
        grace.setDaemon(true);
        try {
            grace.start();
        } catch (Throwable failure) {
            synchronized (pendingPackages) {
                pendingPackages.remove(packageName);
            }
            CameraDaemon.log("CastPackageRecovery: could not start grace check: " + failure.getMessage());
        }
    }

    private static void clearSavedSettings(String removedPkg) {
        try {
            JSONObject projection = com.overdrive.app.config.UnifiedConfigManager.forceReload()
                    .optJSONObject("projection");
            if (projection == null) return;
            JSONObject patch = new JSONObject();
            if (removedPkg.equals(projection.optString("autoStartPackage", ""))) {
                patch.put("autoStartPackage", "").put("autoStartOnAcc", false);
            }
            JSONObject windows = projection.optJSONObject("windows");
            if (windows != null && windows.has(removedPkg)) {
                JSONObject remaining = new JSONObject();
                Iterator<String> keys = windows.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    if (!removedPkg.equals(key)) remaining.put(key, windows.get(key));
                }
                patch.put("windows", remaining);
            }
            if (patch.length() > 0) {
                com.overdrive.app.config.UnifiedConfigManager.updateSection("projection", patch);
                CameraDaemon.log("CastPackageRecovery: cleared saved settings for " + removedPkg);
            }
        } catch (Throwable failure) {
            CameraDaemon.log("CastPackageRecovery: clear saved settings failed: " + failure.getMessage());
        }
    }
}
