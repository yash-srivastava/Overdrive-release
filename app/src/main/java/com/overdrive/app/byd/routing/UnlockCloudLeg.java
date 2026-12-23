package com.overdrive.app.byd.routing;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * One cloud unlock, judged by the car's own driver door. BYD's result poll can fail for a command the car
 * carries out, so the door is read while the leg runs and for a short while after it.
 */
public final class UnlockCloudLeg {
    private static final int DOOR_UNLOCK = 1;
    static final long POLL_MS = 350L;
    /** The door can follow a few seconds after the result poll gives up. */
    static final long AFTER_LEG_MS = 8_000L;

    private static final AtomicLong LOCK_REQUESTS = new AtomicLong();

    public final VehicleCommandRouter.CommandResult result;
    /** The driver door read unlocked twice in a row. */
    public final boolean landed;
    /** A lock was asked for after this unlock; nothing more may be sent for it. */
    public final boolean superseded;

    private UnlockCloudLeg(VehicleCommandRouter.CommandResult result, boolean landed, boolean superseded) {
        this.result = result;
        this.landed = landed;
        this.superseded = superseded;
    }

    /** Every local lock write reports here, whatever asked for it. */
    static void noteLockRequested() { LOCK_REQUESTS.incrementAndGet(); }

    /** The command left the head unit, so an unlocked door can be its doing. */
    public boolean sent() {
        return result.outcome == VehicleCommandRouter.Outcome.SUCCESS
                || result.outcome == VehicleCommandRouter.Outcome.UNKNOWN;
    }

    /**
     * Runs {@code leg} on the calling thread, which carries the request's step-up approval. The door is
     * watched from a second thread that interrupts the leg once the door is unlocked or a lock is asked
     * for; the router cancels an interrupted leg and sends nothing afterwards. Call it with a locked door.
     */
    public static UnlockCloudLeg run(Supplier<VehicleCommandRouter.CommandResult> leg, IntSupplier door)
            throws InterruptedException {
        Watch watch = new Watch(door, Thread.currentThread(), LOCK_REQUESTS.get());
        Thread watcher = new Thread(watch, "unlock-door-watch");
        watcher.setDaemon(true);
        watcher.start();
        try {
            VehicleCommandRouter.CommandResult result;
            try {
                result = leg.get();
            } finally {
                if (watch.legEnded()) Thread.interrupted();
            }
            UnlockCloudLeg ended = new UnlockCloudLeg(result, watch.landed, watch.superseded);
            // A leg that timed out had the door watched all along.
            if (!ended.sent() || ended.landed || ended.superseded
                    || result.error instanceof java.util.concurrent.TimeoutException) return ended;
            watcher.join(AFTER_LEG_MS);
            return new UnlockCloudLeg(result, watch.landed, watch.superseded);
        } finally {
            watch.stopped = true;
        }
    }

    private static final class Watch implements Runnable {
        private final IntSupplier door;
        private final Thread caller;
        private final long lockRequests;
        private boolean legRunning = true;
        private boolean interrupted;
        volatile boolean stopped;
        volatile boolean landed;
        volatile boolean superseded;

        Watch(IntSupplier door, Thread caller, long lockRequests) {
            this.door = door;
            this.caller = caller;
            this.lockRequests = lockRequests;
        }

        @Override public void run() {
            int unlockedReads = 0;
            while (!stopped) {
                if (LOCK_REQUESTS.get() != lockRequests) {
                    superseded = true;
                    break;
                }
                unlockedReads = readDoor() == DOOR_UNLOCK ? unlockedReads + 1 : 0;
                if (unlockedReads == 2) {
                    landed = true;
                    break;
                }
                try {
                    Thread.sleep(POLL_MS);
                } catch (InterruptedException ended) {
                    return;
                }
            }
            if (landed || superseded) interruptLeg();
        }

        private int readDoor() {
            try {
                return door.getAsInt();
            } catch (Throwable unavailable) {
                return 0;
            }
        }

        /** Never interrupts the caller once its leg has returned. */
        private synchronized void interruptLeg() {
            if (!legRunning) return;
            interrupted = true;
            caller.interrupt();
        }

        synchronized boolean legEnded() {
            legRunning = false;
            return interrupted;
        }
    }
}
