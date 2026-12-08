package com.overdrive.app.surveillance;

import org.json.JSONObject;

/**
 * Size of the recorded video (config section {@code recording}).
 *
 * <ul>
 *   <li>{@code outputWidth}: width of the recorded mosaic; 0 or absent = the camera profile's native
 *       size (2560x1920 on a 5120x960 strip). The height follows the profile's aspect. A smaller
 *       output is drawn and encoded with proportionally less work, and a tier bitrate is scaled
 *       with (pixels / native pixels)^0.75 (custom bitrates are left alone). Both engines: the GPU draws the mosaic at this size, the CPU engine
 *       resamples into it (its native-size tile copy is only used at the native size).</li>
 * </ul>
 */
public final class RecordingOutput {
    /** Widths offered in the settings (0 = native). */
    public static final int[] WIDTHS = {0, 1920, 1600, 1280, 960};

    private static final int MIN_BITRATE = 1_000_000;

    private RecordingOutput() {}

    /** Encoder size for a profile's native size and the configured width. */
    public static int[] encoderSize(int nativeWidth, int nativeHeight) {
        return encoderSize(nativeWidth, nativeHeight, configuredWidth());
    }

    static int[] encoderSize(int nativeWidth, int nativeHeight, int outputWidth) {
        if (outputWidth <= 0 || outputWidth >= nativeWidth || nativeWidth <= 0 || nativeHeight <= 0) {
            return new int[] {nativeWidth, nativeHeight};
        }
        int w = round16(outputWidth);
        int h = round16((int) Math.round((double) nativeHeight * w / nativeWidth));
        return new int[] {w, h};
    }

    /**
     * A tier bitrate for {@code width}x{@code height} when the native encoder size has
     * {@code nativePixels}: scaled with (pixels / native)^0.75, never below 1 Mbps (or the bitrate
     * itself when lower). {@code nativePixels} <= 0, or a size at or above native, keeps it as is.
     */
    public static int scaleBitrate(int bitrate, int width, int height, long nativePixels) {
        long pixels = (long) width * height;
        if (bitrate <= 0 || pixels <= 0 || nativePixels <= 0 || pixels >= nativePixels) return bitrate;
        long scaled = (long) (bitrate * Math.pow((double) pixels / nativePixels, 0.75));
        return (int) Math.max(Math.min(MIN_BITRATE, bitrate), scaled);
    }

    public static int configuredWidth() {
        JSONObject r = recording();
        int w = r != null ? r.optInt("outputWidth", 0) : 0;
        for (int allowed : WIDTHS) if (allowed == w) return w;
        return 0;
    }

    private static JSONObject recording() {
        try {
            return com.overdrive.app.config.UnifiedConfigManager.loadConfig().optJSONObject("recording");
        } catch (Throwable t) {
            return null;
        }
    }

    private static int round16(int v) {
        return Math.max(16, (v + 8) / 16 * 16);
    }
}
