package com.overdrive.app.rails.bundle;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * lv2-boothome: putting the launcher back as the home after the head unit restarts, when that is what the owner chose.
 *
 * <p>HOME can be gone when the head unit comes back. Android 10 clears a third-party home's default for good the moment
 * it crashes while it is the home (one crash; seen on the emulator), and gives HOME to the head unit's own home (its
 * fallback holder) whenever the launcher leaves the HOME candidates; BYD's own launcher also brings back its "best
 * home" as it starts, which is at every boot, and after ACC on under some conditions (its DiLink 5 build: a home set in
 * Android's chooser, a car type change). Nothing put the launcher back after a restart: core found HOME gone only at
 * its first HOME watch round (15 s after the daemon started, and another 8 s to confirm), only offered it back in a
 * notice, and meanwhile the bar host had already brought our bar up over BYD's home.
 *
 * <p>So the first daemon start after a boot looks at HOME at once, while the launcher is wanted as the home and was not
 * seen losing it before the restart. Until that look (and a restore it needs) is done, the bar host holds our bar
 * (BYD's bar stays). The launcher is put back when the head unit's own home (a system app) or nobody (Android would
 * ask) has HOME, at most {@link #MAX_RESTORES} times, for {@link #WINDOW_MS} ms after the start. It is left alone, and
 * the HOME watch's notice offers it back as before, when another app the owner installed has HOME, when Android's or
 * the head unit's home picker is on screen (the owner is choosing), when the launcher is off or not ours, and when the
 * launcher's own "Use as home" is off (that switch is the owner's choice: it is then not wanted any more). A restore
 * that keeps failing holds the bar until the launcher is the home again or the owner keeps the other one.
 *
 * <p>The same window also opens without a restart (#home-key): BYD's launcher takes HOME back when the car wakes from
 * sleep (ACC on, the head unit never restarted), and then a Home press on our bar went to BYD's home until the owner
 * made the launcher the default again in OverDrive. So the window also opens at each ACC on, at a Home press on our bar
 * while HOME isn't the launcher's, and back in P after the driving hand-over ({@link #armAgain}). Those windows never
 * hold our bar: it was up already.
 *
 * <p>Pure, except {@link #bootId()}; the bundle thread runs it.
 */
final class BootHome {
    /** Not a restart with the launcher wanted (or that is over): the HOME watch as always, no hold. */
    static final int NONE = 0;
    /** Armed, before the first look: the bar waits. */
    static final int LOOKING = 1;
    /** Putting the launcher back: the bar waits. */
    static final int RESTORING = 2;
    /** The launcher is the home: watched closely until the window ends, put back again if BYD's home takes it. */
    static final int WATCHING = 3;
    /** Every try failed: the HOME watch's notice offers it back, and the bar waits until it is back or not wanted. */
    static final int FAILED = 4;

    /** The first look, once core's context is up. */
    static final long FIRST_LOOK_MS = 300;
    /** How often HOME is read during the window (one resolveActivity). */
    static final long LOOK_MS = 2_000;
    /** How long after the daemon's start a lost HOME is put back by itself. */
    static final long WINDOW_MS = 3 * 60_000;
    /** A daemon start this long after the boot doesn't arm: the owner has been using the head unit already. */
    static final long RECENT_BOOT_MS = 10 * 60_000;
    /** No look possible this long (no context): the bar stops waiting. */
    static final long LOOK_GIVE_UP_MS = 30_000;
    static final int MAX_RESTORES = 3;

    /** What one look decides. */
    enum Step {
        /** The launcher is the home. */
        OURS,
        /** Put the launcher back now. */
        RESTORE,
        /** Not ours to move: the HOME watch and its notice, as before. */
        LEAVE,
        /** The launcher's own "Use as home" is off: no longer wanted as the home. */
        NOT_WANTED,
        /** Tried {@link #MAX_RESTORES} times: give up (the notice offers it back). */
        GIVE_UP,
        /** Android's boot-time home (Settings' FallbackHome, while the user is still locked): look again soon. */
        WAIT,
        /** The window is over. */
        DONE,
    }

    /** What a look sees. */
    static final class Look {
        long sinceStartMs;
        boolean wanted;
        boolean ours;
        /** Installed and turned on. */
        boolean launcherOn;
        boolean signerOk;
        /** The launcher's HOME entry (its HomeAlias) is on. */
        boolean aliasOn;
        /** Who has HOME; null when Android would ask. */
        String homePackage;
        /** That home is a system app (the head unit's own). */
        boolean homeSystem;
        /** That home is Android's boot-time fallback (a negative priority: the user isn't unlocked yet). */
        boolean homeBootFallback;
        /** A home picker is on screen: Settings' or the role dialog. */
        boolean pickerInFront;
        int restores;
    }

    private BootHome() {}

    /** Whether this daemon start arms the restore. */
    static boolean arm(boolean newBoot, long sinceBootMs, Boolean homeWanted, long homeTakenAtMs) {
        return newBoot && sinceBootMs >= 0 && sinceBootMs < RECENT_BOOT_MS && Boolean.TRUE.equals(homeWanted)
                && homeTakenAtMs <= 0;
    }

    /**
     * Whether a window opens now on an event that isn't a restart: the car woke (ACC on), a Home press on our bar while
     * HOME isn't the launcher's, or P again after the driving hand-over. The launcher must be wanted as the home, and a
     * take seen before must be one {@link #takenRestorable} lets core undo.
     */
    static boolean armAgain(Boolean homeWanted, long homeTakenAtMs, boolean takenRestorable) {
        return Boolean.TRUE.equals(homeWanted) && (homeTakenAtMs <= 0 || takenRestorable);
    }

    /**
     * Whether a take seen before may be undone without the owner: nobody has HOME (a crash cleared it), or the head
     * unit's own home took it while no home picker was on screen (BYD's launcher bringing back its "best home"). A home
     * the owner picked, or another app the owner installed, stays: the notice offers the launcher back.
     */
    static boolean takenRestorable(String takenBy, boolean takenBySystemHome, boolean takenWhilePicking) {
        if (takenWhilePicking) return false;
        return takenBy == null || takenBySystemHome;
    }

    /**
     * Whether our bar's Home press opens the launcher itself instead of sending Android's HOME, which goes to whoever
     * has HOME: the launcher is wanted as the home, on and ours, but isn't the home now. Not out of P on a head unit that
     * blocks apps while driving: there the head unit's own home is the one to show (#2193).
     */
    static boolean barHomeOpensLauncher(boolean wanted, boolean ours, boolean launcherOn, boolean signerOk,
                                        boolean aliasOn, boolean appsBlockedNow) {
        return wanted && !ours && launcherOn && signerOk && aliasOn && !appsBlockedNow;
    }

    static Step step(Look l) {
        if (!l.wanted) return Step.LEAVE;
        if (l.ours) return l.sinceStartMs > WINDOW_MS ? Step.DONE : Step.OURS;
        if (l.sinceStartMs > WINDOW_MS) return Step.DONE;
        if (!l.launcherOn || !l.signerOk) return Step.LEAVE;
        if (!l.aliasOn) return Step.NOT_WANTED;
        if (l.homeBootFallback) return Step.WAIT;
        if (l.pickerInFront) return Step.LEAVE;
        if (l.homePackage != null && !l.homeSystem) return Step.LEAVE;
        if (l.restores >= MAX_RESTORES) return Step.GIVE_UP;
        return Step.RESTORE;
    }

    /** {@link #holds(int, boolean, boolean)}, for a window that may hold the bar (a restart's; the others never do). */
    static boolean holds(int phase, boolean wanted, boolean ours, boolean windowHoldsBar) {
        return windowHoldsBar && holds(phase, wanted, ours);
    }

    /** Whether the bar host holds our bar in {@code phase}, the launcher wanted as the home but not it. */
    static boolean holds(int phase, boolean wanted, boolean ours) {
        if (phase == LOOKING || phase == RESTORING) return true;
        return phase == FAILED && wanted && !ours;
    }

    /**
     * Whether the screen in front ({@code frontPackage}, its activity a home or not) means the owner is picking a home:
     * Android's settings and role dialog. Settings' own boot-time home is no picker.
     */
    static boolean picker(String frontPackage, boolean frontIsHome) {
        if (frontPackage == null || frontIsHome) return false;
        switch (frontPackage) {
            case "com.android.settings":
            case "com.android.permissioncontroller":
            case "com.google.android.permissioncontroller":
            case "com.android.packageinstaller":
                return true;
            default:
                return false;
        }
    }

    /**
     * Whether, with {@code frontPackage}/{@code frontClass} on screen, a Home press should bring the launcher forward:
     * another home, or Android's chooser, is there (an app the owner opened stays). {@code homeActivities} holds
     * "package/class" of every HOME activity, an alias's target too.
     */
    static boolean homeInFront(String frontPackage, String frontClass, java.util.Collection<String> homeActivities) {
        if (frontPackage == null) return false;
        if (com.overdrive.rails.bundle.BundleContract.LAUNCHER_PACKAGE.equals(frontPackage)) return false;
        if ("android".equals(frontPackage)) return true;
        return frontClass != null && homeActivities.contains(frontPackage + "/" + frontClass);
    }

    /** This boot's id (the kernel's random boot_id), or null where it can't be read. */
    static String bootId() {
        try {
            File f = new File("/proc/sys/kernel/random/boot_id");
            String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII).trim();
            return s.isEmpty() || s.length() > 64 ? null : s;
        } catch (Throwable unreadable) {
            return null;
        }
    }

    static String phaseName(int phase) {
        switch (phase) {
            case LOOKING: return "looking";
            case RESTORING: return "restoring";
            case WATCHING: return "watching";
            case FAILED: return "failed";
            default: return "none";
        }
    }
}
