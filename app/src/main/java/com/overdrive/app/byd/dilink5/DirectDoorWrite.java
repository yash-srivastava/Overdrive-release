package com.overdrive.app.byd.dilink5;

import android.os.IBinder;
import android.os.Parcel;

import com.overdrive.app.byd.RemoteKeyControl;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;

/**
 * Experimental, DiLink 5 only, off by default: lock / unlock as ONE {@code autoservice} write of
 * {@code BODYWORK_FOUR_DOOR_SET}, the command the BYD UI app sends. Daemon process (shell uid) only.
 * The caller keeps the driving and step-up gates and confirms by the car's own door readback.
 */
public final class DirectDoorWrite {
    private static final DaemonLogger logger = DaemonLogger.getInstance("DirectDoorWrite");

    /** {@code vehicle} section flag. */
    public static final String CONFIG_KEY = "directDoorWrite";

    static final int DEVICE = 1001;
    static final int FEATURE_FOUR_DOOR_SET = 1276141590;

    private DirectDoorWrite() {}

    /** The stored switch alone, whatever the platform. */
    public static boolean isSwitchedOn() {
        try {
            return UnifiedConfigManager.getVehicle().optBoolean(CONFIG_KEY, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isActive() {
        return DiLink5Platform.isSelected() && isSwitchedOn() && RemoteKeyControl.isEnabled();
    }

    /** This feature's own values, the opposite of the typed DiLink 5 SDK's (lock 1, unlock 2). */
    static int value(boolean lock) {
        return lock ? 2 : 1;
    }

    /** One write, no retry. True means the service took it, never that the doors moved. */
    public static boolean write(boolean lock) {
        String action = lock ? "lock" : "unlock";
        IBinder autoservice = NativeVehicleWriteService.resolveAutoservice();
        if (autoservice == null) {
            logger.warn(action + ": autoservice unavailable");
            return false;
        }
        Parcel request = Parcel.obtain();
        Parcel response = Parcel.obtain();
        try {
            request.writeInterfaceToken(autoservice.getInterfaceDescriptor());
            request.writeInt(DEVICE);
            request.writeInt(FEATURE_FOUR_DOOR_SET);
            request.writeInt(value(lock));
            boolean handled = autoservice.transact(
                    NativeVehicleWriteService.AUTOSERVICE_WRITE_TRANSACTION, request, response, 0);
            Integer status = handled && response.dataAvail() >= 4 ? response.readInt() : null;
            Integer second = status != null && response.dataAvail() >= 4 ? response.readInt() : null;
            logger.info(action + ": handled=" + handled + " status=" + status + " second=" + second);
            return status != null && status >= 0;
        } catch (Throwable failure) {
            logger.warn(action + ": " + failure.getClass().getSimpleName());
            return false;
        } finally {
            request.recycle();
            response.recycle();
        }
    }
}
