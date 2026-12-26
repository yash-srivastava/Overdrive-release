package com.overdrive.app.byd;

/**
 * The DiLink 5 exterior-mirror fold: a button press, not a level. BYD sends 1 (fold) or 2
 * (unfold), waits 350 ms, then sends 0 (release); without the release, later presses did
 * nothing on a Sealion 7. The release goes out even after the request deadline, so a press is
 * never left held. The set call always returns -10, so the position is polled instead:
 * {@code getAutoExternalRearMirrorFoldActionState} is 1 folded and 2 unfolded. The rear-view
 * mirror device and the bodywork device write the same vehicle property. A position that cannot
 * be read (null, a non-number, or -10) ends the poll at once and counts as sent.
 */
public final class DiLink5MirrorFold {

    /** How long the press is held before the release. */
    public static final long PRESS_MS = 350;
    /** How long the position is polled for, after the press. */
    public static final long CONFIRM_MS = 5000;
    public static final long POLL_MS = 250;

    /** The car as this class needs it; a test stands in for the devices. */
    public interface Car {
        /** Whether the motion guard blocks a fold now; unfolding is never blocked. */
        boolean blocked();

        /** Presses ({@code value} 1 or 2) or releases (0); the device's own result. */
        Object send(int value);

        /** Sends 0 even after the request deadline, so a press is never left held. */
        Object release();

        /** 1 folded, 2 unfolded, anything else when unreadable. */
        Object position();

        void pause(long ms) throws InterruptedException;
    }

    private DiLink5MirrorFold() {
    }

    /**
     * Runs one fold or unfold; true when the press was taken and the position agrees or cannot be
     * read (null, a non-number, or -10 ends the poll at once).
     */
    public static boolean run(Car car, boolean fold) {
        if (fold && car.blocked()) return false;
        try {
            // Release a press an older version may have left held.
            car.send(0);
            car.pause(PRESS_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException e) {
            return false;
        }
        if (fold && car.blocked()) return false;
        int want = BydConstants.mirrorFoldCommand(fold);
        Object result = null;
        boolean interrupted = false;
        try {
            result = car.send(want);
        } catch (RuntimeException e) {
            // Still release below; a press that threw may still have reached the car.
        } finally {
            // The release always runs: a press left held makes the next press do nothing.
            try {
                car.pause(PRESS_MS);
                car.release();
            } catch (InterruptedException e) {
                try {
                    car.release();
                } catch (RuntimeException ignored) {
                }
                Thread.currentThread().interrupt();
                interrupted = true;
            }
        }
        if (interrupted) return false;
        int code = number(result);
        if (code != 0 && code != BydConstants.MIRROR_FOLD_RESULT_NO_SIGNAL) return false;
        Object last = null;
        for (long waited = 0; waited < CONFIRM_MS; waited += POLL_MS) {
            try {
                car.pause(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            last = car.position();
            int at = number(last);
            if (at == want) return true;
            // Unreadable (null, non-number, or -10): the position cannot be read, so stop
            // waiting the rest of the window.
            if (at != 1 && at != 2) return true;
        }
        // A readable position that stayed at the other end means the mirrors did not follow.
        return false;
    }

    /** The int value, or a value outside every position (Integer.MIN_VALUE) when not a Number. */
    static int number(Object value) {
        return value instanceof Number ? ((Number) value).intValue() : Integer.MIN_VALUE;
    }
}
