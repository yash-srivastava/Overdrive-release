package com.overdrive.app.byd;

import java.util.function.BooleanSupplier;

/** When the four-door write backs up the regular local unlock, independent of Android and the vendor SDK. */
final class FourDoorUnlockPolicy {
    static final int DOOR_UNLOCK = 1;
    static final int DOOR_LOCK = 2;
    static final long CONFIRM_MS = 4_000L;
    static final long CONFIRM_POLL_MS = 250L;
    /** An unconfirmed unlock this soon after an accepted one, door still locked, is that unlock's re-send. */
    static final long RESEND_WINDOW_MS = 15_000L;
    private static final long NONE = Long.MIN_VALUE;

    interface Port {
        boolean aborted();
        boolean enabled();
        boolean diLink5();
        String blockReason();
        boolean requestExpired();
        int readDoor();
        /** The write ordered as the newest door intent; null when {@code expected} was superseded. */
        RemoteKeySequence.IntentWrite write(long expected);
        long doorIntent();
        long elapsedMs();
        void sleep(long millis) throws InterruptedException;
        void log(String message);
        void warn(String message);
        /** True once the four-door write has unlocked this car's locked driver door in this situation. */
        boolean leadsUnlock();
        void worked();
        /** It went first and the door stayed locked. True when it no longer goes first. */
        boolean missed();
    }

    private volatile long lastAcceptedUnlockMs = NONE;

    private enum Landing { UNLOCKED, STILL_LOCKED, UNREADABLE, STOPPED }

    /** A four-door write that went out with rc 0, and the driver door's reading just before it. */
    private static final class Sent {
        final long intent;
        final int before;

        Sent(long intent, int before) {
            this.intent = intent;
            this.before = before;
        }
    }

    /**
     * {@code primary} is the regular local unlock and registers {@code primaryIntents} door intents of
     * its own. The four-door write follows it when it fails; for an unconfirmed ({@code confirm=false})
     * re-send of an accepted unlock the door still reads locked after, it goes first instead. Once it has
     * unlocked this car's locked door, a confirmed unlock sends it first; if the door then stays locked
     * the regular order runs as before, so a car that was asleep for the first write gets it again after
     * the regular unlock has woken it. Two misses in a row drop the lead.
     */
    boolean unlock(Port port, boolean confirm, int primaryIntents, BooleanSupplier primary) {
        long intent = port.doorIntent();
        if (confirm && leads(port)) {
            Sent first = send(port, intent, "first (it unlocked this car before)");
            if (first != null) {
                Landing landing = await(port, first.intent);
                if (landing != Landing.STILL_LOCKED) {
                    if (landing == Landing.UNLOCKED && first.before == DOOR_LOCK) recordWorked(port);
                    lastAcceptedUnlockMs = port.elapsedMs();
                    return true;
                }
                recordMissed(port);
                intent = first.intent;
            }
        }
        boolean resend = !confirm && followsUnlandedUnlock(port);
        boolean sentFirst = resend && send(port, intent, "before a re-sent unlock") != null;
        boolean done = primary.getAsBoolean() || sentFirst;
        if (!done && !resend) {
            Sent write = send(port, intent + primaryIntents, "after a failed unlock");
            done = write != null && (!confirm || landed(port, write));
        }
        if (done) lastAcceptedUnlockMs = port.elapsedMs();
        return done;
    }

    /** False only when the door stayed locked. Turning a locked door unlocked makes the write go first. */
    private static boolean landed(Port port, Sent write) {
        Landing landing = await(port, write.intent);
        if (landing == Landing.UNLOCKED && write.before == DOOR_LOCK) recordWorked(port);
        return landing != Landing.STILL_LOCKED;
    }

    private static boolean leads(Port port) {
        try {
            return port.leadsUnlock();
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static void recordWorked(Port port) {
        try {
            if (!port.leadsUnlock()) port.log("four-door: unlocked this car; it goes first from now on");
            port.worked();
        } catch (Throwable unavailable) {
            port.warn("four-door: could not record the unlock order: " + unavailable.getClass().getSimpleName());
        }
    }

    private static void recordMissed(Port port) {
        try {
            if (port.missed()) port.log("four-door: no longer goes first (driver door still locked)");
        } catch (Throwable unavailable) {
            port.warn("four-door: could not record the unlock order: " + unavailable.getClass().getSimpleName());
        }
    }

    private boolean followsUnlandedUnlock(Port port) {
        long last = lastAcceptedUnlockMs;
        return last != NONE && port.elapsedMs() - last <= RESEND_WINDOW_MS
                && readDoor(port) == DOOR_LOCK;
    }

    /** Null unless the write went out and returned 0. */
    private static Sent send(Port port, long expected, String trigger) {
        if (Thread.currentThread().isInterrupted() || port.aborted() || port.diLink5()) return null;
        if (!port.enabled()) {
            port.log("four-door: skipped " + trigger + " (disabled by config)");
            return null;
        }
        int before = readDoor(port);
        if (before == DOOR_UNLOCK) {
            port.log("four-door: skipped " + trigger + " (driver door reads unlocked)");
            return null;
        }
        if (port.requestExpired()) {
            port.log("four-door: skipped " + trigger + " (request expired)");
            return null;
        }
        String block = blockReason(port);
        if (block != null) {
            port.log("four-door: skipped " + trigger + " (not confirmed parked: " + block + ")");
            return null;
        }
        RemoteKeySequence.IntentWrite write;
        try {
            write = port.write(expected);
        } catch (Throwable failure) {
            Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
            port.warn("four-door: write failed " + trigger + ": " + cause.getClass().getSimpleName()
                    + (cause.getMessage() != null ? " " + cause.getMessage() : ""));
            return null;
        }
        if (write == null) {
            port.log("four-door: skipped " + trigger + " (superseded by a newer door command)");
            return null;
        }
        port.log("four-door: sent " + trigger + " door=" + before + " rc=" + write.rc);
        if (write.rc != 0) {
            port.warn("four-door: refused rc=" + write.rc);
            return null;
        }
        return new Sent(write.intent, before);
    }

    /** Stopped on a newer door intent or an interrupt; unreadable when the door never read locked. */
    private static Landing await(Port port, long intent) {
        long start = port.elapsedMs();
        boolean readLocked = false;
        while (true) {
            if (port.doorIntent() != intent) return Landing.STOPPED;
            int state = readDoor(port);
            if (state == DOOR_UNLOCK) {
                port.log("four-door: driver door unlocked after " + (port.elapsedMs() - start) + "ms");
                return Landing.UNLOCKED;
            }
            if (state == DOOR_LOCK) readLocked = true;
            if (port.elapsedMs() - start >= CONFIRM_MS) break;
            try {
                port.sleep(CONFIRM_POLL_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return Landing.STOPPED;
            }
        }
        if (!readLocked) {
            port.log("four-door: accepted, driver door unreadable");
            return Landing.UNREADABLE;
        }
        port.warn("four-door: accepted, driver door still locked after " + CONFIRM_MS + "ms");
        return Landing.STILL_LOCKED;
    }

    private static int readDoor(Port port) {
        try {
            return port.readDoor();
        } catch (Throwable unavailable) {
            return 0;
        }
    }

    private static String blockReason(Port port) {
        try {
            return port.blockReason();
        } catch (Throwable unavailable) {
            return "state_unknown";
        }
    }
}
