package com.overdrive.app.remoteaccess;

/** The status reply's {@code blockedBy}: the one reason shown when proximity can never act. */
public final class ProximityBlockedBy {
    private ProximityBlockedBy() {}

    /** Null when nothing blocks. The low-battery latch also reads as on-only, so it is asked first. */
    public static String of(boolean serviceModePaused, boolean lowBatteryLatched, boolean vehicleOnOnly,
                            boolean di5WithoutKeepAlive) {
        if (serviceModePaused) return "service_mode";
        if (lowBatteryLatched) return "low_battery";
        if (vehicleOnOnly) return "car_on_only";
        // DiLink 5 without parked keep-alive: OverDrive shuts down when the car is switched off.
        return di5WithoutKeepAlive ? "di5_keep_alive_off" : null;
    }
}
