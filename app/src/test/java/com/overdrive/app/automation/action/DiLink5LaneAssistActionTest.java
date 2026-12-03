package com.overdrive.app.automation.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.byd.routing.VehicleCommandRouter.Outcome;
import com.overdrive.app.byd.routing.VehicleCommandRouter.VehicleCommand;
import com.overdrive.app.byd.routing.VehicleCommandRouter.VehicleCommand.MotionSafety;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.mqtt.VehicleControlCatalog;

import org.junit.Test;

import java.lang.reflect.Field;

public class DiLink5LaneAssistActionTest {
    @Test
    public void savedDiLink5ActionsKeepExplicitOffAndRejectUnverifiedModes() throws Exception {
        Field processMode = DiLink5Platform.class.getDeclaredField("processMode");
        processMode.setAccessible(true);
        Object previous = processMode.get(null);
        try {
            processMode.set(null, "dilink5");
            Actions actions = new Actions();
            VehicleCommandRouter router = VehicleCommandRouter.getInstance();
            VehicleCommandRouter.AdasLaneAssistCommand lane =
                    (VehicleCommandRouter.AdasLaneAssistCommand) command(actions, "lane_assist", "0");
            VehicleCommandRouter.AdasEmergencyLaneKeepCommand emergency =
                    (VehicleCommandRouter.AdasEmergencyLaneKeepCommand) command(actions, "adas_elka", "off");
            assertEquals(0, lane.mode);
            assertFalse(emergency.enabled);
            for (VehicleCommand off : new VehicleCommand[] {lane, emergency}) {
                assertTrue(off.hasSdkPath());
                assertFalse(off.hasCloudPath());
                assertEquals(MotionSafety.BLOCK_WHILE_MOVING, off.motionSafety());
                assertEquals(DrivingSafetyGuard.GUARD_DILINK5_LANE_ASSIST, off.motionSafetyGuardKey());
            }
            for (String mode : new String[] {"1", "2", "3"}) {
                VehicleCommand unsupported = command(actions, "lane_assist", mode);
                assertEquals(Outcome.NOT_SUPPORTED, router.execute(unsupported).outcome);
            }
            VehicleCommand emergencyOn = command(actions, "adas_elka", "on");
            assertEquals(Outcome.NOT_SUPPORTED, router.execute(emergencyOn).outcome);
            assertEquals(Outcome.NOT_SUPPORTED, router.executeSdkOnly(emergencyOn).outcome);
            assertNull(VehicleControlCatalog.get("lane_assist").toAction(null, "toggle", null));
            assertNull(VehicleControlCatalog.get("adas_elka").toAction(null, "toggle", null));

            processMode.set(null, "default");
            assertTrue(command(actions, "lane_assist", "3").hasSdkPath());
            assertTrue(command(actions, "adas_elka", "on").hasSdkPath());
            assertEquals(MotionSafety.UNRESTRICTED, lane.motionSafety());
            assertEquals(MotionSafety.UNRESTRICTED, emergency.motionSafety());
        } finally {
            processMode.set(null, previous);
        }
    }

    private static VehicleCommand command(Actions actions, String id, String savedPayload) {
        VehicleControlAction action = (VehicleControlAction) actions.getAction(id);
        VehicleControlCatalog.ControlEntity entity = VehicleControlCatalog.get(action.getLabel().getId());
        return entity.toAction(null, action.controlPayload(savedPayload, entity), null).command;
    }
}
