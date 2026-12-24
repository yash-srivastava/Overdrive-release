package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Which endings mean the phone won't have the plain link, and so needs hands-free (#2661). */
public class ParkedPlainLinkTest {
    private static final int OUT_OF_RANGE = 0x08, CLOSED_BY_PHONE = 0x13, CLOSED_BY_CAR = 0x16,
            NO_ANSWER = 133, NO_CLIENT = 257;

    @Test public void anAttemptOnlyFailsAsRefusedWhenThePhoneIsThere() {
        assertFalse("absent phone", ParkedPlainLink.refused(false, false, NO_ANSWER, 0));
        assertTrue("answered, or already connected as hands-free", ParkedPlainLink.refused(false, true, NO_ANSWER, 0));
        assertTrue("no Bluetooth client to link with", ParkedPlainLink.refused(false, false, NO_CLIENT, 0));
    }

    @Test public void leavingIsNeverARefusal() {
        assertFalse(ParkedPlainLink.refused(true, true, OUT_OF_RANGE, 1_000));
        assertFalse(ParkedPlainLink.refused(true, true, OUT_OF_RANGE, 3_600_000));
    }

    @Test public void aLinkThePhoneOrTheCarEndsSoonIs() {
        assertTrue(ParkedPlainLink.refused(true, true, CLOSED_BY_PHONE, 60_000));
        assertTrue(ParkedPlainLink.refused(true, true, CLOSED_BY_CAR, 1_000));
        assertFalse("the phone's Bluetooth went off", ParkedPlainLink.refused(true, true, CLOSED_BY_PHONE, 3_600_000));
        assertFalse("the car's Bluetooth went off", ParkedPlainLink.refused(true, true, CLOSED_BY_CAR, 60_000));
    }
}
