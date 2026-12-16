package com.overdrive.app.ui.diagnostics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class DiagnosticsAux12vHealthTest {

    @Test
    public void healthyStatusBatteryIsOnlineWithoutLowBanner() throws Exception {
        JSONObject battery = new JSONObject()
                .put("voltage", 12.6)
                .put("available", true)
                .put("isStale", false)
                .put("level", "NORMAL");
        DiagnosticsAux12vHealth.State state =
                DiagnosticsAux12vHealth.computeFromStatusBattery(battery);
        assertEquals(12.6, state.voltageVolts, 0.001);
        assertEquals(DiagnosticsAux12vHealth.DotKind.ONLINE, state.dotKind);
        assertFalse(state.showLowWarning);
    }

    @Test
    public void warningThresholdMatchesBatteryPowerData() throws Exception {
        JSONObject battery = new JSONObject()
                .put("voltage", 11.4)
                .put("available", true)
                .put("isStale", false)
                .put("level", "NORMAL");
        DiagnosticsAux12vHealth.State state =
                DiagnosticsAux12vHealth.computeFromStatusBattery(battery);
        assertEquals(DiagnosticsAux12vHealth.DotKind.WARNING, state.dotKind);
        assertTrue(state.showLowWarning);
    }

    @Test
    public void staleStatusBatteryShowsNeutralWithoutValue() throws Exception {
        JSONObject battery = new JSONObject()
                .put("voltage", JSONObject.NULL)
                .put("available", false)
                .put("isStale", true)
                .put("level", "UNKNOWN");
        DiagnosticsAux12vHealth.State state =
                DiagnosticsAux12vHealth.computeFromStatusBattery(battery);
        assertNull(state.voltageVolts);
        assertEquals(DiagnosticsAux12vHealth.DotKind.NEUTRAL, state.dotKind);
        assertFalse(state.showLowWarning);
    }

    @Test
    public void statusLowContradictedByHealthyVoltageIsNotWarning() throws Exception {
        JSONObject battery = new JSONObject()
                .put("voltage", 12.0)
                .put("available", true)
                .put("isStale", false)
                .put("level", "LOW");
        DiagnosticsAux12vHealth.State state =
                DiagnosticsAux12vHealth.computeFromStatusBattery(battery);
        assertEquals(DiagnosticsAux12vHealth.DotKind.ONLINE, state.dotKind);
        assertFalse(state.showLowWarning);
    }

    @Test
    public void criticalVoltageFromStatus() throws Exception {
        JSONObject battery = new JSONObject()
                .put("voltage", 10.4)
                .put("available", true)
                .put("isStale", false)
                .put("level", "LOW");
        DiagnosticsAux12vHealth.State state =
                DiagnosticsAux12vHealth.computeFromStatusBattery(battery);
        assertEquals(DiagnosticsAux12vHealth.DotKind.CRITICAL, state.dotKind);
        assertTrue(state.showLowWarning);
    }

    @Test
    public void nullBatteryBlockIsNeutral() {
        DiagnosticsAux12vHealth.State state =
                DiagnosticsAux12vHealth.computeFromStatusBattery(null);
        assertNull(state.voltageVolts);
        assertEquals(DiagnosticsAux12vHealth.DotKind.NEUTRAL, state.dotKind);
    }
}