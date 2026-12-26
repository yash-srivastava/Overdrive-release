package com.overdrive.app.remoteaccess;

import static com.overdrive.app.remoteaccess.ParkedPlainLink.MAX_REFUSALS;
import static com.overdrive.app.remoteaccess.ParkedPlainLink.refusals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.remoteaccess.ParkedPlainLink.Phone;
import com.overdrive.app.remoteaccess.ParkedPlainLink.Way;

import org.junit.Test;

/** Which way a parked car tries on a phone, and when a phone counts as having refused it (#2661). */
public class ParkedPlainLinkTest {
    @Test public void aTryOnlyCountsWhenThePhoneIsHere() {
        assertEquals("absent phone", 0, refusals(false, false, 0, false));
        assertEquals("still connected after it, or already connected as hands-free", 1,
                refusals(false, true, 0, false));
        assertEquals("also one that has held before", 1, refusals(false, true, 0, true));
    }

    @Test public void leavingNeverCounts() {
        assertEquals(0, refusals(true, false, 1_000, false));
        assertEquals(0, refusals(true, false, 3_600_000, false));
    }

    @Test public void aLinkThatIsClosedAtOnceSettlesIt() {
        assertEquals(MAX_REFUSALS, refusals(true, true, 1_000, false));
        assertEquals(MAX_REFUSALS, refusals(true, true, 9_000, false));
        assertEquals("later, it is only linked again", 0, refusals(true, true, 60_000, false));
        assertEquals("a phone that has held it may be busy with a file", 1, refusals(true, true, 1_000, true));
    }

    @Test public void aPhoneThatRefusesFileSharingIsTriedWithGattAndThenGetsHandsFree() {
        Phone phone = new Phone();
        refuse(phone, Way.FILES);
        assertTrue(phone.refusedAny());
        refuse(phone, Way.GATT);
        assertNull("hands-free for the rest of the park", phone.way());
        phone.forgetRefusals();
        assertEquals("the next park starts over", Way.FILES, phone.way());
        assertFalse(phone.refusedAny());
    }

    @Test public void onlyRefusalsInARowCount() {
        Phone phone = new Phone();
        for (int i = 0; i < 20; i++) phone.ended(Way.FILES, i % MAX_REFUSALS == MAX_REFUSALS - 1 ? 0 : 1);
        assertEquals(Way.FILES, phone.way());
        phone.ended(Way.FILES, MAX_REFUSALS);
        assertEquals("a link that is closed at once", Way.GATT, phone.way());
    }

    @Test public void aPhoneThatListsNoFileSharingIsTriedWithGattFirst() {
        Phone phone = new Phone();
        phone.listsFiles = false; // an iPhone, or a list that was cut short
        refuse(phone, Way.GATT);
        refuse(phone, Way.FILES);
        assertNull(phone.way());
    }

    @Test public void theWayThatHeldThePhoneBeforeGoesFirstUntilThePhoneRefusesIt() {
        Phone phone = new Phone();
        phone.known = Way.GATT;
        refuse(phone, Way.GATT);
        assertNull("no longer counted on", phone.known);
        refuse(phone, Way.FILES);
        assertNull(phone.way());
    }

    private static void refuse(Phone phone, Way way) {
        for (int i = 0; i < MAX_REFUSALS; i++) {
            assertEquals(way, phone.way());
            phone.ended(way, 1);
        }
    }
}
