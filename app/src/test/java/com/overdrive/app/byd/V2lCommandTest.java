package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.byd.routing.VehicleCommandRouter.VehicleCommand.MotionSafety;

import org.junit.Test;

public class V2lCommandTest {

    @Test
    public void onlyAStartIsBlockedWhileMoving() {
        assertEquals(MotionSafety.BLOCK_WHILE_MOVING, new V2lCommand(true).motionSafety());
        assertEquals(MotionSafety.UNRESTRICTED, new V2lCommand(false).motionSafety());
    }

    @Test
    public void bothDirectionsKeepTheUnlistedGuardKey() {
        assertEquals(V2lControlPolicy.GUARD_KEY, new V2lCommand(true).motionSafetyGuardKey());
        assertEquals(V2lControlPolicy.GUARD_KEY, new V2lCommand(false).motionSafetyGuardKey());
    }
}
