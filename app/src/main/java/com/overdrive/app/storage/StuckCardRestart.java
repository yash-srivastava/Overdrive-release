package com.overdrive.app.storage;

import com.overdrive.app.surveillance.RecordingEngine;

import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;

/**
 * Optional, off by default: a stuck SD card that {@link SdReaderPowerCycle} can't bring back needs a head unit restart.
 * This decides when that may happen by itself: ten minutes after the car was switched off, at most once a day.
 */
final class StuckCardRestart {
    static final long OFF_BEFORE_MS = 10 * 60_000L;
    static final long TEST_EVERY_MS = 60 * 60_000L;
    static final long AGAIN_AFTER_MS = 24 * 60 * 60_000L;

    private long offSinceMs = -1;
    private long testedMs = -1;

    /** Seen only on Android 10 DiLink 3 so far; newer head units can keep a dark screen after a restart while parked. */
    static boolean supported(String product, String device, int sdk) {
        return sdk <= 29 && RecordingEngine.isDiLink3HeadUnit(product, device);
    }

    /** Asked at every tick. An unknown switch position counts as on. */
    boolean offLongEnough(boolean carOff, long nowMs) {
        if (!carOff) {
            offSinceMs = testedMs = -1;
            return false;
        }
        if (offSinceMs < 0) offSinceMs = nowMs;
        return nowMs - offSinceMs >= OFF_BEFORE_MS;
    }

    /** A card can stop answering while nothing uses it, so it gets a small write test once an hour. */
    boolean testDue(long nowMs) {
        if (testedMs >= 0 && nowMs - testedMs < TEST_EVERY_MS) return false;
        testedMs = nowMs;
        return true;
    }

    /** The clock may be wrong after a restart, so a day counts in both directions. */
    static boolean dayPassed(long lastMs, long nowMs) {
        return Math.abs(nowMs - lastMs) >= AGAIN_AFTER_MS;
    }

    /**
     * Notes the time, tells the driver, waits for that to get out, and restarts. True when it did.
     *
     * @param may  what has to hold right now; asked again at the end, because the driver may be back by then
     * @param note saves the time; a restart that isn't remembered could repeat, so without it nothing happens
     */
    static boolean run(BooleanSupplier may, long lastMs, long nowMs, LongPredicate note, Runnable tell,
                       long noticeMs, Runnable restart) throws InterruptedException {
        if (!dayPassed(lastMs, nowMs) || !may.getAsBoolean() || !note.test(nowMs)) return false;
        tell.run();
        Thread.sleep(noticeMs);
        if (!may.getAsBoolean()) {
            note.test(lastMs);
            return false;
        }
        restart.run();
        return true;
    }
}
