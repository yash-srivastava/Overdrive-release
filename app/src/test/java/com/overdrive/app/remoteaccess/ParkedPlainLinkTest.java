package com.overdrive.app.remoteaccess;

import static com.overdrive.app.remoteaccess.ParkedPlainLink.MAX_REFUSALS;
import static com.overdrive.app.remoteaccess.ParkedPlainLink.refusals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Which endings mean this phone or car won't have the plain link, and so needs hands-free (#2661). */
public class ParkedPlainLinkTest {
    private static final int OUT_OF_RANGE = 0x08, CLOSED_BY_PHONE = 0x13, CLOSED_BY_CAR = 0x16,
            NO_ANSWER = 133, NO_CLIENT = 257;

    @Test public void aTryOnlyCountsWhenThePhoneIsThere() {
        assertEquals("absent phone", 0, refusals(false, false, NO_ANSWER, 0));
        assertEquals("answered, or already connected as hands-free", 1, refusals(false, true, NO_ANSWER, 0));
        assertEquals("no Bluetooth client to link with", 1, refusals(false, false, NO_CLIENT, 0));
    }

    @Test public void leavingNeverCounts() {
        assertEquals(0, refusals(true, true, OUT_OF_RANGE, 1_000));
        assertEquals(0, refusals(true, true, OUT_OF_RANGE, 3_600_000));
    }

    @Test public void aLinkThatIsClosedAtOnceSettlesIt() {
        assertEquals(MAX_REFUSALS, refusals(true, true, CLOSED_BY_PHONE, 1_000));
        assertEquals(MAX_REFUSALS, refusals(true, true, CLOSED_BY_CAR, 9_000));
        assertEquals("later, it is only linked again", 0, refusals(true, true, CLOSED_BY_PHONE, 60_000));
        assertEquals("the car's Bluetooth went off", 0, refusals(true, true, CLOSED_BY_CAR, 60_000));
    }
}
