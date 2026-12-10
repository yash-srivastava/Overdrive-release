package com.overdrive.app.server;

import android.content.Context;
import android.content.pm.PackageManager;

import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whether a Linux UID belongs to one of OverDrive's own Android apps: the main app
 * ({@value #MAIN_APP}, which also hosts the in-car UI's WebView) or the OverDrive Launcher
 * ({@value #LAUNCHER}). The main app is matched by its app id, in any Android user (a headless
 * system user runs apps as user 10). The launcher must also be signed with the main app's
 * certificate, as the rails already require (RailsCallerVerifier): another app could take its
 * package name where it is not installed. Every other UID, the shell and root included, is not
 * OverDrive's app; so is any UID while the package service cannot answer.
 */
public final class OverDriveApps {

    public static final String MAIN_APP = "com.overdrive.app";
    public static final String LAUNCHER = "com.overdrive.launcher";
    /** android.os.Process.SHELL_UID: adb shell, this daemon and its tunnel helpers. */
    public static final int SHELL_UID = 2000;

    private static final int PER_USER_RANGE = 100000;
    private static final int FIRST_APPLICATION_UID = 10000;
    private static final long VERDICT_TTL_MS = 60_000L;
    private static final long RESOLVE_RETRY_MS = 10_000L;

    /** Answers for tests in place of the package service. */
    interface Packages {
        /** The main app's UID in some user, or -1. */
        int mainAppUid();
        /** The packages of {@code uid}, or null. */
        String[] packagesFor(int uid);
        /** Whether {@code uid} is signed like {@code mainUid}. */
        boolean signedLike(int uid, int mainUid);
    }

    private static volatile Packages packages = new PlatformPackages();
    private static volatile int mainAppId = -1;
    private static volatile long mainResolvedAtMs = Long.MIN_VALUE / 2;
    private static final ConcurrentHashMap<Integer, long[]> LAUNCHER_VERDICTS = new ConcurrentHashMap<>();

    private OverDriveApps() {}

    /** Whether {@code uid} is the main app's, in any user. */
    public static boolean isMainApp(int uid) {
        if (uid < FIRST_APPLICATION_UID) return false;
        int app = mainAppId(uid % PER_USER_RANGE);
        return app >= FIRST_APPLICATION_UID && uid % PER_USER_RANGE == app;
    }

    /** Whether {@code uid} is the main app's or the launcher's (signed like the main app). */
    public static boolean isOwnApp(int uid) {
        if (isMainApp(uid)) return true;
        if (uid < FIRST_APPLICATION_UID) return false;
        long now = System.currentTimeMillis();
        long[] cached = LAUNCHER_VERDICTS.get(uid);
        if (cached != null && now - cached[1] >= 0 && now - cached[1] < VERDICT_TTL_MS) return cached[0] == 1;
        boolean launcher = isLauncher(uid);
        if (LAUNCHER_VERDICTS.size() > 64) LAUNCHER_VERDICTS.clear();
        LAUNCHER_VERDICTS.put(uid, new long[]{launcher ? 1 : 0, now});
        return launcher;
    }

    private static boolean isLauncher(int uid) {
        try {
            Packages p = packages;
            String[] names = p.packagesFor(uid);
            if (names == null) return false;
            boolean named = false;
            for (String name : names) named |= LAUNCHER.equals(name);
            if (!named) return false;
            int main = p.mainAppUid();
            return main >= FIRST_APPLICATION_UID && p.signedLike(uid, main);
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /**
     * The main app's app id, resolved once and again when a UID does not match it (at most every
     * 10 s): a reinstall gives the app a new UID.
     */
    private static int mainAppId(int candidateAppId) {
        int app = mainAppId;
        if (app == candidateAppId) return app;
        long now = System.currentTimeMillis();
        if (app >= 0 && now - mainResolvedAtMs < RESOLVE_RETRY_MS) return app;
        synchronized (OverDriveApps.class) {
            if (mainAppId == candidateAppId) return mainAppId;
            if (mainAppId >= 0 && now - mainResolvedAtMs < RESOLVE_RETRY_MS) return mainAppId;
            int uid;
            try {
                uid = packages.mainAppUid();
            } catch (Throwable unavailable) {
                uid = -1;
            }
            mainResolvedAtMs = now;
            if (uid >= FIRST_APPLICATION_UID) mainAppId = uid % PER_USER_RANGE;
            return mainAppId;
        }
    }

    /** Tests: answers in place of the package service; null restores it. Clears what was resolved. */
    static void setPackagesForTest(Packages test) {
        packages = test != null ? test : new PlatformPackages();
        mainAppId = -1;
        mainResolvedAtMs = Long.MIN_VALUE / 2;
        LAUNCHER_VERDICTS.clear();
    }

    /** The daemon's package service: its Context, else IPackageManager through ActivityThread. */
    private static final class PlatformPackages implements Packages {
        @Override
        public int mainAppUid() {
            PackageManager pm = packageManager();
            if (pm != null) {
                try {
                    return pm.getApplicationInfo(MAIN_APP, PackageManager.MATCH_UNINSTALLED_PACKAGES).uid;
                } catch (PackageManager.NameNotFoundException missing) {
                    return -1;
                } catch (RuntimeException unavailable) {
                    // Try the package service below.
                }
            }
            try {
                Object ipm = packageService();
                if (ipm == null) return -1;
                Method getUid = ipm.getClass().getMethod("getPackageUid", String.class, int.class, int.class);
                return (Integer) getUid.invoke(ipm, MAIN_APP, PackageManager.MATCH_UNINSTALLED_PACKAGES,
                        android.os.Process.myUid() / PER_USER_RANGE);
            } catch (Throwable unavailable) {
                return -1;
            }
        }

        @Override
        public String[] packagesFor(int uid) {
            PackageManager pm = packageManager();
            if (pm != null) {
                try {
                    return pm.getPackagesForUid(uid);
                } catch (RuntimeException unavailable) {
                    // Try the package service below.
                }
            }
            try {
                Object ipm = packageService();
                if (ipm == null) return null;
                return (String[]) ipm.getClass().getMethod("getPackagesForUid", int.class).invoke(ipm, uid);
            } catch (Throwable unavailable) {
                return null;
            }
        }

        @Override
        public boolean signedLike(int uid, int mainUid) {
            PackageManager pm = packageManager();
            if (pm != null) {
                try {
                    return pm.checkSignatures(uid, mainUid) == PackageManager.SIGNATURE_MATCH;
                } catch (RuntimeException unavailable) {
                    // Try the package service below.
                }
            }
            try {
                Object ipm = packageService();
                if (ipm == null) return false;
                Method m = ipm.getClass().getMethod("checkUidSignatures", int.class, int.class);
                return (Integer) m.invoke(ipm, uid, mainUid) == PackageManager.SIGNATURE_MATCH;
            } catch (Throwable unavailable) {
                return false;
            }
        }

        private static PackageManager packageManager() {
            try {
                Context c = com.overdrive.app.daemon.CameraDaemon.getAppContext();
                return c != null ? c.getPackageManager() : null;
            } catch (Throwable broken) {
                return null;
            }
        }

        private static Object packageService() throws Exception {
            return Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null);
        }
    }
}
