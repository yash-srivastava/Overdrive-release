package com.overdrive.app.network;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.network.ParkedWifiRejoin.Saved;
import com.overdrive.app.network.ParkedWifiRejoin.Seen;
import com.overdrive.app.network.ParkedWifiRejoin.State;

import java.util.List;

import org.junit.Test;

public class ParkedWifiRejoinTest {
    private static final long MIN = 60_000L;

    // ── When to check ───────────────────────────────────────────────────

    @Test
    public void checksAtOnceOnANewPark() {
        assertTrue(ParkedWifiRejoin.checkDue(0L, -1L));
    }

    @Test
    public void checksEveryMinuteForTheFirstFifteenMinutes() {
        assertFalse(ParkedWifiRejoin.checkDue(5 * MIN, 59_000L));
        assertTrue(ParkedWifiRejoin.checkDue(5 * MIN, MIN));
        assertTrue(ParkedWifiRejoin.checkDue(14 * MIN, MIN));
    }

    @Test
    public void slowsToEveryFiveMinutesAfterThat() {
        assertFalse(ParkedWifiRejoin.checkDue(15 * MIN, MIN));
        assertFalse(ParkedWifiRejoin.checkDue(3 * 60 * MIN, 4 * MIN));
        assertTrue(ParkedWifiRejoin.checkDue(3 * 60 * MIN, 5 * MIN));
    }

    @Test
    public void scansOnlyWhenTheRadioIsOnAndUnconnected() {
        assertTrue(ParkedWifiRejoin.shouldScan(State.DISCONNECTED));
        assertFalse(ParkedWifiRejoin.shouldScan(State.CONNECTED));
        assertFalse(ParkedWifiRejoin.shouldScan(State.OFF));
        assertFalse(ParkedWifiRejoin.shouldScan(State.UNKNOWN));
    }

    // ── cmd wifi status ─────────────────────────────────────────────────

    @Test
    public void readsTheRadioState() {
        assertEquals(State.DISCONNECTED, ParkedWifiRejoin.parseState(
                "Wifi is enabled\nWifi scanning is only available when wifi is enabled\nWifi is not connected\n"));
        assertEquals(State.CONNECTED, ParkedWifiRejoin.parseState(
                "Wifi is enabled\nWifi scanning is always available\nWifi is connected to \"Home\"\nWifiInfo: SSID: Home\n"));
        assertEquals(State.OFF, ParkedWifiRejoin.parseState(
                "Wifi is disabled\nWifi scanning is only available when wifi is enabled\n"));
        assertEquals(State.UNKNOWN, ParkedWifiRejoin.parseState("cmd: Can't find service: wifi"));
        assertEquals(State.UNKNOWN, ParkedWifiRejoin.parseState(null));
    }

    // ── Saved networks and scan results ─────────────────────────────────

    @Test
    public void readsSavedNetworksIncludingNamesWithSpaces() {
        List<Saved> saved = ParkedWifiRejoin.parseSaved(
                "Network Id      SSID                         Security type\n"
                        + "0            Home Net                         wpa2\n"
                        + "3            Cafe                             open\n"
                        + "4            Work                             null\n");

        assertEquals(3, saved.size());
        assertEquals(0, saved.get(0).networkId);
        assertEquals("Home Net", saved.get(0).ssid);
        assertEquals("wpa2", saved.get(0).security);
        assertEquals("open", saved.get(1).security);
        assertEquals("null", saved.get(2).security);
        assertTrue(ParkedWifiRejoin.parseSaved("No networks").isEmpty());
    }

    @Test
    public void readsScanResultsInEachRssiLayoutAndSkipsHiddenNetworks() {
        List<Seen> seen = ParkedWifiRejoin.parseScan(
                "    BSSID              Frequency      RSSI           Age(sec)     SSID                                 Flags\n"
                        + "  aa:bb:cc:dd:ee:01       2437    -71(0:-72/1:-73)     12.345    Home Net                          [WPA2-PSK-CCMP][ESS]\n"
                        + "  aa:bb:cc:dd:ee:02       5180    -58(0:-59)            3.100    Home Net                          [WPA2-PSK-CCMP][ESS]\n"
                        + "  aa:bb:cc:dd:ee:03       2412          -80               ___?___    Neighbour                         [ESS]\n"
                        + "  aa:bb:cc:dd:ee:04       2462          -66                 1.000                                      [WPA2-PSK-CCMP][ESS]\n");

        assertEquals(3, seen.size());
        assertEquals("Home Net", seen.get(0).ssid);
        assertEquals(2437, seen.get(0).frequency);
        assertEquals(-71, seen.get(0).rssi);
        assertEquals(12.345, seen.get(0).ageSeconds, 0.0001);
        assertEquals(-58, seen.get(1).rssi);
        assertEquals("Neighbour", seen.get(2).ssid);
        assertEquals(-1, seen.get(2).ageSeconds, 0.0001);
        assertTrue(ParkedWifiRejoin.parseScan("No scan results").isEmpty());
    }

    @Test
    public void reportsTheStrongestSightingOfEachSavedNetwork() {
        List<Saved> saved = ParkedWifiRejoin.parseSaved(
                "0            Home Net                         wpa2\n"
                        + "1            Bach                             wpa2\n");
        List<Seen> seen = ParkedWifiRejoin.parseScan(
                "  aa:bb:cc:dd:ee:01       2437          -71                12.000    Home Net                          [ESS]\n"
                        + "  aa:bb:cc:dd:ee:02       5180          -58                 3.000    Home Net                          [ESS]\n"
                        + "  aa:bb:cc:dd:ee:03       2412          -80                 1.000    Neighbour                         [ESS]\n");

        List<Seen> inRange = ParkedWifiRejoin.savedInRange(saved, seen);

        assertEquals(1, inRange.size());
        assertEquals("Home Net", inRange.get(0).ssid);
        assertEquals(-58, inRange.get(0).rssi);
        assertEquals(5180, inRange.get(0).frequency);
    }
}
