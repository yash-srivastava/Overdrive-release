package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.VehicleSettings;
import com.overdrive.app.byd.routing.VehicleCommandRouter.AcChargeCurrentLimitCommand;
import com.overdrive.app.byd.routing.VehicleCommandRouter.HudPowerCommand;
import com.overdrive.app.byd.routing.VehicleCommandRouter.VehicleCommand.MotionSafety;
import com.overdrive.app.byd.routing.VehicleCommandRouter.VehicleSettingCommand;

import org.junit.Test;

public class VehicleSettingControlsTest {

    private static VehicleControlCatalog.ControlAction send(String key, String payload) {
        return VehicleControlCatalog.get(key).toAction(null, payload, null);
    }

    @Test
    public void everySettingIsAControlWithItsOwnStateAndNoExtraSensor() {
        for (VehicleSettings.Setting s : VehicleSettings.all()) {
            assertEquals(s.stateKey(), VehicleControlCatalog.get(s.stateKey()).stateKey);
            assertFalse(TelemetryFieldCatalog.isDiscoverable(s.stateKey()));
            assertTrue(TelemetryFieldCatalog.isPublishable(s.stateKey()));
        }
    }

    @Test
    public void payloadsBecomeTheCarsOwnValues() {
        assertEquals(2, ((VehicleSettingCommand) send("setting_auto_wiper", "0").command).raw);
        assertEquals(0, ((VehicleSettingCommand) send("setting_fob_close_windows", "0").command).raw);
        assertEquals(4, ((VehicleSettingCommand) send("setting_handle_auto_fold", "10 min").command).raw);
        VehicleControlCatalog.ControlAction lights = send("setting_headlights_before_entry", "20");
        assertEquals(20, ((VehicleSettingCommand) lights.command).raw);
        assertEquals("20", lights.echoValue);
    }

    @Test
    public void payloadsTheCarWouldRefuseAreIgnored() {
        assertNull(send("setting_handle_auto_fold", "7 min"));
        assertNull(send("setting_tailgate_height", "5"));
        assertNull(send("setting_tailgate_height", "high"));
    }

    @Test
    public void theCurrentLimitUsesTheAppsOwnCommand() {
        assertEquals(4, ((AcChargeCurrentLimitCommand) send("setting_ac_charge_current", "16 A").command).state);
        assertNull(send("setting_ac_charge_current", "32 A"));
    }

    @Test
    public void drivingSettingsCannotBeChangedWhileMoving() {
        for (String key : new String[]{"high_beam", "comfort_parking", "cruise_assist", "speed_limit_tone"}) {
            assertEquals(key, MotionSafety.BLOCK_WHILE_MOVING, send("setting_" + key, "0").command.motionSafety());
        }
        assertEquals(MotionSafety.BLOCK_WHILE_MOVING, send("setting_lane_alert", "both").command.motionSafety());
        assertEquals(MotionSafety.UNRESTRICTED, send("setting_auto_wiper", "0").command.motionSafety());
    }

    @Test
    public void theHudKeepsItsDrivingGuard() {
        assertTrue(send("setting_hud", "0").command instanceof HudPowerCommand);
    }
}
