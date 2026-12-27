package com.overdrive.app.byd;

import static com.overdrive.app.byd.BydVehicleData.UNAVAILABLE;

/**
 * The rear A/C of a DiLink 3/4 car that has one (the M6, #2174, #2750): its fan on or off, the fan's level, and the lock
 * that keeps the passengers' own panel from changing it.
 *
 * <p>BYD's climate service answers for every car, one without a rear A/C too (off, level 0), so what the car has comes
 * from BYD's settings provider, which its climate screen shows its Rear tab by. The service keeps the power as the state
 * of its OFF key: 1 is off, 0 is on, -1 while the car is off. The SDK's getter and the value written are 1 for on.
 */
final class RearAc {
    /** BYD's settings provider: 0 on a car without a rear A/C. */
    static final String KEY_ONLINE = "rear_ac_online";
    /** BYD's settings provider: 1 for a rear fan of four levels, else it has seven. */
    static final String KEY_FAN_TYPE = "rear_ac_max_wind_level";
    /** A provider that gave no answer is asked again after this long. */
    static final long ASK_AGAIN_MS = 60_000L;

    /** The car as this class reaches it. Every reading is {@link BydVehicleData#UNAVAILABLE} without an answer. */
    interface Car {
        /** A value of BYD's settings provider. */
        int setting(String key);

        /** One of BYDAutoAcDevice's rear getters (refused to most installs). */
        int sdk(String getter);

        /** One of IAirConditioningService's rear getters. */
        int service(String getter);

        /** Writes a climate feature; true when the car took it. */
        boolean write(int featureId, int value);

        /** A monotonic clock, ms. */
        long now();
    }

    private final Car car;
    private volatile Boolean fitted;
    private volatile int fanTop;
    private volatile long askedAt = Long.MIN_VALUE;

    RearAc(Car car) {
        this.car = car;
    }

    /** Whether the car has a rear A/C; null while BYD's provider gives no answer. An answer is kept. */
    Boolean fitted() {
        Boolean known = fitted;
        if (known != null) return known;
        long now = car.now();
        if (askedAt != Long.MIN_VALUE && now - askedAt < ASK_AGAIN_MS) return null;
        askedAt = now;
        int online = car.setting(KEY_ONLINE);
        if (online == UNAVAILABLE) return null;
        known = online != 0;
        fitted = known;
        return known;
    }

    /** The rear fan's top level: 4 or 7; 4, which every rear fan has, while the provider gives no answer. */
    int fanTop() {
        int top = fanTop;
        if (top != 0) return top;
        int type = car.setting(KEY_FAN_TYPE);
        if (type == UNAVAILABLE) return 4;
        top = type == 1 ? 4 : 7;
        fanTop = top;
        return top;
    }

    /** 1 on, 0 off. */
    int power() {
        int on = car.sdk("getRearAcStartState");
        if (on == 0 || on == 1) return on;
        int offKey = car.service("getRearAcPowerButtonState");
        return offKey == 0 ? 1 : offKey == 1 ? 0 : UNAVAILABLE;
    }

    /** The fan's level: 0 while it is off, else 1..{@link #fanTop}. */
    int fan() {
        int on = power();
        if (on != 1) return on;
        int level = car.sdk("getRearAcWindLevel");
        if (level < 0 || level > fanTop()) level = car.service("getRearAcWindLevelButtonValue");
        return level >= 0 && level <= fanTop() ? level : UNAVAILABLE;
    }

    /** 1 while the passengers' panel is locked, else 0. */
    int lock() {
        int on = car.sdk("getRearAcLockState");
        if (on != 0 && on != 1) on = car.service("getRearAcLockButtonState");
        return on == 0 || on == 1 ? on : UNAVAILABLE;
    }

    /** True when the car took it, or stands so already (then nothing is written). */
    boolean setPower(boolean on) {
        int want = on ? 1 : 0;
        return power() == want || car.write(BydFeatureIds.AC_REAR_POWER_STATE_SET, want);
    }

    /** As {@link #setPower}: {@code level} 1..{@link #fanTop}. */
    boolean setFan(int level) {
        if (level < 1 || level > fanTop()) return false;
        return fan() == level || car.write(BydFeatureIds.AC_REAR_WIND_LEVEL_SET, level);
    }

    /** As {@link #setPower}. */
    boolean setLock(boolean locked) {
        int want = locked ? 1 : 0;
        return lock() == want || car.write(BydFeatureIds.AC_REAR_LOCK_STATE_SET, want);
    }
}
