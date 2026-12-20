package com.overdrive.app.genai.voice;

/**
 * Tiny energy endpointer for the session's 16 kHz PCM16 mono input.
 *
 * <p>Pure and deterministic: it only looks at per-frame RMS, so it can be tested without a socket.
 * A speech turn starts once at least {@link #START_MS} of loud audio fell within the last
 * {@link #START_WINDOW_MS}, so words of short syllables with a closed stop between them still
 * start a turn, while clicks spread out over the window never add up to one. It ends after the
 * given silence of quiet frames once speech started, which is only a fallback for a client that
 * never sends {@code audio_stream_end}. A short blip never opens a turn, and total audio is capped.
 */
final class Endpointer {

    /** Frames below this RMS (fraction of full scale) are silence. */
    private static final double THRESHOLD = 0.015;
    /** Loud audio within the window that opens a turn. */
    private static final int START_MS = 120;
    /** The window loud audio must fall within: clicks spread over it never add up to a start. */
    private static final int START_WINDOW_MS = 400;
    private static final int MAX_UTTERANCE_MS = 30_000;
    /** Initial capacity for the window entries; the arrays grow if more are needed. */
    private static final int WINDOW_ENTRIES = 64;

    private final int startSamples;
    private final int windowSamples;
    private final int endSamples;
    private final int maxSamples;

    private boolean speechStarted;
    private int quietSamples;
    private int samples;
    private boolean capped;
    private short[] frame = new short[0];

    // The start window: a queue of (samples, loud) frame entries covering the last START_WINDOW_MS.
    private int[] windowBufSamples = new int[WINDOW_ENTRIES];
    private boolean[] windowBufLoud = new boolean[WINDOW_ENTRIES];
    private int windowHead;
    private int windowCount;
    private int windowTotal;
    /** Loud samples still inside the window; a running sum kept as entries drop out. */
    private int loudSum;

    Endpointer(int sampleRate, int endSilenceMs) {
        this.startSamples = sampleRate * START_MS / 1000;
        this.windowSamples = sampleRate * START_WINDOW_MS / 1000;
        this.endSamples = sampleRate * endSilenceMs / 1000;
        this.maxSamples = sampleRate * MAX_UTTERANCE_MS / 1000;
    }

    /** True once a speech turn has started and before it ends. */
    boolean speechStarted() {
        return speechStarted;
    }

    /** True when the 30 s cap stopped accepting audio for this turn. */
    boolean capped() {
        return capped;
    }

    /**
     * Whether this frame of audio should be appended to the utterance buffer, and updates the
     * endpointer state. All audio after speech starts is kept (including trailing silence), so the
     * uploaded turn matches what the user said; a turn may also end here. A trailing odd byte and
     * a length past the end of the array are ignored.
     */
    boolean accept(byte[] pcmLe, int offset, int length) {
        if (pcmLe == null || length <= 0 || offset < 0 || capped) return false;
        int available = pcmLe.length - offset;
        if (available <= 0) return false;
        int count = Math.min(length, available) / 2;
        if (count <= 0) return false;
        if (frame.length < count) frame = new short[count];
        for (int i = 0; i < count; i++) {
            frame[i] = (short) ((pcmLe[offset + i * 2] & 0xFF)
                    | (pcmLe[offset + i * 2 + 1] << 8));
        }
        boolean loud = WavPcm.rms(frame, 0, count) >= THRESHOLD;
        if (!speechStarted) {
            windowAdd(count, loud);
            if (loudSum >= startSamples) {
                speechStarted = true;
                // The end of speech counts from here; a syllable stop before the start must not.
                quietSamples = 0;
            }
        } else {
            quietSamples = loud ? 0 : quietSamples + count;
        }
        samples += count;
        if (samples >= maxSamples) capped = true;
        return true;
    }

    /** True when enough quiet audio followed speech to end the turn. */
    boolean endOfSpeech() {
        return speechStarted && quietSamples >= endSamples;
    }

    /** Resets all state for the next turn. */
    void reset() {
        speechStarted = false;
        quietSamples = 0;
        samples = 0;
        capped = false;
        windowHead = 0;
        windowCount = 0;
        windowTotal = 0;
        loudSum = 0;
    }

    /** Total samples accepted in this turn. */
    int samples() {
        return samples;
    }

    /** Records this frame in the window and drops entries older than the window. */
    private void windowAdd(int count, boolean loud) {
        if (windowCount == windowBufSamples.length) growWindow();
        int idx = (windowHead + windowCount) % windowBufSamples.length;
        windowBufSamples[idx] = count;
        windowBufLoud[idx] = loud;
        windowCount++;
        windowTotal += count;
        if (loud) loudSum += count;
        // Keep the newest frame even if it alone is longer than the whole window.
        while (windowTotal > windowSamples && windowCount > 1) windowDropOldest();
    }

    /** Doubles the window arrays, keeping the entries in order from windowHead. */
    private void growWindow() {
        int size = windowBufSamples.length;
        int[] samples = new int[size * 2];
        boolean[] loud = new boolean[size * 2];
        for (int i = 0; i < windowCount; i++) {
            int src = (windowHead + i) % size;
            samples[i] = windowBufSamples[src];
            loud[i] = windowBufLoud[src];
        }
        windowBufSamples = samples;
        windowBufLoud = loud;
        windowHead = 0;
    }

    /** Drops the oldest frame entry out of the window. */
    private void windowDropOldest() {
        int dropped = windowBufSamples[windowHead];
        if (windowBufLoud[windowHead]) loudSum -= dropped;
        windowTotal -= dropped;
        windowHead = (windowHead + 1) % windowBufSamples.length;
        windowCount--;
    }
}
