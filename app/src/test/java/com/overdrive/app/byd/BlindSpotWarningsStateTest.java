package com.overdrive.app.byd;

import static com.overdrive.app.byd.BydDataCollector.BS_AGGREGATE_KNOWN_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_ANY_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT;
import static com.overdrive.app.byd.BydDataCollector.DOW_LEFT_BIT;
import static com.overdrive.app.byd.BydDataCollector.DOW_RIGHT_BIT;
import static com.overdrive.app.byd.BydDataCollector.FORWARD_COLLISION_BIT;
import static com.overdrive.app.byd.BydDataCollector.RCTA_LEFT_BIT;
import static com.overdrive.app.byd.BydDataCollector.RCTA_RIGHT_BIT;
import static com.overdrive.app.byd.BydDataCollector.blindSpotStateBits;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** The warnings read flags a BSD state that answered, so a quiet state can be told from one that read nothing. */
public class BlindSpotWarningsStateTest {
    @Test
    public void onlyAnAnsweredStateIsKnownAndOnlyTheOccupiedOneWarns() {
        assertEquals(BS_AGGREGATE_KNOWN_BIT, blindSpotStateBits(0));
        assertEquals(BS_AGGREGATE_KNOWN_BIT, blindSpotStateBits(1));
        assertEquals(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, blindSpotStateBits(2));
        for (int raw : new int[]{BydVehicleData.UNAVAILABLE, -1, 3, 255, 65534, 65535}) {
            assertEquals("raw " + raw, 0, blindSpotStateBits(raw));
        }
    }

    @Test
    public void theKnownBitIsNoWarningOfAnyFamily() {
        int warnings = BS_LEFT_BIT | BS_RIGHT_BIT | RCTA_LEFT_BIT | RCTA_RIGHT_BIT | DOW_LEFT_BIT | DOW_RIGHT_BIT
                | BS_ANY_BIT | FORWARD_COLLISION_BIT;
        assertEquals(0, BS_AGGREGATE_KNOWN_BIT & warnings);
    }
}
