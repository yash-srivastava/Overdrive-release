package com.overdrive.app.monitor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class WifiStateProbeTest {
    @Test public void tokens() {
        assertEquals("wifi=connected", WifiStateProbe.token(true, null));
        assertEquals("wifi=connected", WifiStateProbe.token(true, Boolean.FALSE));
        assertEquals("wifi=on_not_connected", WifiStateProbe.token(false, Boolean.TRUE));
        assertEquals("wifi=off", WifiStateProbe.token(false, Boolean.FALSE));
        assertEquals("wifi=unknown", WifiStateProbe.token(false, null));
    }

    @Test public void settingsValues() {
        assertEquals(Boolean.TRUE, WifiStateProbe.parseWifiOn("1\n"));
        assertEquals(Boolean.TRUE, WifiStateProbe.parseWifiOn("2"));
        assertEquals(Boolean.FALSE, WifiStateProbe.parseWifiOn(" 0 "));
        assertNull(WifiStateProbe.parseWifiOn("null"));
        assertNull(WifiStateProbe.parseWifiOn(null));
    }
}
