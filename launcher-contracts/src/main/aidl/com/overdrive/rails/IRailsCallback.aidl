package com.overdrive.rails;

import com.overdrive.rails.CommandResult;
import com.overdrive.rails.TrafficFrame;
import com.overdrive.rails.VehicleSnapshot;

/** Core to an attached client, one way. Calls arrive in the order core made them. */
oneway interface IRailsCallback {
    /**
     * The groups in snapshot.changed, which changed since the previous call. The first call after attach carries every
     * group. changed == 0 is a heartbeat: the feed is alive and nothing changed.
     */
    void onSnapshot(in VehicleSnapshot snapshot);

    /** The radar's objects and lanes, while traffic is enabled. Each frame is complete. */
    void onTraffic(in TrafficFrame frame);

    /** A command's progress: REQUESTED, then CONFIRMED or REVERTED. */
    void onCommandResult(in CommandResult result);

    /** Core's extensions changed (one registered or went away): ask ILauncherRails.extension again. Version 2. */
    void onExtensionsChanged();
}
