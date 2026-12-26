package com.overdrive.app.byd;

import java.util.Locale;

/**
 * Steering-assist value mapping for the two BYD firmware families.
 *
 * <p>DiLink 3 steering assist is 1 = comfort, 2 = sport. DiLink 5 head units use
 * 2 = comfort, 3 = sport (raw 1/2 read as comfort, 3/4 as sport). The DiLink 5
 * values belong to the head unit, not to the camera mode: a Sealion 7 or D50F
 * left on the default camera mode still uses the DiLink 5 values. Sending the
 * legacy value 2 for sport there selects comfort again, so sport appears to do
 * nothing.
 */
final class SteeringAssistValues {

    private SteeringAssistValues() {}

    /**
     * Whether this car uses the DiLink 5 steering-assist values.
     *
     * @param model            {@code Build.MODEL}
     * @param diLink5Selected  the DiLink 5 mode is active
     * @param di5CameraLibrary {@code /system/lib64/libais_test_util.so} is present
     * @param byd100f          DiLink 100 head unit, which carries the camera library too
     */
    static boolean usesDiLink5Values(
            String model, boolean diLink5Selected, boolean di5CameraLibrary, boolean byd100f) {
        if (diLink5Selected) return true;
        if (byd100f) return false;
        String normalized = model == null ? "" : model.trim().toUpperCase(Locale.ROOT);
        if (normalized.startsWith("D50F") || normalized.startsWith("DI5_")) return true;
        return di5CameraLibrary;
    }

    /** App mode (1 = comfort, 2 = sport) to the raw value the head unit expects, or -1. */
    static int writeValue(int appMode, boolean diLink5Values) {
        if (!diLink5Values) return appMode;
        if (appMode == 1) return 2;
        if (appMode == 2) return 3;
        return -1;
    }

    /** Raw {@code getSteerAssis} reading to app mode (0 = comfort, 1 = sport), or -1. */
    static int readMode(int raw, boolean diLink5Values) {
        if (diLink5Values) {
            if (raw == 1 || raw == 2) return 0;
            if (raw == 3 || raw == 4) return 1;
            return -1;
        }
        if (raw == 1) return 0;
        if (raw == 2) return 1;
        return -1;
    }
}
