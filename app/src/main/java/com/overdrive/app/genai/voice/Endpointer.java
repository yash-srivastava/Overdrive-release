package com.overdrive.app.genai.voice;

/**
 * Tiny energy endpointer for the session's 16 kHz PCM16 mono input.
 *
 * <p>Pure and deterministic: it only looks at per-frame RMS, so it can be tested without a socket.
 * A speech turn starts after {@link #START_MS} of loud audio; short pauses between loud frames do
 * not reset that count, so words of short syllables with a closed stop between them still start a
 * turn. It ends after the given silence of quiet frames once speech started, which is only a
 * fallback for a client that never sends {@code audio_stream_end}. A short blip never opens a
 * turn, and total audio is capped.
 */
final class Endpointer {

    /** Frames below this RMS (fraction of full scale) are silence. */
    private static final double THRESHOLD = 0.015;
    private static final int START_MS = 120;
    /** A pause longer than this is a gap, not a stop between syllables: the loud count restarts. */
    private static final int START_GAP_MS = 200;
    private static final int MAX_UTTERANCE_MS = 30_000;

    private final int startSamples;
    private final int startGapSamples;
    private final int endSamples;
    private final int maxSamples;

    private boolean speechStarted;
    private int loudSamples;
    /** The quiet run since the last loud frame before speech starts; separate from quietSamples. */
    private int quietRunSamples;
    private int quietSamples;
    private int samples;
    private boolean capped;
    private short[] frame = new short[0];

    Endpointer(int sampleRate, int endSilenceMs) {
        this.startSamples = sampleRate * START_MS / 1000;
        this.startGapSamples = sampleRate * START_GAP_MS / 1000;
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
            if (loud) {
                loudSamples += count;
                quietRunSamples = 0;
            } else {
                // A short stop between syllables keeps the count; only a real pause clears it.
                quietRunSamples += count;
                if (quietRunSamples > startGapSamples) loudSamples = 0;
            }
            if (loudSamples >= startSamples) {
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
        loudSamples = 0;
        quietRunSamples = 0;
        quietSamples = 0;
        samples = 0;
        capped = false;
    }

    /** Total samples accepted in this turn. */
    int samples() {
        return samples;
    }
}
