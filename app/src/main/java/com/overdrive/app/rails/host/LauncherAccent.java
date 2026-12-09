package com.overdrive.app.rails.host;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.byd.light.AmbientPalette;
import com.overdrive.app.byd.light.LightConstants;
import com.overdrive.rails.accent.AccentContract;
import com.overdrive.rails.bundle.BundleContract;

/**
 * lv2-ambientaccent: core's side of the launcher's accent (AccentContract): the automation action's call into the
 * OverDrive Launcher, and the car's ambient colours its editor offers.
 */
public final class LauncherAccent {
    private LauncherAccent() {}

    /** How setting the accent ended. */
    public enum Outcome { SET, INVALID, NOT_INSTALLED, OFF, TOO_OLD, REFUSED, FAILED }

    /** An outcome and a plain English line saying it, for the log. */
    public static final class Result {
        @NonNull public final Outcome outcome;
        @NonNull public final String message;

        Result(@NonNull Outcome outcome, @NonNull String message) {
            this.outcome = outcome;
            this.message = message;
        }

        public boolean ok() {
            return outcome == Outcome.SET;
        }
    }

    // The car's palette as the rails source last read it, as #RRGGBB; null while unknown.
    private static volatile String[] carColours;

    /** Reader thread: the car's ambient palette (ARGB) the rails source found, or null. */
    static void carPalette(@Nullable int[] argb) {
        if (argb == null) {
            carColours = null;
            return;
        }
        String[] hex = new String[argb.length];
        for (int i = 0; i < argb.length; i++) hex[i] = AmbientPalette.toHex(argb[i]);
        carColours = hex;
    }

    /** The colours the action's editor offers: the car's own once the rails have read them, else BYD's 31. */
    @NonNull
    public static String[] carColours() {
        String[] c = carColours;
        return c != null ? c : LightConstants.AMBIENT_COLOURS;
    }

    /**
     * Sets the launcher's accent to {@code value} (an AccentContract accent). Blocks for the provider call, which may
     * start the launcher's process first.
     */
    @NonNull
    public static Result set(@Nullable String value) {
        String accent = AccentContract.normalise(value);
        if (accent == null) return new Result(Outcome.INVALID, "\"" + value + "\" is not a launcher accent");
        int user = RailsBrokerLink.foregroundUser();
        Bundle reply;
        try {
            reply = RailsBrokerLink.call(AccentContract.LAUNCHER_AUTHORITY, AccentContract.METHOD_SET, accent, null,
                    user >= 0 ? user : 0);
        } catch (IllegalStateException absent) {
            // No provider: no launcher, a launcher that is off, or one older than the accent contract.
            return whyAbsent();
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            return new Result(Outcome.FAILED, "the OverDrive Launcher could not be reached (" + c.getClass().getSimpleName()
                    + (c.getMessage() != null ? ": " + c.getMessage() : "") + ")");
        }
        return of(accent, reply);
    }

    /** What the launcher's reply says. */
    @NonNull
    private static Result of(@NonNull String accent, @Nullable Bundle reply) {
        if (reply == null) return new Result(Outcome.REFUSED, "the OverDrive Launcher refused the accent");
        return of(accent, reply.getInt(AccentContract.EXTRA_STATUS, AccentContract.STATUS_INVALID),
                reply.getBoolean(AccentContract.EXTRA_MATCHING, false));
    }

    /** What a reply of {@code status} (AccentContract.STATUS_*) and {@code matching} says. */
    @NonNull
    static Result of(@NonNull String accent, int status, boolean matching) {
        if (status == AccentContract.STATUS_REFUSED) {
            return new Result(Outcome.REFUSED, "the OverDrive Launcher refused the accent");
        }
        if (status != AccentContract.STATUS_OK) {
            return new Result(Outcome.INVALID, "the OverDrive Launcher doesn't know the accent " + accent);
        }
        return new Result(Outcome.SET, AccentContract.AMBIENT.equals(accent)
                ? "the OverDrive Launcher's accent matches the ambient light again"
                + (matching ? "" : ", but the launcher has it off")
                : "the OverDrive Launcher's accent is " + accent + " now");
    }

    /** Why the launcher's provider isn't there, from the package manager. */
    @NonNull
    private static Result whyAbsent() {
        Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
        ApplicationInfo ai = null;
        if (ctx != null) {
            try {
                ai = ctx.getPackageManager().getApplicationInfo(BundleContract.LAUNCHER_PACKAGE, 0);
            } catch (PackageManager.NameNotFoundException missing) {
                return new Result(Outcome.NOT_INSTALLED, "the OverDrive Launcher isn't installed");
            } catch (RuntimeException unreadable) {
                ai = null;
            }
        }
        if (ai != null && !ai.enabled) return new Result(Outcome.OFF, "the OverDrive Launcher is turned off");
        // installed and on, yet no provider: an older launcher, or one that didn't start in time (or runs in another user)
        return new Result(Outcome.TOO_OLD, ai != null
                ? "the OverDrive Launcher didn't take the accent: it is too old for automations (update it), or it didn't start in time"
                : "the OverDrive Launcher isn't installed, is turned off, or is too old to take an accent");
    }
}
