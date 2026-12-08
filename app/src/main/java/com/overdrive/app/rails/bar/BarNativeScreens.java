package com.overdrive.app.rails.bar;

import androidx.annotation.Nullable;

import com.overdrive.app.monitor.GearMonitor;

/**
 * BYD's own screens the bar steps aside for, whatever the auto-hide setting: while one is up our bar slides away, the
 * band goes back to the apps (BYD's bar stays hidden, as over any full-screen app) and the edge strip that is left takes
 * no touches, so nothing of ours lies over it. The bar comes back {@link #SETTLE_MS} after the last reason ends.
 *
 * <p>The camera view is the case this is for. On DiLink 3 (the owner's Seal, logcat 2026-12-04 and 2026-12-05) it is
 * {@code com.byd.avc/.AutoVideoActivity}: BYD's own process starts it in a new task on display 0 from its gearbox rule
 * (R), its light rule (a turn signal: the side view) and its radar rule (an obstacle close by), keeps it up when R
 * ends (7 s after the last R to D there), and finishes it itself. BYD's settings open the same activity for the 360
 * view. Its window keeps the status bar and asks for no full screen, so neither auto-hide check sees it, yet it draws
 * to the panel's bottom edge: on Android 10 an activity's window gets the whole panel and the band only as an inset.
 *
 * <p>Three reasons hold the bar away: the car in R (before the camera view has even come up, and whatever app shows the
 * reverse picture), a listed package in front on display 0 (its task), and a listed package owning display 0's top
 * full-screen window as the window manager's policy has it (that window stands in when the task list can't be read).
 *
 * <p>Pure: every input is passed in, so it runs in a plain JVM test.
 */
final class BarNativeScreens {
    /** The car is in R. */
    static final int REVERSE = 1;
    /** A listed package's task is in front on display 0. */
    static final int FRONT = 1 << 1;
    /** A listed package owns display 0's top full-screen window. */
    static final int WINDOW = 1 << 2;

    /**
     * After the last reason ends, how long the bar stays away: R to N and back to R, or the camera view closing and
     * opening again (BYD reopens it for the next R or turn signal), never makes the bar flicker.
     */
    static final long SETTLE_MS = 1_500L;

    /**
     * The packages whose screens, in front on display 0, hold the bar away. Add one here when a car shows another BYD
     * screen that draws to the bottom edge while it is in use.
     */
    private static final String[] PACKAGES = {
            // The camera view: reverse, the 360 view, the turn-signal side view, the radar view (DiLink 3, 4, 100).
            "com.byd.avc",
            // DiLink 5's camera app (TsAvmCoordinator binds its AvmAndroidService). Core's bar does not run on
            // Android 11+ yet; listed so the list is right when it does.
            "com.ts.avm",
    };

    private BarNativeScreens() {}

    /** Whether {@code pkg}'s screens hold the bar away (an exact package name; null is never listed). */
    static boolean listed(@Nullable String pkg) {
        if (pkg == null) return false;
        for (String p : PACKAGES) if (p.equals(pkg)) return true;
        return false;
    }

    /** The reasons that hold now: the gear, the app in front on display 0, and the owner of its top window. */
    static int reasons(boolean reverse, @Nullable String front, @Nullable String topWindow) {
        int r = 0;
        if (reverse) r |= REVERSE;
        if (listed(front)) r |= FRONT;
        if (listed(topWindow)) r |= WINDOW;
        return r;
    }

    /**
     * Whether the car is in R for the bar: a debug build's scripted gear first, then the gear monitor's fresh reading
     * (it polls the gearbox five times a second), else the last gear change heard (the monitor's reading went stale or
     * the monitor isn't running), unless ACC is known to be off (the monitor stops then, and an R it last heard must
     * not keep the bar away). Anything that isn't a gear (P 1 to S 6) is unknown.
     */
    static boolean reverse(int debugGear, int freshGear, int lastChange, boolean accKnownOff) {
        if (isGear(debugGear)) return debugGear == GearMonitor.GEAR_R;
        if (isGear(freshGear)) return freshGear == GearMonitor.GEAR_R;
        return !accKnownOff && lastChange == GearMonitor.GEAR_R;
    }

    /**
     * R by a reading of now (a debug build's scripted gear first), not by the last change heard: while it holds, a BYD
     * bar write that waits for the camera view is never forced ({@link BarBydDefer}). A stale R doesn't count, so a
     * gear monitor that stopped can't keep BYD's bar waiting for good.
     */
    static boolean freshReverse(int debugGear, int freshGear) {
        if (isGear(debugGear)) return debugGear == GearMonitor.GEAR_R;
        return freshGear == GearMonitor.GEAR_R;
    }

    static boolean isGear(int g) {
        return g >= GearMonitor.GEAR_P && g <= GearMonitor.GEAR_S;
    }

    /** A debug build's scripted gear: "R", "N", "D", "P" (any case, the first letter counts) or 1 to 6; else -1. */
    static int gearOf(@Nullable String s) {
        if (s == null) return -1;
        String t = s.trim();
        if (t.isEmpty()) return -1;
        switch (Character.toUpperCase(t.charAt(0))) {
            case 'P': return GearMonitor.GEAR_P;
            case 'R': return GearMonitor.GEAR_R;
            case 'N': return GearMonitor.GEAR_N;
            case 'D': return GearMonitor.GEAR_D;
            case 'M': return GearMonitor.GEAR_M;
            case 'S': return GearMonitor.GEAR_S;
            default: break;
        }
        try {
            int g = Integer.parseInt(t);
            return isGear(g) ? g : -1;
        } catch (NumberFormatException notANumber) {
            return -1;
        }
    }

    /** The reasons in a few English words, for the log. */
    static String describe(int reasons, @Nullable String front, @Nullable String topWindow) {
        StringBuilder b = new StringBuilder();
        if ((reasons & REVERSE) != 0) b.append("reverse");
        if ((reasons & FRONT) != 0) b.append(b.length() > 0 ? ", " : "").append(front).append(" in front");
        if ((reasons & WINDOW) != 0 && ((reasons & FRONT) == 0 || !topWindow.equals(front))) {
            b.append(b.length() > 0 ? ", " : "").append(topWindow).append("'s window on top");
        }
        return b.length() > 0 ? b.toString() : "nothing";
    }

    /**
     * Whether the bar is held away, from the reasons as they come: held at once when one holds, let go
     * {@link #SETTLE_MS} after the last one ends, and kept without a gap when one comes back before that.
     */
    static final class Hold {
        private boolean held;
        private int reasons;
        /** When the last reason ended while held (uptime), or -1 while one holds or nothing is held. */
        private long clearedAt = -1L;
        private long since;

        /** Takes the reasons that hold at {@code now} (uptime ms); true when {@link #held} changed. */
        boolean update(int reasonsNow, long now) {
            reasons = reasonsNow;
            if (reasonsNow != 0) {
                clearedAt = -1L;
                if (held) return false;
                held = true;
                since = now;
                return true;
            }
            if (!held) return false;
            if (clearedAt < 0) clearedAt = now;
            if (now - clearedAt < SETTLE_MS) return false;
            held = false;
            clearedAt = -1L;
            return true;
        }

        boolean held() {
            return held;
        }

        /** The reasons last taken (0 while a held bar settles). */
        int reasons() {
            return reasons;
        }

        /** When the hold began (uptime ms); meaningful while held. */
        long since() {
            return since;
        }

        /** When a hold whose reasons have all ended lets go (uptime ms), or -1 while a reason holds or none is held. */
        long releaseAt() {
            return held && clearedAt >= 0 ? clearedAt + SETTLE_MS : -1L;
        }
    }
}
