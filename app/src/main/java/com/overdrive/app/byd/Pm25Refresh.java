package com.overdrive.app.byd;

/**
 * When the collector reads the car's PM2.5 sensor, and what a reading publishes. Pure, so it runs
 * in a plain JVM test.
 *
 * <p>The periodic poll used to read PM2.5 only while an automation rule referenced it. Without a
 * rule the value read at daemon start or the ACC-on edge was carried forward all drive, so the
 * launcher's status strip, the widgets, the web page and MQTT showed an old reading as current.
 */
final class Pm25Refresh {
    /**
     * How often the screens get a fresh reading when no rule asks for one every poll: one SDK
     * getter, so the cost is negligible; PM2.5 changes over tens of seconds, not seconds.
     */
    static final long DISPLAY_MS = 15_000L;

    private Pm25Refresh() {}

    /**
     * Whether this poll reads PM2.5: every poll while a rule needs it, otherwise the first poll and
     * then at least every {@link #DISPLAY_MS}. A clock that went backwards reads again.
     */
    static boolean due(boolean referenced, long now, long lastAt) {
        if (referenced || lastAt == 0L) return true;
        long age = now - lastAt;
        return age < 0 || age >= DISPLAY_MS;
    }

    /** A sensor slot as published: the reading (0 is real), or UNAVAILABLE for the HAL's sentinel. */
    static int slot(int raw) {
        return raw >= 0 ? raw : BydVehicleData.UNAVAILABLE;
    }
}
