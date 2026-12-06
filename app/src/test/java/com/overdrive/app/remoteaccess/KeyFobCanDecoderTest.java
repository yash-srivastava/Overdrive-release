package com.overdrive.app.remoteaccess;

import org.junit.Test;
import static org.junit.Assert.*;

public class KeyFobCanDecoderTest {
    private byte[] frame(int mask) {
        byte[] bytes = new byte[14];
        bytes[2] = 1;
        bytes[3] = (byte) 0x80;
        bytes[7] = (byte) mask;
        return bytes;
    }

    @Test public void verifiedMaskIsPayloadByteOneAfterSixByteHeader() {
        assertEquals(8, KeyFobCanDecoder.decodeMask(frame(0x89)));
        assertEquals(4, KeyFobCanDecoder.decodeMask(frame(0x47)));
        assertEquals(0, KeyFobCanDecoder.decodeMask(frame(0x03)));
        assertEquals(12, KeyFobCanDecoder.decodeMask(frame(0xff)));
    }

    @Test public void diLink100MaskFollowsTheMcuTimeCount() {
        // Recorded on a DiLink 100: 0x180, channel 0, time count 0x150337c2, payload 00 08 00...
        byte[] near = {0, 0, 1, (byte) 0x80, 0, 0, 0x15, 0x03, 0x37, (byte) 0xc2, 0, 0x08, 0, 0, 0, 0, 0, 0};
        assertEquals(8, KeyFobCanDecoder.decodeTimeCountedMask(near));
        byte[] away = near.clone();
        away[11] = 0x04;
        away[7] = (byte) 0xff;
        assertEquals(4, KeyFobCanDecoder.decodeTimeCountedMask(away));
        byte[] unlockButton = near.clone();
        unlockButton[10] = 0x01;
        unlockButton[11] = 0;
        assertEquals(0, KeyFobCanDecoder.decodeTimeCountedMask(unlockButton));
        byte[] channelTwo = near.clone();
        channelTwo[5] = 2;
        assertEquals(-2, KeyFobCanDecoder.decodeTimeCountedMask(channelTwo));
        assertEquals(-1, KeyFobCanDecoder.decodeTimeCountedMask(java.util.Arrays.copyOf(near, 14)));
    }

    @Test public void d50fExperimentDecodesOnlyTheTwoKnownExactLayouts() {
        // #1860: 14 bytes = DiLink 3/4 (mask byte 7), 18 bytes = BYD100F (mask byte 11).
        assertEquals(8, KeyFobCanDecoder.decodeExactLayout(frame(0x89)));
        assertEquals("dilink34_14", KeyFobCanDecoder.layout(frame(8)));
        byte[] near = {0, 0, 1, (byte) 0x80, 0, 0, 0x15, 0x03, 0x37, (byte) 0xc2, 0, 0x08, 0, 0, 0, 0, 0, 0};
        assertEquals(8, KeyFobCanDecoder.decodeExactLayout(near));
        assertEquals("byd100f_18", KeyFobCanDecoder.layout(near));
        byte[] away = near.clone();
        away[11] = 0x04;
        away[7] = (byte) 0x08; // the 14-byte mask position cannot leak into an 18-byte frame
        assertEquals(4, KeyFobCanDecoder.decodeExactLayout(away));
        // Any other length of a CAN 384 frame is unknown (-1), never presence or absence evidence.
        for (int length : new int[]{6, 13, 15, 16, 17, 19, 22, 64})
            assertEquals("length " + length, -1,
                    KeyFobCanDecoder.decodeExactLayout(java.util.Arrays.copyOf(near, length)));
        assertEquals("unknown_17", KeyFobCanDecoder.layout(java.util.Arrays.copyOf(near, 17)));
        assertEquals(-1, KeyFobCanDecoder.decodeExactLayout(null));
        byte[] channelTwo = near.clone();
        channelTwo[5] = 2;
        assertEquals(-2, KeyFobCanDecoder.decodeExactLayout(channelTwo));
        assertEquals("unrelated", KeyFobCanDecoder.layout(channelTwo));
        // The BYD100F and DiLink 3/4 decoders keep their lenient minimum-length rule.
        assertEquals(8, KeyFobCanDecoder.decodeTimeCountedMask(java.util.Arrays.copyOf(near, 20)));
        assertEquals(8, KeyFobCanDecoder.decodeMask(java.util.Arrays.copyOf(frame(8), 18)));
    }

    @Test public void rejectsNullTruncatedAndWrongDescriptor() {
        assertEquals(-1, KeyFobCanDecoder.decodeMask(null));
        assertEquals(-1, KeyFobCanDecoder.decodeMask(new byte[5]));
        assertEquals(-1, KeyFobCanDecoder.decodeMask(java.util.Arrays.copyOf(frame(8), 13)));
        byte[] wrong = frame(8);
        wrong[3] = (byte) 0x81;
        assertEquals(-2, KeyFobCanDecoder.decodeMask(wrong));
        wrong = frame(8);
        wrong[4] = 1;
        assertEquals(-2, KeyFobCanDecoder.decodeMask(wrong));
        wrong = frame(8);
        wrong[5] = 1;
        assertEquals(-2, KeyFobCanDecoder.decodeMask(wrong));
    }
}
