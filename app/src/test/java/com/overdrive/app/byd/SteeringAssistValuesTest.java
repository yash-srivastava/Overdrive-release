package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * #2556: steering-assist values follow the head unit, not the selected camera mode.
 */
public class SteeringAssistValuesTest {

    @Test
    public void diLink5HeadUnitsUseDiLink5ValuesInDefaultCameraMode() {
        assertTrue(SteeringAssistValues.usesDiLink5Values(
                "DI5_SEALION7", false, true, false));
        assertTrue(SteeringAssistValues.usesDiLink5Values(
                "D50F_LC for BYD AUTO", false, false, false));
        assertTrue(SteeringAssistValues.usesDiLink5Values(
                "BYD AUTO", false, true, false));
        // Already in DiLink 5 mode.
        assertTrue(SteeringAssistValues.usesDiLink5Values(
                "BYD AUTO", true, false, false));
    }

    @Test
    public void legacyAndDiLink100HeadUnitsKeepTheirOwnValues() {
        assertFalse(SteeringAssistValues.usesDiLink5Values(
                "BYD AUTO", false, false, false));
        assertFalse(SteeringAssistValues.usesDiLink5Values(
                "DiLink3.0", false, false, false));
        // DiLink 100 carries the camera library too, but not the DiLink 5 steering values.
        assertFalse(SteeringAssistValues.usesDiLink5Values(
                "BYD AUTO", false, true, true));
    }

    @Test
    public void sportWritesThreeOnDiLink5AndTwoOnLegacy() {
        assertEquals(2, SteeringAssistValues.writeValue(1, true));
        assertEquals(3, SteeringAssistValues.writeValue(2, true));
        assertEquals(-1, SteeringAssistValues.writeValue(0, true));

        assertEquals(1, SteeringAssistValues.writeValue(1, false));
        assertEquals(2, SteeringAssistValues.writeValue(2, false));
    }

    @Test
    public void readbackMapsBothFirmwareDomains() {
        assertEquals(0, SteeringAssistValues.readMode(1, true));
        assertEquals(0, SteeringAssistValues.readMode(2, true));
        assertEquals(1, SteeringAssistValues.readMode(3, true));
        assertEquals(-1, SteeringAssistValues.readMode(0, true));

        assertEquals(0, SteeringAssistValues.readMode(1, false));
        assertEquals(1, SteeringAssistValues.readMode(2, false));
        assertEquals(-1, SteeringAssistValues.readMode(3, false));
    }
}
