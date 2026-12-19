package com.overdrive.app.genai.voice;

/**
 * Trims leading and trailing silence from a PCM16 mono turn before it is uploaded.
 *
 * <p>Pure and deterministic. A hard cut at the buffer edge and mains hum make the first word
 * unreliable, so a short margin is kept on each side.
 */
final class SilenceTrimmer {

    /** RMS threshold as a fraction of full scale; below this a frame counts as silence. */
    static final double SILENCE_RMS = 0.01;
    /** Cap for the adaptive threshold so a quiet speaker over loud noise is still kept. */
    static final double MAX_ADAPTIVE_RMS = 0.03;
    /** Frame duration for the RMS scan. */
    private static final int FRAME_MS = 20;

    private SilenceTrimmer() {
    }

    /**
     * Keeps everything from the first to the last frame whose RMS clears the adaptive
     * threshold ({@link #trimThreshold}: 2.5x the clip's noise floor, clamped to
     * {@link #SILENCE_RMS}..{@link #MAX_ADAPTIVE_RMS}), plus {@code keepMs} of margin on
     * each side. All-silent input yields an empty array.
     */
    static short[] trimSilence(short[] pcm, int sampleRate, int keepMs) {
        if (pcm == null || pcm.length == 0) return new short[0];
        double threshold = trimThreshold(pcm, sampleRate);
        int frame = Math.max(1, sampleRate * FRAME_MS / 1000);
        int frames = pcm.length / frame;
        int first = -1;
        int last = -1;
        for (int f = 0; f < frames; f++) {
            if (WavPcm.rms(pcm, f * frame, frame) > threshold) {
                if (first < 0) first = f;
                last = f;
            }
        }
        if (first < 0) {
            // A tail shorter than one frame still counts if it is loud enough.
            if (frames * frame < pcm.length
                    && WavPcm.rms(pcm, frames * frame, pcm.length - frames * frame)
                    > threshold) {
                first = frames;
                last = frames;
            } else {
                return new short[0];
            }
        }
        int keep = Math.max(0, sampleRate * keepMs / 1000);
        int from = Math.max(0, first * frame - keep);
        int to = Math.min(pcm.length, (last + 1) * frame + keep);
        short[] out = new short[to - from];
        System.arraycopy(pcm, from, out, 0, out.length);
        return out;
    }

    /**
     * The silence threshold for this clip: 2.5x the noise floor (the lowest average frame
     * RMS over any run of 15 consecutive frames), clamped to {@link #SILENCE_RMS}..
     * {@link #MAX_ADAPTIVE_RMS}.
     */
    static double trimThreshold(short[] pcm, int sampleRate) {
        if (pcm == null || pcm.length == 0) return SILENCE_RMS;
        int frame = Math.max(1, sampleRate * FRAME_MS / 1000);
        int frames = pcm.length / frame;
        if (frames == 0) return SILENCE_RMS;
        double[] rms = new double[frames];
        for (int f = 0; f < frames; f++) rms[f] = WavPcm.rms(pcm, f * frame, frame);
        double floor;
        if (frames < 15) {
            floor = Double.POSITIVE_INFINITY;
            for (double r : rms) floor = Math.min(floor, r);
        } else {
            double window = 0;
            for (int f = 0; f < 15; f++) window += rms[f];
            floor = window / 15;
            for (int f = 15; f < frames; f++) {
                window += rms[f] - rms[f - 15];
                floor = Math.min(floor, window / 15);
            }
        }
        return Math.min(MAX_ADAPTIVE_RMS, Math.max(SILENCE_RMS, floor * 2.5));
    }
}
