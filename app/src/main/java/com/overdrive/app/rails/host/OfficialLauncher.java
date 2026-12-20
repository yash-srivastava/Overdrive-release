package com.overdrive.app.rails.host;

import android.app.PendingIntent;
import android.content.pm.PackageManager;

import androidx.annotation.Nullable;

import com.overdrive.rails.RailsContract;
import com.overdrive.rails.RailsSigners;
import com.overdrive.rails.bundle.BundleContract;

/**
 * lv2-contribcore: the official OverDrive Launcher as a rails caller. A core signed with another key (a contributor's
 * own build) still serves the launcher package when it is signed with the official certificate, and only that
 * package: the caller's UID must belong to it alone. Every other caller still needs core's own key.
 *
 * <p>lv2-contribaudit: the same goes for the broadcasts between the main app and the home (its front, its chips),
 * which otherwise need both ends to hold the rails' signature permission: a main app that carries no launcher can't
 * give it to the official launcher, so it asks the launcher to hold none ({@link #launcherReceiverPermission}) and
 * takes the home's word by the PendingIntent it carries ({@link #sentBy}).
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

    /**
     * lv2-contribaudit: the permission the receiver of an explicit broadcast to the launcher's package must hold. The
     * rails' own, as always; none (null) only from a main app that carries no launcher (a contributor's build) to the
     * installed launcher signed with the official key alone, which can't hold it there: then only that package gets
     * it. One package manager read in that case; not on the main thread.
     */
    @Nullable
    public static String launcherReceiverPermission(@Nullable PackageManager pm, boolean appCarriesLauncher) {
        if (appCarriesLauncher || pm == null) return RailsContract.PERMISSION;
        return receiverPermission(false, RailsSigners.current(pm, BundleContract.LAUNCHER_PACKAGE));
    }

    /** {@link #launcherReceiverPermission}'s rule: none only for the official launcher, from a build without one. */
    @Nullable
    static String receiverPermission(boolean appCarriesLauncher, @Nullable String[] launcherCerts) {
        return !appCarriesLauncher && RailsSigners.only(launcherCerts, RailsSigners.OFFICIAL_SHA256)
                ? null : RailsContract.PERMISSION;
    }

    /**
     * lv2-contribaudit: the UID that made {@code sender}, the PendingIntent a broadcast carries, as the system says it
     * (no other app can make one in the launcher's name); -1 when there is none or it can't be read. A binder call: not
     * on the main thread.
     */
    public static int creatorOf(@Nullable PendingIntent sender) {
        if (sender == null) return -1;
        try {
            return sender.getCreatorUid();
        } catch (RuntimeException unavailable) {
            return -1;
        }
    }

    /** lv2-contribaudit: whether the official launcher made {@code sender} ({@link #creatorOf}, {@link #isCaller}). */
    public static boolean sentBy(@Nullable PackageManager pm, @Nullable PendingIntent sender) {
        int uid = creatorOf(sender);
        return uid >= 0 && isCaller(pm, uid);
    }

    private static boolean onlyLauncher(@Nullable String[] packages) {
        return packages != null && packages.length == 1 && BundleContract.LAUNCHER_PACKAGE.equals(packages[0]);
    }
}
