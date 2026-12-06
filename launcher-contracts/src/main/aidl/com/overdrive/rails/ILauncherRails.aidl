package com.overdrive.rails;

import com.overdrive.rails.IRailsCallback;
import com.overdrive.rails.VehicleCommand;
import com.overdrive.rails.VehicleSnapshot;

/**
 * Core's rails, hosted by the shell-UID camera daemon. Every call first checks that the calling UID's package is
 * signed with the main app's certificate. A refused call does nothing and returns RailsContract.STATUS_REFUSED, or
 * null for snapshot().
 */
interface ILauncherRails {
    /** RailsContract.VERSION of this core. */
    int version();

    /**
     * Attaches callback with RailsContract.FLAG_* flags, or refreshes an attached one. A full snapshot follows on the
     * callback. Returns a RailsContract.STATUS_* code.
     */
    int attach(IRailsCallback callback, int clientVersion, int flags);

    /** Detaches callback. Commands it started still run; their results are dropped. */
    oneway void detach(IRailsCallback callback);

    /** Starts or stops the traffic stream for an attached callback. */
    oneway void setTrafficEnabled(IRailsCallback callback, boolean enabled);

    /**
     * Starts command for an attached callback. A RailsContract.STATUS_OK return means its results (REQUESTED, then
     * CONFIRMED or REVERTED) follow on callback.onCommandResult.
     */
    int command(IRailsCallback callback, in VehicleCommand command);

    /** The latest full snapshot, or null when refused. For one-off reads; attach for a feed. */
    VehicleSnapshot snapshot();

    /**
     * The binder of the named extension (RailsContract.VERSION 2): a feature-owned interface such as the bar or the
     * panes, which checks every caller itself. Null when this core lacks it or the call is refused. A core older than
     * version 2 answers null too, since it does not know the call.
     */
    IBinder extension(String name);
}
