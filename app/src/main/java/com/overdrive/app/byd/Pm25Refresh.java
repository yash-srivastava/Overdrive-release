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

    /**
     * BYD's range for a PM2.5 reading, inside or outside, in µg/m³ ({@code PM2P5_VALUE_MIN} and
     * {@code PM2P5_VALUE_MAX} of {@code BYDAutoPM2p5Device}). Anything else is not a reading: the
     * HAL's negative error codes, and the 65535 a DiLink 3/4 getter answers for a signal the car
     * doesn't have ({@code DEVICE_THE_FEATURE_LINK_ERROR}; its seat getters answer the same).
     */
    static final int VALUE_MIN = 0;
    static final int VALUE_MAX = 3000;

    /**
     * How long a dual-channel probe the car didn't answer (asleep, or a firmware without it) stands before the next
     * read asks again. A definite answer stands until the next init.
     */
    static final long CHANNEL_REPROBE_MS = 5L * 60_000L;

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

    /**
     * A sensor slot as published: a reading within {@link #VALUE_MIN}..{@link #VALUE_MAX} (0 is
     * real), or UNAVAILABLE for anything else. A 65535 used to pass as 65535 µg/m³: the strip,
     * Clear's header, the widgets, the web page and the automations showed it as very bad air.
     */
    static int slot(int raw) {
        return raw >= VALUE_MIN && raw <= VALUE_MAX ? raw : BydVehicleData.UNAVAILABLE;
    }

    /**
     * Whether this read asks the PM2.5 device's dual-channel config again: not yet asked this init ({@code unprobed}),
     * or the last ask got no definite answer ({@code definite} false) at least {@link #CHANNEL_REPROBE_MS} ago (a clock
     * that went backwards asks again).
     */
    static boolean probeChannel(boolean unprobed, boolean definite, long now, long askedAt) {
        if (unprobed) return true;
        if (definite) return false;
        long age = now - askedAt;
        return age < 0 || age >= CHANNEL_REPROBE_MS;
    }

    /**
     * The outside slot as published: none on a car that says it measures the cabin only (its PM2.5
     * device's dual-channel config is 0), whatever that slot answers; otherwise as {@link #slot}.
     */
    static int outside(int raw, boolean cabinOnly) {
        return cabinOnly ? BydVehicleData.UNAVAILABLE : slot(raw);
    }

    /**
     * The BYD cloud's cabin PM2.5 ({@code pm}) as a fallback reading: the same range as the car's
     * own, and 0 only while the cloud has the car online (an offline car's 0 is the cloud's blank).
     * The cloud's outside field ({@code pm25StateOutCar}) is a state, not µg/m³, so it is no reading.
     */
    static int cloudInside(int value, boolean online) {
        if (value == 0) return online ? 0 : BydVehicleData.UNAVAILABLE;
        return slot(value);
    }
}
