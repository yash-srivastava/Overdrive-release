package com.overdrive.app.server;

/** Test access to the package-private drive-side rule (#1844). */
public final class VehicleControlApiHandlerSeatSideAccess {
    private VehicleControlApiHandlerSeatSideAccess() {}

    public static boolean rhd(String raw) {
        return VehicleControlApiHandler.carSaysRightHandDrive(raw);
    }
}
