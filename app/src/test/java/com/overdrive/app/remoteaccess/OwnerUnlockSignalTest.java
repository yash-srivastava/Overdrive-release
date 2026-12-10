package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.After;
import org.junit.Test;

/** #1860: owner unlock frames from the Seal D50F field log (DiLink 3/4 14-byte layout). */
public class OwnerUnlockSignalTest {
    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    @After public void reset() { OwnerUnlockSignal.reset(); }

    @Test public void keyButtonAndDoorHandleFramesAreOwnerUnlocks() {
        assertEquals(OwnerUnlockSignal.KEY_BUTTON, OwnerUnlockSignal.kindOf(hex("0000018000000102040000000000")));
        assertEquals(OwnerUnlockSignal.DOOR_HANDLE, OwnerUnlockSignal.kindOf(hex("0000018000002002440000000000")));
    }

    @Test public void presenceAndOtherFramesAreNot() {
        assertNull(OwnerUnlockSignal.kindOf(hex("0000018000000008040000000000"))); // key_detected
        assertNull(OwnerUnlockSignal.kindOf(hex("0000018000000004040000000000"))); // key_away
        assertNull(OwnerUnlockSignal.kindOf(hex("0000018000004002040000000000"))); // seen while unlocked
        assertNull(OwnerUnlockSignal.kindOf(hex("0000018000000202040000000000")));
        assertNull(OwnerUnlockSignal.kindOf(hex("0000018000000800040000000000")));
        assertNull(OwnerUnlockSignal.kindOf(hex("000001800000010204000000000000000000"))); // 18-byte layout
        assertNull(OwnerUnlockSignal.kindOf(hex("0000018100000102040000000000"))); // other CAN id
        assertNull(OwnerUnlockSignal.kindOf(null));
    }

    @Test public void onlyFramesAtOrAfterTheDispatchCount() {
        OwnerUnlockSignal.note(OwnerUnlockSignal.DOOR_HANDLE, 1_000L);
        assertNull(OwnerUnlockSignal.since(1_001L));
        assertEquals(OwnerUnlockSignal.DOOR_HANDLE, OwnerUnlockSignal.since(1_000L));
        assertNull(OwnerUnlockSignal.since(Long.MAX_VALUE));
    }

    @Test public void outcomeTextsHaveMessageCodes() throws Exception {
        org.json.JSONObject a = RemoteAccessMessageCodes.annotate(new org.json.JSONObject(), "message",
                OwnerUnlockSignal.outcomeText(OwnerUnlockSignal.KEY_BUTTON));
        assertEquals("unlocked_by_key_button", a.getString("messageKey"));
        org.json.JSONObject b = RemoteAccessMessageCodes.annotate(new org.json.JSONObject(), "message",
                OwnerUnlockSignal.outcomeText(OwnerUnlockSignal.DOOR_HANDLE));
        assertEquals("unlocked_by_door_handle", b.getString("messageKey"));
    }
}
