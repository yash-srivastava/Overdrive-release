package com.overdrive.app.remoteaccess;

/**
 * Power-reading rules for the parked phone-proximity evaluator.
 *
 * <p>A fresh confirmed OFF reading arms the evaluator. A confirmed ON reading
 * still revokes all proximity evidence. A brief unknown/unavailable reading
 * (#2099) must not revoke it: observations keep feeding the evaluator so the
 * next fresh confirmed OFF reading can revalidate and dispatch. No action is
 * attempted while the power reading is unknown, and the vehicle command guard
 * independently re-reads a fresh confirmed OFF value before dispatch.
 */
public final class ProximityPowerPolicy {

    /** Mirrors {@code BydVehicleData.UNAVAILABLE}: the read produced no usable power value. */
    public static final int UNKNOWN_POWER =
            com.overdrive.app.byd.BydVehicleData.UNAVAILABLE;

    /** Reported gaps last under a second; a longer one could hide a drive. */
    public static final long UNKNOWN_GAP_MS = 15_000;

    private ProximityPowerPolicy() {}

    /** Strict eligibility for an action: only a fresh confirmed OFF reading. */
    public static boolean vehicleEligible(int power, boolean vehicleOnOnly,
                                          boolean bluetoothKeepAlive) {
        return power == 0 && !vehicleOnOnly && bluetoothKeepAlive;
    }

    /**
     * Whether this reading may continue feeding proximity evidence.
     *
     * <p>An unknown reading pauses the decision instead of clearing it, as long
     * as the parked features are enabled and OFF was confirmed at most
     * {@link #UNKNOWN_GAP_MS} ago; onOnly and disabled Bluetooth keep
     * the previous revocation behaviour. A router-confirmed preconditioning
     * unlock keeps using its own allow-list.
     *
     * @param sinceConfirmedOffMs age of the last confirmed OFF reading, or -1 when
     *                            the last confirmed reading was ON or there was none
     */
    public static boolean tracksEvidence(int power, boolean vehicleOnOnly,
                                         boolean bluetoothKeepAlive,
                                         boolean preconditioningUnlock,
                                         long sinceConfirmedOffMs) {
        return vehicleEligible(power, vehicleOnOnly, bluetoothKeepAlive)
                || preconditioningUnlock
                || (power == UNKNOWN_POWER && !vehicleOnOnly && bluetoothKeepAlive
                    && sinceConfirmedOffMs >= 0 && sinceConfirmedOffMs <= UNKNOWN_GAP_MS);
    }

    /** Dispatch is never attempted from an unknown reading; wait for a fresh confirmed OFF one. */
    public static boolean permitsActionAttempt(int power) {
        return power != UNKNOWN_POWER;
    }
}
