package com.overdrive.app.mcp.tools;

/**
 * Size budget for stills sent to an agent: at most {@link #MAX_WIDTH} px wide and {@link #MAX_BYTES} bytes, JPEG
 * quality {@code 80} first. Pure JVM; the Android encoder in {@link CameraImages} follows these numbers.
 */
public final class CameraImageFit {

    public static final int MAX_WIDTH = 1280;
    public static final int MAX_BYTES = 250 * 1024;

    // Encode attempts in order: lower quality first, then a smaller picture.
    private static final int[] QUALITY = {80, 70, 60, 60};
    private static final int[] SCALE_PERCENT = {100, 100, 100, 75};
    public static final int ATTEMPTS = QUALITY.length;

    private CameraImageFit() {}

    /** {@code w}x{@code h} scaled to at most {@code maxW} wide, aspect kept, never up; null for no picture. */
    public static int[] fitSize(int w, int h, int maxW) {
        if (w <= 0 || h <= 0 || maxW <= 0) return null;
        if (w <= maxW) return new int[] {w, h};
        int sh = (int) Math.max(1L, Math.round((double) h * maxW / w));
        return new int[] {maxW, sh};
    }

    /** The largest power-of-two decode step that keeps a {@code srcW} wide picture at least {@code targetW} wide. */
    public static int sampleSize(int srcW, int targetW) {
        int s = 1;
        while (targetW > 0 && srcW / (s * 2) >= targetW) s *= 2;
        return s;
    }

    /** True when a JPEG this wide and this big can be sent unchanged. */
    public static boolean fitsAsIs(int width, int height, long bytes) {
        return width > 0 && height > 0 && width <= MAX_WIDTH && bytes > 0 && bytes <= MAX_BYTES;
    }

    /** JPEG quality of encode attempt {@code attempt} (0-based). */
    public static int quality(int attempt) {
        return QUALITY[clampAttempt(attempt)];
    }

    /** Output size of encode attempt {@code attempt} for a fitted {@code w}x{@code h} picture. */
    public static int[] attemptSize(int w, int h, int attempt) {
        int pct = SCALE_PERCENT[clampAttempt(attempt)];
        if (pct == 100) return new int[] {w, h};
        return new int[] {
            (int) Math.max(1L, Math.round(w * pct / 100.0)),
            (int) Math.max(1L, Math.round(h * pct / 100.0))
        };
    }

    /** One camera's tile in the "all" mosaic: at most half of {@link #MAX_WIDTH} wide, aspect kept. */
    public static int[] mosaicTile(int tileW, int tileH) {
        return fitSize(tileW, tileH, MAX_WIDTH / 2);
    }

    /** Earliest frame cut from a clip: its first second is the quiet pre-roll. */
    public static final long MIN_CLIP_FRAME_US = 1_000_000L;

    /** Where a still is cut from a clip of {@code durationMs} (0 or less: unknown): its middle, at least 1 s in. */
    public static long clipFrameUs(long durationMs) {
        return Math.max(MIN_CLIP_FRAME_US, Math.max(0L, durationMs) * 500L);
    }

    /**
     * Wall time a clip starts: its file is stamped when the event triggered, {@code preRecordMs} (the sidecar's,
     * first segment only; 0 or absent otherwise) after the clip's first frame.
     */
    public static long clipStartMs(long fileTimeMs, long preRecordMs) {
        return fileTimeMs - Math.max(0L, preRecordMs);
    }

    /** Wall time of a frame {@code frameUs} after the first frame of a clip that starts at {@code clipStartMs}. */
    public static long clipFrameTimeMs(long clipStartMs, long frameUs) {
        return clipStartMs + Math.max(0L, frameUs) / 1000L;
    }

    private static int clampAttempt(int attempt) {
        return Math.max(0, Math.min(ATTEMPTS - 1, attempt));
    }
}
