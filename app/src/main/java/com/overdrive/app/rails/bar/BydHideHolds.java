package com.overdrive.app.rails.bar;

import androidx.annotation.Nullable;

import java.util.Set;
import java.util.TreeSet;

/**
 * The features holding BYD's own bar hidden ({@link BarHost#holdBydBarHidden}), and when such a hold keeps it hidden.
 *
 * <p>While one holds, every restore of BYD's bar that only follows our bar going away (the launcher died, hangs,
 * detached or was replaced; our bar waits for another feature's {@link BarHost#setHold}; no launcher after start)
 * hides it instead, with no band. Our bar coming back puts the usual band in force again. A hold never outlives our
 * bar for good: with the bar turned off or unsupported, the launcher removed or turned off, or OverDrive removed, BYD's
 * bar comes back whatever holds it. Core stopping and power off restore it too.
 *
 * <p>Pure: the caller passes in what it knows, so it runs in a plain JVM test. Any thread.
 */
final class BydHideHolds {
    private final Set<String> owners = new TreeSet<>();

    /** {@code owner} starts or stops holding; true when that changed anything. */
    synchronized boolean set(String owner, boolean hold) {
        if (owner == null || owner.isEmpty()) return false;
        return hold ? owners.add(owner) : owners.remove(owner);
    }

    synchronized boolean any() {
        return !owners.isEmpty();
    }

    /** The owners for the log ("kiosk, service"), or null when none holds. */
    @Nullable
    synchronized String describe() {
        return owners.isEmpty() ? null : String.join(", ", owners);
    }

    /**
     * Whether BYD's bar stays hidden now instead of coming back: a hold is set, and our bar is only away, not gone for
     * good.
     *
     * @param barEnabled the launcher asks for our bar
     * @param platformOk our bar can run on this head unit
     * @param launcherThere the launcher is installed and not turned off
     * @param coreThere OverDrive itself is still installed (the daemon outlives its APK)
     */
    boolean keepsHidden(boolean barEnabled, boolean platformOk, boolean launcherThere, boolean coreThere) {
        return any() && barEnabled && platformOk && launcherThere && coreThere;
    }
}
