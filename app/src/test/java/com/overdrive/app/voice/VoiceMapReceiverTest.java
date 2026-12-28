package com.overdrive.app.voice;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VoiceMapReceiverTest {

    @Test
    public void validPointAcceptsARealCoordinate() {
        assertTrue(VoiceMapReceiver.validPoint(13.7563, 100.5018));
        assertTrue(VoiceMapReceiver.validPoint(18.7883, 98.9853));
        assertTrue(VoiceMapReceiver.validPoint(0.0, 1.0));
    }

    @Test
    public void validPointRejectsNonFiniteOutAndZero() {
        assertFalse(VoiceMapReceiver.validPoint(Double.NaN, 99.0));
        assertFalse(VoiceMapReceiver.validPoint(91.0, 99.0));
        assertFalse(VoiceMapReceiver.validPoint(9.0, 181.0));
        assertFalse(VoiceMapReceiver.validPoint(0.0, 0.0));
    }
}
