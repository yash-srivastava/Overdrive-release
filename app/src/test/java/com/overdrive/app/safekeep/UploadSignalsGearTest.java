package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.monitor.GearMonitor;

import org.junit.Test;

/** SafeKeep reads the gear the same way as the launcher summary, so P while on counts as parked. */
public class UploadSignalsGearTest {

    @Test
    public void runningMonitorWinsOverCollector() {
        assertEquals(GearMonitor.GEAR_P, UploadSignals.resolveGear(true, GearMonitor.GEAR_P, 0));
        assertEquals(GearMonitor.GEAR_P,
                UploadSignals.resolveGear(true, GearMonitor.GEAR_P, BydVehicleData.UNAVAILABLE));
        assertEquals(GearMonitor.GEAR_D, UploadSignals.resolveGear(true, GearMonitor.GEAR_D, GearMonitor.GEAR_P));
    }

    @Test
    public void fallsBackToCollectorWhenMonitorIsStoppedOrInvalid() {
        assertEquals(GearMonitor.GEAR_P, UploadSignals.resolveGear(false, GearMonitor.GEAR_D, GearMonitor.GEAR_P));
        assertEquals(GearMonitor.GEAR_R,
                UploadSignals.resolveGear(true, BydVehicleData.UNAVAILABLE, GearMonitor.GEAR_R));
        assertEquals(GearMonitor.GEAR_N, UploadSignals.resolveGear(true, 0, GearMonitor.GEAR_N));
        assertEquals(0, UploadSignals.resolveGear(false, BydVehicleData.UNAVAILABLE, 0));
    }
}
