package com.overdrive.app.rails.host;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Process;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.RailsContract;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Decides, for every rails call, whether the calling UID may use the rails: its package must be signed with the main
 * app's own certificate (com.overdrive.app). That covers the official and the debug key alike, because each build
 * signs both apps with the same key. Nothing is cached, so an app reinstalled under a reused UID is judged afresh.
 * Each refused caller is logged once.
 *
 * <p>lv2-contribcore: the official launcher is also accepted on a core signed with another key (a contributor's own
 * build), by its package and the official certificate ({@link OfficialLauncher}). Only that verdict is kept, for 5 s,
 * so a pane's touch stream doesn't read the package manager for every event.
 */
final class RailsCallerVerifier {
    private static final int MAX_LOGGED = 64;
    private static final long OFFICIAL_KEEP_MS = 5_000L;

    private final Supplier<Context> context;
    private final DaemonLogger log;
    private final Set<String> refusedLogged = new HashSet<>();
    private volatile int appUid = -1;
    private volatile int officialUid = -1;
    private volatile long officialAt;
    private volatile boolean officialLogged;

    RailsCallerVerifier(Supplier<Context> context, DaemonLogger log) {
        this.context = context;
        this.log = log;
    }

    boolean allowed(int uid, String call) {
        // The daemon's own UID (shell) is never a launcher; a local call has no caller to check.
        if (uid == Process.myUid()) return refuse(uid, call, "the daemon's own uid");
        int verdict = check(uid);
        if (verdict == PackageManager.SIGNATURE_MATCH) return true;
        if (officialLauncher(uid)) return true;
        return refuse(uid, call, verdict == PackageManager.SIGNATURE_UNKNOWN_PACKAGE
                ? "unknown package" : "signature differs from " + RailsContract.CORE_PACKAGE);
    }

    // lv2-contribcore: the official launcher, signed with another key than this core.
    private boolean officialLauncher(int uid) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (uid == officialUid && now - officialAt < OFFICIAL_KEEP_MS) return true;
        boolean ok = OfficialLauncher.isCaller(packageManager(), uid);
        if (ok) {
            officialAt = now;
            officialUid = uid;
            if (!officialLogged) {
                officialLogged = true;
                log.info("Rails caller uid " + uid + " is the official OverDrive Launcher (core is signed with another key)");
            }
        } else if (uid == officialUid) {
            officialUid = -1;
        }
        return ok;
    }

    private int check(int uid) {
        PackageManager pm = packageManager();
        if (pm != null) {
            try {
                int app = appUid(pm);
                if (app < 0) return PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
                int verdict = pm.checkSignatures(uid, app);
                if (verdict == PackageManager.SIGNATURE_UNKNOWN_PACKAGE) appUid = -1;
                return verdict;
            } catch (RuntimeException unavailable) {
                // Fall back to the platform package service below.
            }
        }
        return checkViaPackageService(uid);
    }

    private int appUid(PackageManager pm) {
        int cached = appUid;
        if (cached >= 0) return cached;
        try {
            // Also when the app is installed only for another user (a headless system user runs apps as user 10):
            // signature checks compare app ids, whatever the user.
            int uid = pm.getApplicationInfo(RailsContract.CORE_PACKAGE, PackageManager.MATCH_UNINSTALLED_PACKAGES).uid;
            appUid = uid;
            return uid;
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            return -1;
        }
    }

    private PackageManager packageManager() {
        try {
            Context c = context.get();
            return c != null ? c.getPackageManager() : null;
        } catch (RuntimeException broken) {
            return null;
        }
    }

    // Without a usable context: IPackageManager.checkUidSignatures through ActivityThread's binder.
    private int checkViaPackageService(int uid) {
        try {
            Object ipm = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null);
            if (ipm == null) return PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
            int app = appUid;
            if (app < 0) {
                Method getUid = ipm.getClass().getMethod("getPackageUid", String.class, int.class, int.class);
                app = (Integer) getUid.invoke(ipm, RailsContract.CORE_PACKAGE,
                        PackageManager.MATCH_UNINSTALLED_PACKAGES, Process.myUid() / 100000);
                if (app < 0) return PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
                appUid = app;
            }
            Method m = ipm.getClass().getMethod("checkUidSignatures", int.class, int.class);
            return (Integer) m.invoke(ipm, uid, app);
        } catch (Throwable unavailable) {
            return PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
        }
    }

    private boolean refuse(int uid, String call, String why) {
        String pkg = packagesOf(uid);
        String key = uid + "/" + pkg;
        boolean first;
        synchronized (refusedLogged) {
            first = refusedLogged.size() < MAX_LOGGED && refusedLogged.add(key);
        }
        if (first) log.warn("Refused rails call " + call + " from uid " + uid + " (" + pkg + "): " + why);
        return false;
    }

    private String packagesOf(int uid) {
        PackageManager pm = packageManager();
        if (pm == null) return "?";
        try {
            String[] pkgs = pm.getPackagesForUid(uid);
            if (pkgs == null || pkgs.length == 0) return "?";
            return pkgs.length == 1 ? pkgs[0] : String.join(",", pkgs);
        } catch (RuntimeException unavailable) {
            return "?";
        }
    }
}
