package com.overdrive.app.byd;

import com.overdrive.app.byd.routing.VehicleCommandRouter;

/**
 * Start or stop V2L, routed like every other local vehicle write: SDK only, a start refused
 * unless the car is confirmed parked, and on DiLink 5 carried to the app process by the actuator
 * bridge.
 */
public final class V2lCommand extends VehicleCommandRouter.VehicleCommand {
    private static final long serialVersionUID = 1L;

    public final boolean start;

    public V2lCommand(boolean start) {
        this.start = start;
    }

    @Override
    public String name() { return start ? "v2l-start" : "v2l-stop"; }

    /** The charging device is only reachable through the vendor SDK. */
    @Override
    public VehicleCommandRouter.Capability sdkCapability() {
        return VehicleCommandRouter.Capability.REQUIRED;
    }

    @Override
    public VehicleCommandRouter.RoutePreference defaultPreference() {
        return VehicleCommandRouter.RoutePreference.SDK_ONLY;
    }

    /**
     * External power is only ever switched on while parked. A stop is never blocked, so a stale
     * gear or ACC reading cannot keep power on.
     */
    @Override
    public MotionSafety motionSafety() {
        return start ? MotionSafety.BLOCK_WHILE_MOVING : MotionSafety.UNRESTRICTED;
    }

    /** An unlisted guard key, so no setting can switch the parked check for a start off. */
    @Override
    public String motionSafetyGuardKey() { return V2lControlPolicy.GUARD_KEY; }

    @Override
    public boolean executeViaSdk(BydDataCollector collector) {
        return V2lControl.write(collector != null ? collector.getRuntimeContext() : null, start);
    }
}
