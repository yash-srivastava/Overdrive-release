package com.overdrive.app.genai.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class EndpointerTest {

    private static final int FRAME_SAMPLES = 320; // 20 ms at 16 kHz
    private static final int FRAME_BYTES = FRAME_SAMPLES * 2;

    private static byte[] frame(double amplitude) {
        byte[] out = new byte[FRAME_BYTES];
        short value = (short) Math.round(amplitude * 32767);
        for (int i = 0; i < out.length; i += 2) {
            out[i] = (byte) (value & 0xFF);
            out[i + 1] = (byte) ((value >> 8) & 0xFF);
        }
        return out;
    }

    private static void feed(Endpointer e, double amplitude, int frames) {
        byte[] pcm = frame(amplitude);
        for (int i = 0; i < frames; i++) e.accept(pcm, 0, pcm.length);
    }

    /** One frame of {@code ms} milliseconds at 16 kHz, like {@link #frame} but a different size. */
    private static byte[] frameMs(double amplitude, int ms) {
        int samples = 16_000 * ms / 1000;
        byte[] out = new byte[samples * 2];
        short value = (short) Math.round(amplitude * 32767);
        for (int i = 0; i < out.length; i += 2) {
            out[i] = (byte) (value & 0xFF);
            out[i + 1] = (byte) ((value >> 8) & 0xFF);
        }
        return out;
    }

    /** Feeds one frame of {@code ms} milliseconds. */
    private static void feedMs(Endpointer e, double amplitude, int ms) {
        byte[] pcm = frameMs(amplitude, ms);
        e.accept(pcm, 0, pcm.length);
    }

    @Test
    public void speechStartsAfterOneHundredAndTwentyMs() {
        Endpointer e = new Endpointer(16_000, 1000);
        feed(e, 0.5, 5); // 100 ms
        assertFalse(e.speechStarted());
        feed(e, 0.5, 1); // 120 ms
        assertTrue(e.speechStarted());
    }

    @Test
    public void shortSyllablesWithStopsStartATurn() {
        Endpointer e = new Endpointer(16_000, 1000);
        feed(e, 0.5, 3);  // 60 ms loud
        feed(e, 0.0, 6);  // 120 ms stop between syllables
        feed(e, 0.5, 3);  // 60 ms loud
        assertTrue("a stop inside the window must not drop the loud count", e.speechStarted());
        assertFalse("a stop before the start is not end-of-speech silence", e.endOfSpeech());
    }

    @Test
    public void twoShortClicksApartDoNotStartATurn() {
        Endpointer e = new Endpointer(16_000, 1000);
        feed(e, 0.5, 2);  // 40 ms
        feed(e, 0.0, 13); // 260 ms: 300 ms between the clicks, only 80 ms loud in the window
        feed(e, 0.5, 2);  // 40 ms
        feed(e, 0.0, 40);
        assertFalse(e.speechStarted());
    }

    @Test
    public void aBumpEveryHalfSecondNeverStartsATurn() {
        Endpointer e = new Endpointer(16_000, 1000);
        for (int i = 0; i < 10; i++) { // 5 s
            feed(e, 0.5, 3);  // 60 ms
            feed(e, 0.0, 22); // 440 ms
        }
        assertFalse(e.speechStarted());
    }

    @Test
    public void clicksEveryTwoHundredMsNeverStartATurn() {
        Endpointer e = new Endpointer(16_000, 1000);
        for (int i = 0; i < 15; i++) { // 3 s
            feed(e, 0.5, 2);  // 40 ms
            feed(e, 0.0, 8);  // 160 ms
        }
        assertFalse(e.speechStarted());
    }

    @Test
    public void syllablesSpreadOverMoreThanTheWindowDoNotStart() {
        Endpointer e = new Endpointer(16_000, 1000);
        feed(e, 0.5, 3);  // 60 ms
        feed(e, 0.0, 15); // 300 ms: the syllables are spread over more than the window
        feed(e, 0.5, 3);  // 60 ms
        assertFalse(e.speechStarted());
    }

    @Test
    public void aLongLoudFrameStartsATurn() {
        Endpointer e = new Endpointer(16_000, 1000);
        feedMs(e, 0.5, 500); // one 500 ms loud frame, longer than the whole window
        assertTrue(e.speechStarted());
    }

    @Test
    public void tinyFramesStillFillTheWindow() {
        Endpointer e = new Endpointer(16_000, 1000);
        for (int i = 0; i < 30; i++) feedMs(e, 0.5, 2);  // 60 ms loud in 2 ms frames
        for (int i = 0; i < 60; i++) feedMs(e, 0.0, 2);  // 120 ms quiet
        for (int i = 0; i < 30; i++) feedMs(e, 0.5, 2);  // 60 ms loud
        assertTrue(e.speechStarted());
    }

    @Test
    public void theEndOfSpeechCountsFromTheLastLoudFrameAfterASyllableStart() {
        Endpointer e = new Endpointer(16_000, 1000);
        feed(e, 0.5, 3);
        feed(e, 0.0, 6);
        feed(e, 0.5, 3);
        assertTrue(e.speechStarted());
        feed(e, 0.0, 49);
        assertFalse(e.endOfSpeech());
        feed(e, 0.0, 1);
        assertTrue(e.endOfSpeech());
    }

    @Test
    public void resetClearsAHalfFinishedCount() {
        Endpointer e = new Endpointer(16_000, 1000);
        feed(e, 0.5, 5); // 100 ms, below the start
        e.reset();
        feed(e, 0.5, 5); // 100 ms more: only 100 ms counts after the reset
        assertFalse("the count must start again after reset", e.speechStarted());
        feed(e, 0.5, 1);
        assertTrue(e.speechStarted());
    }

    @Test
    public void endsAfterOneSecondOfSilence() {
        Endpointer e = new Endpointer(16_000, 1000);
        feed(e, 0.5, 10);
        assertTrue(e.speechStarted());
        feed(e, 0.0, 49);
        assertFalse(e.endOfSpeech());
        feed(e, 0.0, 1);
        assertTrue(e.endOfSpeech());
    }

    @Test
    public void shortBlipIsIgnored() {
        Endpointer e = new Endpointer(16_000, 1000);
        feed(e, 0.5, 5);
        feed(e, 0.0, 60);
        assertFalse(e.speechStarted());
        assertFalse(e.endOfSpeech());
    }

    @Test
    public void thirtySecondCapStopsAccepting() {
        Endpointer e = new Endpointer(16_000, 1000);
        for (int i = 0; i < 1500 && !e.capped(); i++) {
            e.accept(frame(0.5), 0, FRAME_BYTES);
        }
        assertTrue(e.capped());
        assertFalse(e.accept(frame(0.5), 0, FRAME_BYTES));
        assertEquals(16_000 * 30, e.samples());
    }

    @Test
    public void resetClearsTheTurn() {
        Endpointer e = new Endpointer(16_000, 1000);
        feed(e, 0.5, 10);
        feed(e, 0.0, 50);
        assertTrue(e.endOfSpeech());
        e.reset();
        assertFalse(e.speechStarted());
        assertFalse(e.endOfSpeech());
        assertEquals(0, e.samples());
    }

    @Test
    public void silenceLengthComesFromTheCaller() {
        Endpointer e = new Endpointer(16_000, 3700);
        feed(e, 0.5, 10);
        assertTrue(e.speechStarted());
        feed(e, 0.0, 184);
        assertFalse(e.endOfSpeech());
        feed(e, 0.0, 1);
        assertTrue(e.endOfSpeech());
    }

    @Test
    public void oddByteCountIgnoresTheTrailingByte() {
        Endpointer e = new Endpointer(16_000, 1000);
        byte[] odd = new byte[FRAME_BYTES + 1];
        System.arraycopy(frame(0.5), 0, odd, 0, FRAME_BYTES);
        assertTrue(e.accept(odd, 0, odd.length));
        assertEquals(FRAME_SAMPLES, e.samples());
    }

    @Test
    public void lengthPastTheEndIsClamped() {
        Endpointer e = new Endpointer(16_000, 1000);
        assertTrue(e.accept(frame(0.5), 0, FRAME_BYTES + 100));
        assertEquals(FRAME_SAMPLES, e.samples());
        assertFalse(e.accept(frame(0.5), FRAME_BYTES, FRAME_BYTES));
        assertEquals(FRAME_SAMPLES, e.samples());
    }

    @Test
    public void rmsOfSilenceIsZero() {
        assertEquals(0.0, WavPcm.rms(new short[FRAME_SAMPLES], 0, FRAME_SAMPLES), 0.0);
        assertEquals(0.0, WavPcm.rms(null, 0, 10), 0.0);
        assertEquals(0.0, WavPcm.rms(new short[1], 1, 10), 0.0);
    }
}
