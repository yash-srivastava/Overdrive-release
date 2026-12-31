package com.overdrive.app.surveillance;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class SafeLocationManagerTest {

    private static final double LAT = 14.6;
    private static final double LNG = 121.0;
    // ~111 m north of the centre: inside both Home (150 m) and City (5,000 m).
    private static final double INSIDE_BOTH_LAT = LAT + 0.001;

    private static SafeLocation zone(String name, int radiusM, boolean enabled) {
        SafeLocation zone = new SafeLocation(name, LAT, LNG, radiusM);
        zone.setEnabled(enabled);
        return zone;
    }

    @Test public void smallestEnabledZoneWinsOverEarlierCityZone() {
        SafeLocation city = zone("City", 5000, true);
        SafeLocation home = zone("Home", 150, true);
        List<SafeLocation> zones = Arrays.asList(city, home);
        assertSame(home, SafeLocationManager.smallestMatchingZone(
                zones, INSIDE_BOTH_LAT, LNG, null, true));
        // Outside Home but inside City, City still matches.
        assertSame(city, SafeLocationManager.smallestMatchingZone(
                zones, LAT + 0.01, LNG, null, true));
    }

    @Test public void enabledAndDisabledMatchesArePickedSeparately() {
        SafeLocation city = zone("City", 5000, true);
        SafeLocation home = zone("Home", 150, false);
        List<SafeLocation> zones = Arrays.asList(city, home);
        // Enabled City beats disabled Home for suppression; Home is the
        // smallest disabled match for identity fallback.
        assertSame(city, SafeLocationManager.smallestMatchingZone(
                zones, INSIDE_BOTH_LAT, LNG, null, true));
        assertSame(home, SafeLocationManager.smallestMatchingZone(
                zones, INSIDE_BOTH_LAT, LNG, null, false));
    }

    @Test public void exitHysteresisKeepsCurrentSmallZone() {
        SafeLocation city = zone("City", 5000, true);
        SafeLocation home = zone("Home", 150, true);
        List<SafeLocation> zones = Arrays.asList(city, home);
        // ~160 m out: beyond Home's radius, within radius + hysteresis.
        double annulusLat = LAT + 0.00144;
        assertSame(home, SafeLocationManager.smallestMatchingZone(
                zones, annulusLat, LNG, "Home", true));
        // Without being the current zone, entry uses the exact radius.
        assertSame(city, SafeLocationManager.smallestMatchingZone(
                zones, annulusLat, LNG, null, true));
    }

    @Test public void noMatchOutsideEveryZone() {
        List<SafeLocation> zones = Arrays.asList(zone("Home", 150, true));
        assertNull(SafeLocationManager.smallestMatchingZone(
                zones, LAT + 0.01, LNG, null, true));
        assertNull(SafeLocationManager.smallestMatchingZone(
                zones, LAT + 0.01, LNG, null, false));
    }
}
