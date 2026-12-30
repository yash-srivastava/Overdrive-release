package com.overdrive.app.genai.voice;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Random;

import org.junit.Test;

public class SilenceTrimmerTest {

    private static final int RATE = 16_000;
    private static final int FRAME = 320;

    @Test
    public void allSilenceGivesEmpty() {
        assertEquals(0, SilenceTrimmer.trimSilence(new short[RATE], RATE, 500).length);
    }

    @Test
    public void keepsTheMarginAroundSpeech() {
        short[] pcm = new short[RATE * 2];
        fill(pcm, 0.02, RATE / 2, RATE * 3 / 2); // speech from 0.5 s to 1.5 s
        short[] out = SilenceTrimmer.trimSilence(pcm, RATE, 200);
        // 0.5 s minus the 0.2 s margin through 1.5 s plus the 0.2 s margin.
        int margin = RATE * 200 / 1000;
        int from = RATE / 2 - margin;
        int to = RATE * 3 / 2 + margin;
        assertEquals(to - from, out.length);
        assertArrayEquals(Arrays.copyOfRange(pcm, from, to), out);
        assertTrue(out.length < pcm.length);
    }

    @Test
    public void quietSpeechInANoisyCabinStays() {
        short[] pcm = new short[RATE];
        Random random = new Random(1);
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (short) Math.round(random.nextGaussian() * 0.02 * 32767);
        }
        // Speech above the clamped 0.03 threshold, but below 2.5x the cabin's noise floor.
        fill(pcm, 0.06, RATE * 4 / 10, RATE * 5 / 10);
        short[] out = SilenceTrimmer.trimSilence(pcm, RATE, 0);
        assertEquals(5 * FRAME, out.length);
        assertEquals(pcm[RATE * 4 / 10], out[0]);
    }

    @Test
    public void nullAndEmptyAreEmpty() {
        assertEquals(0, SilenceTrimmer.trimSilence(null, RATE, 500).length);
        assertEquals(0, SilenceTrimmer.trimSilence(new short[0], RATE, 500).length);
    }

    @Test
    public void aTailShorterThanAFrameCounts() {
        short[] pcm = new short[FRAME + 100];
        fill(pcm, 0.5, FRAME, pcm.length);
        short[] out = SilenceTrimmer.trimSilence(pcm, RATE, 0);
        assertArrayEquals(Arrays.copyOfRange(pcm, FRAME, pcm.length), out);
    }

    @Test
    public void thresholdIsClamped() {
        short[] loud = new short[RATE];
        fill(loud, 0.9, 0, loud.length);
        assertEquals(SilenceTrimmer.MAX_ADAPTIVE_RMS, SilenceTrimmer.trimThreshold(loud, RATE), 0.0);
        assertEquals(SilenceTrimmer.SILENCE_RMS,
                SilenceTrimmer.trimThreshold(new short[RATE], RATE), 0.0);
        assertEquals(SilenceTrimmer.SILENCE_RMS, SilenceTrimmer.trimThreshold(null, RATE), 0.0);
    }

    /** Writes a 200 Hz tone over {@code [from, to)} of an existing buffer. */
    private static void fill(short[] pcm, double amplitude, int from, int to) {
        for (int i = from; i < to && i < pcm.length; i++) {
            pcm[i] = (short) Math.round(amplitude * 32767 * Math.sin(2 * Math.PI * 200 * i / RATE));
        }
    }
}
