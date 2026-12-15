package com.overdrive.app.voice;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotSame;

public class VoiceEngineRecentWindowTest {
    @Test
    public void returnsOnlyRequestedPartOfUnwrappedHistory() {
        short[] ring = {10, 11, 12, 13, 99, 99};
        assertArrayEquals(new short[]{11, 12}, VoiceEngine.recentBetween(ring, 4, false, 4, 1, 3));
        assertArrayEquals(new short[]{10, 11}, VoiceEngine.recentBetween(ring, 4, false, 4, -2, 2));
    }

    @Test
    public void clipsOverwrittenHistoryAndCopiesAcrossWrap() {
        short[] ring = {50, 60, 20, 30, 40};
        long end = (1L << 33) + 2;
        assertArrayEquals(new short[]{20, 30, 40, 50},
                VoiceEngine.recentBetween(ring, 2, true, end, end - 20, end - 1));
        assertArrayEquals(new short[]{30, 40},
                VoiceEngine.recentBetween(ring, 2, true, end, end - 4, end - 2));
    }

    @Test
    public void zeroExtendsPastTurnEndWithoutReadingStaleSamples() {
        short[] ring = {50, 60, 20, 30, 40};
        assertArrayEquals(new short[]{40, 50, 60, 0, 0},
                VoiceEngine.recentBetween(ring, 2, true, 7, 4, 9));
        assertArrayEquals(new short[]{0, 0}, VoiceEngine.recentBetween(ring, 2, true, 7, 7, 9));
        assertArrayEquals(new short[]{0, 0}, VoiceEngine.recentBetween(ring, 0, false, 0, 0, 2));
    }

    @Test
    public void emptyAndOwnedResultsNeverAliasTheRing() {
        short[] ring = {7, 8, 9};
        assertArrayEquals(new short[0], VoiceEngine.recentBetween(ring, 0, false, 0, -2, 0));
        assertArrayEquals(new short[0], VoiceEngine.recentBetween(ring, 0, true, 6, 1, 2));
        assertArrayEquals(new short[0], VoiceEngine.recentBetween(ring, 0, true, 6, 5, 4));

        short[] whole = VoiceEngine.recentBetween(ring, 0, true, 6, 3, 6);
        short[] next = VoiceEngine.recentBetween(ring, 0, true, 6, 3, 6);
        assertNotSame(ring, whole);
        assertNotSame(whole, next);
        ring[0] = 100;
        whole[1] = 200;
        assertArrayEquals(new short[]{7, 8, 9}, next);
        assertArrayEquals(new short[]{7, 200, 9}, whole);
        assertArrayEquals(new short[]{100, 8, 9}, ring);
    }

    @Test(expected = NegativeArraySizeException.class)
    public void rejectsPositiveLengthWindowStartingAfterTurnEnd() {
        VoiceEngine.recentBetween(new short[4], 0, true, 4, 5, 6);
    }
}
