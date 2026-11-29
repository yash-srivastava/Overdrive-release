package com.overdrive.app.monitor;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Keeps missing/invalid RSSI separate from a real weak Wi-Fi signal. */
public class WifiSignalPercentTest {

    @Test
    public void unavailableRssiIsReportedAsUnknown() {
        assertEquals(-1, NetworkMonitor.signalPercentForRssi(-127));
        assertEquals(-1, NetworkMonitor.signalPercentForRssi(0));
    }

    @Test
    public void validRssiKeepsExistingPercentageMapping() {
        assertEquals(0, NetworkMonitor.signalPercentForRssi(-90));
        assertEquals(50, NetworkMonitor.signalPercentForRssi(-60));
        assertEquals(100, NetworkMonitor.signalPercentForRssi(-30));
        assertEquals(100, NetworkMonitor.signalPercentForRssi(-1));
    }
}
