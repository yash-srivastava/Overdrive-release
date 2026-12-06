package com.overdrive.app.remoteaccess;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.routing.DrivingSafetyGuard;

/**
 * Proximity unlock while the climate is running on a parked car.
 *
 * <p>Remote preconditioning turns the car on, which normally revokes every
 * proximity action. When the AC is on and the car is parked, a trusted phone
 * arriving may still unlock the car. This is unlock-only: nothing here ever
 * authorises a lock, and every live read fails closed (unknown AC or movement
 * state denies the exception).
 *
 * <p>Parked means {@link DrivingSafetyGuard#isMovementBlocked()} is false:
 * gear P and speed at most 2 km/h, with unknown gear or speed counting as
 * blocked. AC state is {@link BydDataCollector#readAcPowerNow()}, where 1
 * means on and anything else means off or unknown.
 */
public final class AcParkedProximity {

    private AcParkedProximity() {}

    /** Pure predicate, unit-testable without vehicle reads. */
    public static boolean allowsUnlock(int power, boolean acOn, boolean movementBlocked) {
        return power > 0 && acOn && !movementBlocked;
    }

    /** Live version: {@code power} is the caller's own power read. */
    public static boolean allowsUnlock(int power) {
        try {
            return allowsUnlock(power, isAcOn(), isMovementBlocked());
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** Live version for collectors that do not read power themselves. */
    public static boolean isAcOnAndParked() {
        try {
            return isAcOn() && !isMovementBlocked();
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static boolean isAcOn() {
        try {
            return BydDataCollector.getInstance().readAcPowerNow() == 1;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static boolean isMovementBlocked() {
        try {
            return DrivingSafetyGuard.isMovementBlocked();
        } catch (Throwable unavailable) {
            return true;
        }
    }
}
