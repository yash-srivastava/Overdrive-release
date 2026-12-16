package com.overdrive.app.daemon;

/**
 * The CPU affinity of one of this process's own threads (libodthreads): what {@link CpuPlacement} sets. Masks are
 * cores 0-62 as bits. Never throws; without the library every call answers {@link #UNAVAILABLE}.
 */
public final class CpuAffinity {
    /** -ENOSYS: the library is not loaded. */
    public static final int UNAVAILABLE = -38;

    private static volatile boolean loaded;
    private static volatile String loadError = "not loaded";

    private CpuAffinity() {}

    /**
     * Loads libodthreads once: by name (an app process, or a daemon started with java.library.path), else from
     * {@code nativeLibDir} (the daemon's argument). True when loaded.
     */
    public static synchronized boolean load(String nativeLibDir) {
        if (loaded) return true;
        try {
            System.loadLibrary("odthreads");
            loaded = true;
        } catch (Throwable byName) {
            loadError = byName.getClass().getSimpleName();
            if (nativeLibDir != null) {
                try {
                    System.load(nativeLibDir + "/libodthreads.so");
                    loaded = true;
                } catch (Throwable byPath) {
                    loadError = byPath.getClass().getSimpleName() + ": " + byPath.getMessage();
                }
            }
        }
        return loaded;
    }

    public static boolean isLoaded() {
        return loaded;
    }

    /** Why the library is not loaded. */
    public static String loadError() {
        return loaded ? "" : loadError;
    }

    /** Sets thread {@code tid}'s cores; 0, or -errno (-22 when none of them is in its cpuset). */
    public static int set(int tid, long mask) {
        if (!loaded) return UNAVAILABLE;
        try {
            return nativeSet(tid, mask);
        } catch (Throwable t) {
            return UNAVAILABLE;
        }
    }

    /** Thread {@code tid}'s cores, or -errno. */
    public static long get(int tid) {
        if (!loaded) return UNAVAILABLE;
        try {
            return nativeGet(tid);
        } catch (Throwable t) {
            return UNAVAILABLE;
        }
    }

    private static native int nativeSet(int tid, long mask);

    private static native long nativeGet(int tid);
}
