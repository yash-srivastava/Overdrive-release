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
