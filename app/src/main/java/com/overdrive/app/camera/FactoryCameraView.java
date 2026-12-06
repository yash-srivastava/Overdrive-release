package com.overdrive.app.camera;

/**
 * BYD100F only (#1001): whether the car's own factory camera view ({@code com.byd.avc}, e.g.
 * {@code AutoVideoActivity}) is the top activity on the main display.
 *
 * <p>The car-view hold after event 1008 used to end on a timer, and once restarted our camera while
 * that view was still open (it closed 13 s later), freezing it. The live top activity says when the
 * view is really gone. One task query, cached for {@link #CACHE_MS}, so a once-per-tick caller never
 * adds load; an unreadable task list is "unknown" and never extends a hold.
 */
public final class FactoryCameraView {

    /** The car's camera app. */
    public static final String PACKAGE = "com.byd.avc";
    /** Results are reused this long. */
    static final long CACHE_MS = 1_000L;

    private static final Object LOCK = new Object();
    private static long checkedAtMs;
    private static Boolean cached;

    private FactoryCameraView() {
    }

    /** TRUE / FALSE, or null when the top activity can't be read. */
    public static Boolean isTop() {
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (LOCK) {
            if (checkedAtMs > 0L && now - checkedAtMs < CACHE_MS) return cached;
        }
        Boolean result;
        try {
            com.overdrive.app.server.GlassWidgetsApiHandler.Top top =
                    com.overdrive.app.server.GlassWidgetsApiHandler.mainDisplayTopActivity();
            result = matches(top == null ? null : top.pkg);
        } catch (Throwable t) {
            result = null;
        }
        synchronized (LOCK) {
            checkedAtMs = now;
            cached = result;
        }
        return result;
    }

    /** Null for an unknown top package. */
    static Boolean matches(String topPackage) {
        if (topPackage == null) return null;
        return PACKAGE.equals(topPackage);
    }
}
