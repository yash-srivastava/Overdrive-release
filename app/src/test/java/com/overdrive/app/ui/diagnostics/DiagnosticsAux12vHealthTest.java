package com.overdrive.app.ui.diagnostics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.monitor.BatteryMonitor;

import org.junit.Test;

public class DiagnosticsAux12vHealthTest {

    @Test
    public void healthyVoltageIsOnlineWithoutLowBanner() {
        long now = 200_000L;
        long observed = now - 5_000L;
        DiagnosticsAux12vHealth.State state = DiagnosticsAux12vHealth.compute(
                12.6, observed, BydVehicleData.UNAVAILABLE, now);
        assertEquals(12.6, state.voltageVolts, 0.001);
        assertEquals(DiagnosticsAux12vHealth.DotKind.ONLINE, state.dotKind);
        assertFalse(state.showLowWarning);
    }

    @Test
    public void warningThresholdMatchesBatteryPowerData() {
        long now = 300_000L;
        long observed = now - 1_000L;
        DiagnosticsAux12vHealth.State state = DiagnosticsAux12vHealth.compute(
                11.4, observed, BydVehicleData.UNAVAILABLE, now);
        assertEquals(DiagnosticsAux12vHealth.DotKind.WARNING, state.dotKind);
        assertTrue(state.showLowWarning);
    }

    @Test
    public void staleVoltageShowsNeutralWithoutValue() {
        long observed = 100_000L;
        long now = observed + BatteryMonitor.BATTERY_VOLTAGE_STALE_MS + 1L;
        DiagnosticsAux12vHealth.State state = DiagnosticsAux12vHealth.compute(
                12.6, observed, BydVehicleData.UNAVAILABLE, now);
        assertNull(state.voltageVolts);
        assertEquals(DiagnosticsAux12vHealth.DotKind.NEUTRAL, state.dotKind);
        assertFalse(state.showLowWarning);
    }

    @Test
    public void bodyworkLowContradictedByHealthyVoltageIsNotWarning() {
        long now = 400_000L;
        long observed = now - 2_000L;
        DiagnosticsAux12vHealth.State state = DiagnosticsAux12vHealth.compute(
                12.0, observed, 0, now);
        assertEquals(DiagnosticsAux12vHealth.DotKind.ONLINE, state.dotKind);
        assertFalse(state.showLowWarning);
    }

    @Test
    public void bodyworkLowWithoutVoltageStillWarns() {
        long now = 500_000L;
        DiagnosticsAux12vHealth.State state = DiagnosticsAux12vHealth.compute(
                Double.NaN, 0L, 0, now);
        assertNull(state.voltageVolts);
        assertEquals(DiagnosticsAux12vHealth.DotKind.WARNING, state.dotKind);
        assertTrue(state.showLowWarning);
    }

    @Test
    public void computeAcceptsVehicleSnapshot() {
        long observed = 600_000L;
        BydVehicleData data = new BydVehicleData.Builder()
                .voltage12v(10.4, observed)
                .battery12vLevel(BydVehicleData.UNAVAILABLE)
                .build();
        DiagnosticsAux12vHealth.State state =
                DiagnosticsAux12vHealth.compute(data, observed + 10_000L);
        assertEquals(DiagnosticsAux12vHealth.DotKind.CRITICAL, state.dotKind);
        assertTrue(state.showLowWarning);
    }
}