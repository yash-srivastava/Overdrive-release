package com.overdrive.app.remoteaccess;

import org.junit.Test;
import static org.junit.Assert.*;

public class ProximityBlockedByTest {
    @Test public void firstApplicableReasonWins() {
        assertNull(ProximityBlockedBy.of(false, false, false, false));
        assertEquals("service_mode", ProximityBlockedBy.of(true, true, true, true));
        assertEquals("low_battery", ProximityBlockedBy.of(false, true, true, true));
        assertEquals("car_on_only", ProximityBlockedBy.of(false, false, true, true));
        assertEquals("di5_keep_alive_off", ProximityBlockedBy.of(false, false, false, true));
    }
}
