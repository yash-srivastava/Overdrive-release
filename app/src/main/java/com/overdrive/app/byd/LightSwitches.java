package com.overdrive.app.byd;

/**
 * The head unit's own light switches as BYD's light panel reads and sets them: the headlight switch
 * ({@link BydDataCollector#setHeadlightMode}), the rear fog lamp and the daytime lights. A switch is not its lamp: the
 * car may keep a lamp dark that is switched on. Pure: LightSwitchesTest.
 */
final class LightSwitches {
    /** The stalk's light ring reads this on a car without one: there the screen switches the lights. */
    private static final int NO_RING = 7;

    private LightSwitches() {}

    /** The rear fog switch's register: 1 on, 0 off, or UNAVAILABLE for no answer. */
    static int rearFog(int raw) {
        if (raw == 1) return 1;
        return raw == 0 || raw == 2 ? 0 : BydVehicleData.UNAVAILABLE;
    }

    /** What switches the rear fog lamp on or off. */
    static int rearFogCommand(boolean on) {
        return on ? 1 : 2;
    }

    /** Whether the screen switches this car's lights: 1 without a ring on the stalk, 0 with one, or UNAVAILABLE. */
    static int onScreen(int ring) {
        if (ring == NO_RING) return 1;
        return ring >= 1 && ring < NO_RING ? 0 : BydVehicleData.UNAVAILABLE;
    }
}
