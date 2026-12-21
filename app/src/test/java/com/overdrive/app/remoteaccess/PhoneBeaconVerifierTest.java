package com.overdrive.app.remoteaccess;

import org.junit.Test;
import java.util.HashMap;
import java.util.Map;
import static org.junit.Assert.*;

public class PhoneBeaconVerifierTest {
    private static final int ID = 0x12345678, WINDOW = 0x01020304;
    private static final long T = WINDOW * 30L;
    private final byte[] payload = {1, 0x12, 0x34, 0x56, 0x78, 1, 2, 3, 4,
            17, 29, 28, 10, 24, -7, -28, -47};
    private final Map<Integer, byte[]> keys = new HashMap<>();
    private final Map<Integer, Integer> accepted = new HashMap<>();

    public PhoneBeaconVerifierTest() {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) i;
        keys.put(ID, key);
    }

    private Integer verify(long seconds) {
        return PhoneBeaconVerifier.verify(payload, seconds, keys, accepted);
    }

    @Test public void phoneVectorAndAdjacentWindows() {
        for (long seconds : new long[]{T - 30, T, T + 29, T + 59})
            assertEquals(Integer.valueOf(ID), verify(seconds));
    }

    @Test public void rejectsWrongTag() {
        payload[16] ^= 1;
        assertNull(verify(T));
    }

    @Test public void rejectsVersionAndLength() {
        payload[0] = 2;
        assertNull(verify(T));
        assertNull(PhoneBeaconVerifier.verify(new byte[16], T, keys, accepted));
    }

    @Test public void rejectsStaleAndFuture() {
        assertNull(verify(T + 60));
        assertNull(verify(T - 31));
    }

    @Test public void rejectsReplayAndOlderWindowsPerPhone() {
        accepted.put(ID + 1, WINDOW);
        assertNotNull(verify(T));
        accepted.put(ID, WINDOW);
        assertNull(verify(T));
        accepted.put(ID, WINDOW + 1);
        assertNull(verify(T));
    }

    @Test public void rejectsUnknownPhone() {
        keys.clear();
        assertNull(verify(T));
    }
}
