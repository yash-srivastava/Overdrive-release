package com.overdrive.app.rails.host;

import android.content.pm.PackageManager;

import androidx.annotation.Nullable;

import com.overdrive.rails.RailsSigners;
import com.overdrive.rails.bundle.BundleContract;

/**
 * lv2-contribcore: the official OverDrive Launcher as a rails caller. A core signed with another key (a contributor's
 * own build) still serves the launcher package when it is signed with the official certificate, and only that
 * package: the caller's UID must belong to it alone. Every other caller still needs core's own key.
 */
public final class OfficialLauncher {
    private OfficialLauncher() {}

    /** Whether {@code uid} is the official launcher's. Two package manager reads; false when they can't be made. */
    public static boolean isCaller(@Nullable PackageManager pm, int uid) {
        if (pm == null) return false;
        try {
            String[] packages = pm.getPackagesForUid(uid);
            if (!onlyLauncher(packages)) return false;
            return accepts(packages, RailsSigners.current(pm, BundleContract.LAUNCHER_PACKAGE));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** The rule: the UID's packages are the launcher alone, and the launcher is signed with the official key alone. */
    static boolean accepts(@Nullable String[] packagesOfUid, @Nullable String[] launcherCerts) {
        return onlyLauncher(packagesOfUid) && RailsSigners.only(launcherCerts, RailsSigners.OFFICIAL_SHA256);
    }

    private static boolean onlyLauncher(@Nullable String[] packages) {
        return packages != null && packages.length == 1 && BundleContract.LAUNCHER_PACKAGE.equals(packages[0]);
    }
}
