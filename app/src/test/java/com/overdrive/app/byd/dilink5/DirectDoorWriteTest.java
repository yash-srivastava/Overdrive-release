package com.overdrive.app.byd.dilink5;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class DirectDoorWriteTest {
    /** Lock 2 / unlock 1 here; the typed DiLink 5 SDK uses the opposite. A swap would unlock on Lock. */
    @Test public void sendsTheFourDoorTupleWithItsOwnPolarity() {
        assertEquals(1001, DirectDoorWrite.DEVICE);
        assertEquals(0x4C106016, DirectDoorWrite.FEATURE_FOUR_DOOR_SET);
        assertEquals(2, DirectDoorWrite.value(true));
        assertEquals(1, DirectDoorWrite.value(false));
    }

    /** The manual native profile must not gain a door write through this feature. */
    @Test public void doorTupleStaysOutOfTheNativeActionRegistry() {
        assertNull(NativeVehicleAction.fromTuple(1001, DirectDoorWrite.FEATURE_FOUR_DOOR_SET, 1));
        assertNull(NativeVehicleAction.fromTuple(1001, DirectDoorWrite.FEATURE_FOUR_DOOR_SET, 2));
    }
}
