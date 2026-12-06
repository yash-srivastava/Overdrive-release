package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class V2lControlPolicyTest {

    @Test
    public void diLink5GunStateFourIsTheV2lAdapter() {
        assertEquals(V2lControlPolicy.GUN_STATE_V2L,
                V2lControlPolicy.legacyGunState(4, true, true));
        assertEquals(V2lControlPolicy.GUN_STATE_V2L,
                V2lControlPolicy.legacyGunState(5, false, true));
        assertEquals(4, V2lControlPolicy.legacyGunState(4, false, true));
    }

    @Test
    public void diLink5ZeroCountsOnlyWhenTheAdapterWasBound() {
        assertEquals(1, V2lControlPolicy.legacyGunState(0, true, true));
        assertEquals(V2lControlPolicy.UNKNOWN, V2lControlPolicy.legacyGunState(0, true, false));
        assertEquals(V2lControlPolicy.UNKNOWN, V2lControlPolicy.legacyGunState(null, true, true));
        assertEquals(V2lControlPolicy.UNKNOWN, V2lControlPolicy.legacyGunState(9, true, true));
    }

    @Test
    public void anActiveReadingWinsOverAZero() {
        assertEquals(V2lControlPolicy.RUNNING, V2lControlPolicy.state(0, 2, null, true));
        assertEquals(V2lControlPolicy.STOPPING, V2lControlPolicy.state(null, null, 3, false));
        assertEquals(V2lControlPolicy.OFF, V2lControlPolicy.state(0, null, null, true));
    }

    @Test
    public void anUntrustedZeroIsUnknownNotOff() {
        assertEquals(V2lControlPolicy.UNKNOWN, V2lControlPolicy.state(0, 0, null, false));
        assertEquals(V2lControlPolicy.UNKNOWN, V2lControlPolicy.state(null, null, null, true));
        assertEquals("unknown", V2lControlPolicy.stateName(V2lControlPolicy.UNKNOWN));
        assertEquals("running", V2lControlPolicy.stateName(V2lControlPolicy.RUNNING));
    }

    @Test
    public void remainingTimePrefersTheDischargeTimer() {
        assertEquals(Integer.valueOf(300), V2lControlPolicy.remainingMinutes(18_000_000L, 1, 5));
        assertEquals(Integer.valueOf(65), V2lControlPolicy.remainingMinutes(0, 1, 5));
        assertNull(V2lControlPolicy.remainingMinutes(null, 0, 0));
        assertNull(V2lControlPolicy.remainingMinutes(-1, 1, 75));
    }

    @Test
    public void onlyAStartOrStopActionParses() throws Exception {
        assertTrue(V2lControlPolicy.parseStart(new JSONObject("{\"action\":\"start\"}")));
        assertFalse(V2lControlPolicy.parseStart(new JSONObject("{\"action\":\"stop\"}")));
        assertNull(V2lControlPolicy.parseStart(new JSONObject("{\"action\":\"on\"}")));
        assertNull(V2lControlPolicy.parseStart(
                new JSONObject("{\"action\":\"start\",\"value\":1}")));
        assertNull(V2lControlPolicy.parseStart(null));
    }

    @Test
    public void aStartNeedsParkAndTheAdapter() {
        assertEquals(V2lControlPolicy.REFUSED_NOT_PARKED,
                V2lControlPolicy.refusal(true, "moving", V2lControlPolicy.GUN_STATE_V2L));
        assertEquals(V2lControlPolicy.REFUSED_NO_ADAPTER,
                V2lControlPolicy.refusal(true, null, 1));
        assertNull(V2lControlPolicy.refusal(true, null, V2lControlPolicy.GUN_STATE_V2L));
    }

    @Test
    public void aStopAlwaysGoesEvenWithAStaleMovementReading() {
        assertNull(V2lControlPolicy.refusal(false, "moving", V2lControlPolicy.UNKNOWN));
        assertNull(V2lControlPolicy.refusal(false, "gear_unknown", 1));
        assertNull(V2lControlPolicy.refusal(false, null, V2lControlPolicy.UNKNOWN));
    }

    @Test
    public void onlyANamedIdWithARealStateCountsAsV2l() {
        assertTrue(V2lControlPolicy.supported(2737, 0));
        assertTrue(V2lControlPolicy.supported(2737, 2));
        assertFalse(V2lControlPolicy.supported(null, 0));
        assertFalse(V2lControlPolicy.supported(2737, null));
        assertFalse(V2lControlPolicy.supported(2737, -1));
        assertFalse(V2lControlPolicy.supported(2737, -999999999));
        assertFalse(V2lControlPolicy.supported(2737, 4));
    }
}
