package com.overdrive.app.remoteaccess;

/** The status reply's {@code blockedBy}: the one reason shown when proximity can never act. */
public final class ProximityBlockedBy {
    private ProximityBlockedBy() {}

    /** Null when nothing blocks. The low-battery latch also reads as on-only, so it is asked first. */
    public static String of(boolean serviceModePaused, boolean lowBatteryLatched, boolean vehicleOnOnly) {
        if (serviceModePaused) return "service_mode";
        if (lowBatteryLatched) return "low_battery";
        return vehicleOnOnly ? "car_on_only" : null;
    }
}
