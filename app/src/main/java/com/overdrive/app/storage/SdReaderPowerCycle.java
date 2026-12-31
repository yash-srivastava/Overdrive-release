package com.overdrive.app.storage;

import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.IOException;
import java.util.function.BooleanSupplier;

/**
 * Brings a stuck SD card back without a restart. The DiLink 3 kernel refuses all access to a disk once its card reader has
 * reported a changed card, and never lifts that again: the reader has to start anew. The kernel cuts the power of the USB
 * hub it hangs off ten seconds after the display is really off, not only dark, and gives it back with the display. So in a
 * parked car with a dark screen, the screen sleeps for those ten seconds. The other USB devices start anew too, as they do
 * whenever the head unit sleeps.
 */
final class SdReaderPowerCycle {
    static final long LIMIT_MS = 20_000L;
    static final long LOOK_MS = 250L;

    /** The reader kept its power, and would the next time too. */
    static final class StillPoweredException extends IOException {
        StillPoweredException() {
            super("it kept its power for " + LIMIT_MS / 1000 + " s with the screen off");
        }
    }

    interface Screen {
        void sleep() throws Exception;
        boolean isOn();
        void wake() throws Exception;
        /** The backlight only. */
        void darken();
        long nowMs();
        void pause(long ms) throws InterruptedException;
    }

    private SdReaderPowerCycle() {}

    /**
     * Unmount the card first. The screen is awake again afterwards, and dark if the car is still parked.
     *
     * @param readerThere whether the reader's disk still exists
     * @return after how long the reader lost its power, in ms
     */
    static long run(Screen screen, BooleanSupplier readerThere, BooleanSupplier parked) throws Exception {
        long start = screen.nowMs();
        try {
            screen.sleep();
            while (readerThere.getAsBoolean()) {
                if (!parked.getAsBoolean()) throw new IOException("the car is no longer parked");
                if (screen.isOn()) throw new IOException("the screen did not stay off");
                if (screen.nowMs() - start >= LIMIT_MS) throw new StillPoweredException();
                screen.pause(LOOK_MS);
            }
            return screen.nowMs() - start;
        } finally {
            // Awake already: that may have been the driver, so the light stays on. The parked keep-alive sees to it if not.
            boolean asleep = !screen.isOn();
            wake(screen);
            if (asleep && parked.getAsBoolean()) screen.darken();
        }
    }

    /** Whatever happens here, switching the car on wakes the screen as well. */
    private static void wake(Screen screen) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                screen.wake();
                return;
            } catch (Exception e) {
                if (attempt == 3) throw e;
            }
        }
    }

    static Screen screen(Context context) throws IOException {
        PowerManager power = context == null ? null : (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (power == null) throw new IOException("no power service");
        return new Screen() {
            /** BYD's own for switching off and on; its power service ignores other requests to sleep. */
            private static final int REASON_ACC = 9;

            @Override
            public void sleep() throws Exception {
                PowerManager.class.getMethod("goToSleep", long.class, int.class, int.class)
                        .invoke(power, SystemClock.uptimeMillis(), REASON_ACC, 0);
            }

            @Override
            public boolean isOn() {
                return power.isInteractive();
            }

            @Override
            public void wake() throws Exception {
                PowerManager.class.getMethod("wakeUp", long.class, int.class, String.class)
                        .invoke(power, SystemClock.uptimeMillis(), REASON_ACC, "ACC_ON");
            }

            @Override
            public void darken() {
                try {
                    PowerManager.class.getMethod("TurnBacklightOff", long.class).invoke(power, SystemClock.uptimeMillis());
                } catch (ReflectiveOperationException e) {
                    // The parked keep-alive does it too, within ten seconds.
                }
            }

            @Override
            public long nowMs() {
                return SystemClock.elapsedRealtime();
            }

            @Override
            public void pause(long ms) throws InterruptedException {
                Thread.sleep(ms);
            }
        };
    }

    /** At most every five minutes and six times a day: a card that keeps failing must not put the screen to sleep all day. */
    static final class Budget {
        static final long GAP_MS = 5 * 60_000L;
        static final long WINDOW_MS = 24 * 60 * 60_000L;
        static final int TRIES = 6;

        private int tries;
        private long firstMs;
        private long lastMs;

        synchronized boolean take(long nowMs) {
            if (tries > 0 && nowMs - firstMs >= WINDOW_MS) tries = 0;
            if (tries >= TRIES || tries > 0 && nowMs - lastMs < GAP_MS) return false;
            if (tries++ == 0) firstMs = nowMs;
            lastMs = nowMs;
            return true;
        }

        synchronized boolean isSpent(long nowMs) {
            return tries >= TRIES && nowMs - firstMs < WINDOW_MS;
        }
    }
}
