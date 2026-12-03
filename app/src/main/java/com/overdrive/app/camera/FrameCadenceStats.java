package com.overdrive.app.camera;

/**
 * Gaps between consecutive consumed camera frames, binned to 30 fps camera periods,
 * for the periodic Stats log (e.g. "67ms:897 100ms:2"). GL thread only.
 */
final class FrameCadenceStats {
    private static final long PERIOD_NS = 33_333_333L;
    private static final int BINS = 11;  // 33 ms .. 333+ ms

    private final int[] bins = new int[BINS];
    private long lastNs;
    private long maxGapNs;
    private int gaps;

    void add(long frameNs) {
        if (lastNs != 0L && frameNs > lastNs) {
            long gap = frameNs - lastNs;
            int bin = (int) Math.min(BINS - 1, Math.max(0, (gap + PERIOD_NS / 2) / PERIOD_NS - 1));
            bins[bin]++;
            gaps++;
            if (gap > maxGapNs) maxGapNs = gap;
        }
        lastNs = frameNs;
    }

    /** Summary since the last call, then reset; null when there were no gaps. */
    String drainSummary() {
        if (gaps == 0) return null;
        StringBuilder sb = new StringBuilder("gaps=").append(gaps);
        for (int i = 0; i < BINS; i++) {
            if (bins[i] == 0) continue;
            sb.append(' ').append(Math.round((i + 1) * 33.333)).append(i == BINS - 1 ? "+ms:" : "ms:")
                .append(bins[i]);
            bins[i] = 0;
        }
        sb.append(" max=").append(maxGapNs / 1_000_000L).append("ms");
        gaps = 0;
        maxGapNs = 0L;
        return sb.toString();
    }
}
