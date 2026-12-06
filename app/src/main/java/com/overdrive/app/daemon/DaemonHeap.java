package com.overdrive.app.daemon;

/**
 * Java-heap limit and GC counters for app_process daemons.
 *
 * <p>app_process inherits dalvik.vm.heapgrowthlimit, the per-app cap meant for
 * ordinary apps. Some Android 13 units set it to 96 MB while the daemons'
 * buffers are sized for 256 MB, so the camera daemon ran out of heap while
 * parked. Lifting the growth limit is the largeHeap path (cap becomes
 * dalvik.vm.heapsize); it reserves nothing and GC sizing still follows live data.
 */
public final class DaemonHeap {

    // Only the small per-app class is lifted; units already at 256/512 MB keep their cap.
    private static final long SMALL_GROWTH_LIMIT_BYTES = 128L * 1024 * 1024;

    /**
     * The largest value ART accepts (0.1-5.0 on Android 10 and 13); anything above stops the VM
     * from starting, so it is only passed on the Android versions it was checked on.
     */
    static final String GROWTH_MULTIPLIER_ARG = "-XX:ForegroundHeapGrowthMultiplier=5";
    private static final int GROWTH_MULTIPLIER_MIN_SDK = 29;
    private static final int GROWTH_MULTIPLIER_MAX_SDK = 33;

    // Previous cumulative counters, for the per-line interval figures.
    private static long lastSampleMs;
    private static long lastGcTimeMs = -1;
    private static long lastAllocatedBytes = -1;

    private DaemonHeap() {}

    /** Lifts a small growth limit once at daemon start. Returns a log line, or null if untouched. */
    public static String liftSmallGrowthLimit() {
        long before = Runtime.getRuntime().maxMemory();
        if (before <= 0 || before > SMALL_GROWTH_LIMIT_BYTES) return null;
        try {
            Class<?> vmRuntime = Class.forName("dalvik.system.VMRuntime");
            Object runtime = vmRuntime.getMethod("getRuntime").invoke(null);
            vmRuntime.getMethod("clearGrowthLimit").invoke(runtime);
        } catch (Throwable t) {
            return "Heap growth limit " + mb(before) + " MB kept (clearGrowthLimit unavailable: "
                    + t.getClass().getSimpleName() + ")";
        }
        return "Heap growth limit lifted: " + mb(before) + " -> "
                + mb(Runtime.getRuntime().maxMemory()) + " MB";
    }

    /**
     * Extra app_process VM options for the camera daemon, with a trailing space, or "".
     *
     * <p>A GC starts once the daemon has allocated dalvik.vm.heapmaxfree times the growth
     * multiplier past its live data: 8 MB x 3 = 24 MB on the BYD units, so a daemon allocating
     * a few MB a second collects every few seconds while driving. Each collection costs about
     * the same whatever that headroom is (concurrent copying works on live objects, and its
     * pauses stay well under a millisecond), so doubling the headroom to 48 MB halves the GC
     * work for 24 MB more heap. -XX:HeapMaxFree / HeapMinFree / HeapTargetUtilization on the
     * command line do nothing: app_process appends the dalvik.vm.* values after them and the
     * last one wins. The multiplier has no such property on these units.
     */
    public static String launchArgs(int sdkInt) {
        if (sdkInt < GROWTH_MULTIPLIER_MIN_SDK || sdkInt > GROWTH_MULTIPLIER_MAX_SDK) return "";
        return GROWTH_MULTIPLIER_ARG + " ";
    }

    /**
     * Cumulative ART GC counters for the MEM line, plus what was allocated and the share of
     * wall time the GC ran since the previous line. Empty when the runtime does not report them.
     */
    public static synchronized String gcStats() {
        try {
            String count = android.os.Debug.getRuntimeStat("art.gc.gc-count");
            String time = android.os.Debug.getRuntimeStat("art.gc.gc-time");
            String blockingCount = android.os.Debug.getRuntimeStat("art.gc.blocking-gc-count");
            String blockingTime = android.os.Debug.getRuntimeStat("art.gc.blocking-gc-time");
            if (count == null && blockingCount == null) return "";
            String line = ", gc=" + count + "/" + time + "ms, blockingGc=" + blockingCount + "/"
                    + blockingTime + "ms";
            return line + interval(System.currentTimeMillis(), parse(time),
                    parse(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")));
        } catch (Throwable t) {
            return "";
        }
    }

    /** ", alloc=12MB/5min, gcShare=1.4%" since the previous call; empty on the first call. */
    static String interval(long nowMs, long gcTimeMs, long allocatedBytes) {
        String out = "";
        long elapsed = nowMs - lastSampleMs;
        if (lastSampleMs > 0 && elapsed > 0 && gcTimeMs >= lastGcTimeMs && lastGcTimeMs >= 0
                && allocatedBytes >= lastAllocatedBytes && lastAllocatedBytes >= 0) {
            double minutes = elapsed / 60_000.0;
            out = String.format(java.util.Locale.US, ", alloc=%dMB/%.0fmin, gcShare=%.1f%%",
                    mb(allocatedBytes - lastAllocatedBytes), minutes,
                    100.0 * (gcTimeMs - lastGcTimeMs) / elapsed);
        }
        lastSampleMs = nowMs;
        lastGcTimeMs = gcTimeMs;
        lastAllocatedBytes = allocatedBytes;
        return out;
    }

    static synchronized void resetIntervalForTest() {
        lastSampleMs = 0;
        lastGcTimeMs = -1;
        lastAllocatedBytes = -1;
    }

    private static long parse(String value) {
        if (value == null) return -1;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long mb(long bytes) {
        return bytes / (1024 * 1024);
    }
}
