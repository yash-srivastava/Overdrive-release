package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.byd.routing.VehicleCommandRouter.VehicleCommand.MotionSafety;

import org.junit.Test;

public class RemoteButtonsTest {
    private static final String[] KEYS = {"lock_car", "find_car", "flash_lights", "sentry_on"};

    private static VehicleCommandRouter.VehicleCommand press(String key) {
        return VehicleControlCatalog.get(key).toAction(null, "PRESS", null).command;
    }

    @Test
    public void eachButtonSendsItsOwnCommand() {
        assertTrue(press("lock_car") instanceof VehicleCommandRouter.LockCommand);
        assertTrue(press("find_car") instanceof VehicleCommandRouter.FindCarCommand);
        assertTrue(press("flash_lights") instanceof VehicleCommandRouter.FlashLightsCommand);
        assertTrue(press("sentry_on") instanceof VehicleCommandRouter.SentryOnCommand);
    }

    @Test
    public void onlyAPressCounts() {
        for (String key : KEYS) {
            for (String payload : new String[]{"", "OFF", "0", "UNLOCK", "toggle"}) {
                assertNull(key + " " + payload, VehicleControlCatalog.get(key).toAction(null, payload, null));
            }
        }
    }

    @Test
    public void noControlOffersToUnlock() {
        for (VehicleControlCatalog.ControlEntity ent : VehicleControlCatalog.all()) {
            assertFalse(ent.key, "lock".equals(ent.platform));
        }
    }

    @Test
    public void lockHornAndLightsAreBlockedWhileMoving() {
        for (String key : new String[]{"lock_car", "find_car", "flash_lights"}) {
            assertEquals(key, MotionSafety.BLOCK_WHILE_MOVING, press(key).motionSafety());
        }
    }
}
