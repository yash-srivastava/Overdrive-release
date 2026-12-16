package com.overdrive.app.surveillance;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** #2039: which head units get the CPU engine default and the capture-clock / even-cadence gates. */
public class RecordingEngineHeadUnitTest {

    private static final String D50F_MODEL = "D50F_LC for BYD AUTO";

    @Test
    public void diLink3MatchesInEveryCameraMode() {
        assertTrue(RecordingEngine.isLegacyCpuReaderHeadUnit("DiLink3.0", "DiLink3.0", "BYD", "default"));
        assertTrue(RecordingEngine.isLegacyCpuReaderHeadUnit("DiLink3.0_eu", "qssi", null, null));
        assertTrue(RecordingEngine.isLegacyCpuReaderHeadUnit("byd_generic", "DiLink3", "BYD", "camera2"));
        // Unchanged from before #2039: the DiLink 3 rule ignores the camera mode.
        assertTrue(RecordingEngine.isLegacyCpuReaderHeadUnit("DiLink3.0", "DiLink3.0", "BYD", "dilink4"));
        assertTrue(RecordingEngine.isLegacyCpuReaderHeadUnit("DiLink3.0", "DiLink3.0", "BYD", "surfacetexture"));
    }

    @Test
    public void d50fTrinketOnTheLegacyReaderModeMatches() {
        assertTrue(RecordingEngine.isLegacyCpuReaderHeadUnit("trinket", "trinket", D50F_MODEL, "default"));
        assertTrue(RecordingEngine.isLegacyCpuReaderHeadUnit("qssi", "trinket", "D50F_LC", "default"));
        assertTrue(RecordingEngine.isLegacyCpuReaderHeadUnit(null, " Trinket ", " d50f_lc ", " Default "));
    }

    @Test
    public void d50fOnAnyOtherCameraModeKeepsTheGpuDefault() {
        for (String mode : new String[] {"dilink5", "dilink4", "camera2", "surfacetexture", "", null}) {
            assertFalse(mode, RecordingEngine.isLegacyCpuReaderHeadUnit("trinket", "trinket", D50F_MODEL, mode));
        }
    }

    @Test
    public void d50fNeedsBothTheModelAndTheTrinketBoard() {
        assertFalse(RecordingEngine.isLegacyCpuReaderHeadUnit("msmnile", "msmnile", D50F_MODEL, "default"));
        assertFalse(RecordingEngine.isLegacyCpuReaderHeadUnit("trinket", null, D50F_MODEL, "default"));
        assertFalse(RecordingEngine.isLegacyCpuReaderHeadUnit("trinket", "trinket", "DI5_SEALION7", "default"));
        assertFalse(RecordingEngine.isLegacyCpuReaderHeadUnit("trinket", "trinket", "SD50F", "default"));
        assertFalse(RecordingEngine.isLegacyCpuReaderHeadUnit("trinket", "trinket", null, "default"));
        assertFalse(RecordingEngine.isD50fTrinketHeadUnit("", "trinket"));
        assertTrue(RecordingEngine.isD50fTrinketHeadUnit(D50F_MODEL, "trinket"));
    }

    @Test
    public void otherHeadUnitsDoNotMatch() {
        assertFalse(RecordingEngine.isLegacyCpuReaderHeadUnit("DiLink4.0", "DiLink4.0", "BYD", "default"));
        assertFalse(RecordingEngine.isLegacyCpuReaderHeadUnit("DiLink5.0", "msmnile", "DI5_SEALION7", "dilink5"));
        assertFalse(RecordingEngine.isLegacyCpuReaderHeadUnit("DiLink30", "DiLink30", "BYD", "default"));
        assertFalse(RecordingEngine.isLegacyCpuReaderHeadUnit("BYD100F", "trinket", "BYD100F", "default"));
        assertFalse(RecordingEngine.isLegacyCpuReaderHeadUnit(null, null, null, null));
    }

    @Test
    public void legacyReaderModeIsDefaultOnly() {
        assertTrue(RecordingEngine.isLegacyReaderMode("default"));
        assertTrue(RecordingEngine.isLegacyReaderMode(" DEFAULT "));
        assertFalse(RecordingEngine.isLegacyReaderMode("camera2"));
        assertFalse(RecordingEngine.isLegacyReaderMode(null));
    }

    @Test
    public void configuredEngineStillOverridesTheDefault() {
        assertTrue(RecordingEngine.prefersCpu("", true));
        assertFalse(RecordingEngine.prefersCpu("gpu", true));
        assertTrue(RecordingEngine.prefersCpu("CPU", false));
        assertFalse(RecordingEngine.prefersCpu("bogus", false));
    }

    @Test
    public void d50fDefaultsToCpuOnlyWithoutAWindshieldView() {
        // #2039 follow-up: the windshield view keeps a D50F on the GPU engine by default.
        assertTrue(RecordingEngine.defaultIsCpu("byd_trinket", "trinket", true, false));
        assertFalse(RecordingEngine.defaultIsCpu("byd_trinket", "trinket", true, true));
        assertFalse(RecordingEngine.defaultIsCpu("byd_trinket", "trinket", false, false));
        // DiLink 3 keeps the CPU default with or without the windshield.
        assertTrue(RecordingEngine.defaultIsCpu("DiLink3.0", "DiLink3.0", true, true));
        assertTrue(RecordingEngine.defaultIsCpu("DiLink3.0", "DiLink3.0", true, false));
    }
}
