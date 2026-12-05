package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** The light device's pushes are taken with the values its getters' callers accept, and decoded the same way. */
public class LightPushDecodingTest {

    @Test
    public void theTurnFlashStateDecodesAsTheGetterDoes() {
        assertEquals(0, BydDataCollector.decodeTurnFlash(0));
        assertEquals(0, BydDataCollector.decodeTurnFlash(1));
        assertEquals(0x1, BydDataCollector.decodeTurnFlash(2));
        assertEquals(0x1, BydDataCollector.decodeTurnFlash(3));
        assertEquals(0x2, BydDataCollector.decodeTurnFlash(4));
        assertEquals(0x2, BydDataCollector.decodeTurnFlash(5));
        assertEquals(0x3, BydDataCollector.decodeTurnFlash(6));
        assertEquals(0x3, BydDataCollector.decodeTurnFlash(7));
        assertEquals(-1, BydDataCollector.decodeTurnFlash(-1));
        assertEquals(-1, BydDataCollector.decodeTurnFlash(65535));
        assertEquals(-1, BydDataCollector.decodeTurnFlash(65534));
    }

    @Test
    public void fogPushesAreTakenOnlyAsLampStates() {
        assertEquals(VehicleSignalHub.FRONT_FOG,
                BydDataCollector.lampSignalFor(BydFeatureIds.LIGHT_FRONT_FOG_STATE, 1));
        assertEquals(VehicleSignalHub.REAR_FOG,
                BydDataCollector.lampSignalFor(BydFeatureIds.LIGHT_REAR_FOG_STATE, 0));
        assertEquals(-1, BydDataCollector.lampSignalFor(BydFeatureIds.LIGHT_REAR_FOG_STATE, 2));
        assertEquals(-1, BydDataCollector.lampSignalFor(BydFeatureIds.LIGHT_FRONT_FOG_STATE, 65535));
    }

    @Test
    public void theDaytimeLampIsTakenOnlyAsItsOnOrOffValue() {
        int drl = BydFeatureIds.LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE;
        assertEquals(VehicleSignalHub.DRL, BydDataCollector.lampSignalFor(drl, 1));
        assertEquals(VehicleSignalHub.DRL, BydDataCollector.lampSignalFor(drl, 2));
        assertEquals(-1, BydDataCollector.lampSignalFor(drl, 0));
        assertEquals(-1, BydDataCollector.lampSignalFor(drl, 65535));
    }

    @Test
    public void idsThisFrameworkDoesNotNameTakeNoPush() {
        // The JVM's stub framework names none of the bus-dependent light ids: they stay unresolved.
        assertEquals(BydFeatureIds.UNRESOLVED_ID, BydFeatureIds.LIGHT_TURN_SIGNAL_FLASH_STATE);
        assertEquals(-1, BydDataCollector.lampSignalFor(123_456_789, 1));
    }
}
