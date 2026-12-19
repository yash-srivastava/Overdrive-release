package com.overdrive.app.camera;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Camera daemon: does BYD's own camera view ({@code com.byd.avc/.AutoVideoActivity}) close by itself after the car
 * leaves R, and when it doesn't, what OverDrive and BYD's camera app did since R. For the next log of a view that stays
 * up until the steering-wheel camera key (reported since v68): one line says which of the report's causes it was.
 *
 * <p>Lines (tag BydCameraView), from {@link BydCameraViewTimeline}:
 * <pre>
 * BYD camera view still up 30 s after R -> D at 42 km/h (top com.byd.avc, sys.byd.pano_start=1; BYD log since R:
 *     view created (-0.3 s), relaunched (+2.0 s), no AUTO_EXIT_PANO) — since R: BYD-bar writes 2, AVC launches 0,
 *     view keys 0, camera opens 1
 * BYD camera view closed 7.3 s after R -> D at 14 km/h (...; BYD log since R: view created (-0.3 s),
 *     AUTO_EXIT_PANO (+7.2 s), finished (+7.2 s)) — since R: ...
 * BYD camera view not seen since R (R -> D 10 s ago) at ...
 * </pre>
 *
 * <p>What is seen: the task on top of display 0 (one task query) and BYD's property {@code sys.byd.pano_start}, every
 * second for at most a minute after each R exit and only until the view closes; BYD's view broadcasts and its
 * activity's create, relaunch and finish come from the events log, read once per line ({@link BydCameraViewLog} says
 * why not from a receiver). No thread wakes outside those windows: the watch's thread waits for the next gear change.
 * The counters come from {@link BydCameraViewActions}.
 */
public final class BydCameraViewWatch {
    private static final DaemonLogger log = DaemonLogger.getInstance("BydCameraView");

    static final String PROP_PANO_START = "sys.byd.pano_start";
    private static final long SPEED_MAX_AGE_MS = 2_000L;
    private static final long LOG_READ_TIMEOUT_MS = 3_000L;
    private static final int LOG_READ_MAX_LINES = 20_000;

    private static volatile BydCameraViewWatch instance;

    private final Handler handler;
    private final BydCameraViewTimeline timeline;
    private final BydCameraViewTimeline.Look look = new BydCameraViewTimeline.Look();
    /** Watch thread only. */
    private final BydCameraViewLog bydLog = new BydCameraViewLog();
    private final Runnable lookTask = this::lookNow;
    private volatile int lastGear = Integer.MIN_VALUE;
    @Nullable private Method propertyGet;

    private BydCameraViewWatch(Handler handler) {
        this.handler = handler;
        this.timeline = new BydCameraViewTimeline(new BydCameraViewTimeline.Out() {
            @Override
            public void line(String text) {
                log.info(text);
            }

            @Override
            public double speedKmh() {
                try {
                    return com.overdrive.app.byd.BydDataCollector.getInstance().readCurrentSpeedKmh(SPEED_MAX_AGE_MS);
                } catch (Throwable unknown) {
                    return Double.NaN;
                }
            }

            @Override
            public String bydLog(long sinceWallMs, long exitWallMs) {
                return readBydLog(sinceWallMs, exitWallMs);
            }
        });
    }

    /**
     * Camera daemon start, once the app context exists. Returns at once; never throws. Not on DiLink 5, whose camera
     * view is another app (com.byd.avm, CameraApps).
     */
    public static synchronized void start() {
        if (instance != null) return;
        try {
            if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                log.info("BYD camera view watch off: it reads com.byd.avc; DiLink 5's camera view is com.byd.avm");
                return;
            }
            HandlerThread t = com.overdrive.app.daemon.DaemonThreads.handlerThread("BydViewWatch",
                    com.overdrive.app.daemon.DaemonThreads.Work.CONTROL);
            t.start();
            instance = new BydCameraViewWatch(new Handler(t.getLooper()));
            log.info("BYD camera view watch up: looks at com.byd.avc for up to a minute after each R");
        } catch (Throwable t) {
            log.warn("BYD camera view watch unavailable: " + t);
        }
    }

    /** The daemon's gear edges (GearMonitor's poll thread). Returns at once. */
    public static void onGearChanged(int gear) {
        BydCameraViewWatch w = instance;
        if (w == null || gear == w.lastGear) return;
        w.lastGear = gear;
        long now = SystemClock.uptimeMillis();
        long wall = System.currentTimeMillis();
        w.handler.post(() -> w.gearNow(gear, now, wall));
    }

    private void gearNow(int gear, long now, long wall) {
        try {
            fill();
            timeline.gear(gear, now, wall, look);
        } catch (Throwable t) {
            log.warn("BYD camera view watch: gear " + gear + " not handled: " + t);
        }
        schedule();
    }

    private void lookNow() {
        try {
            fill();
            timeline.look(SystemClock.uptimeMillis(), System.currentTimeMillis(), look);
        } catch (Throwable t) {
            log.warn("BYD camera view watch: look failed: " + t);
        }
        schedule();
    }

    private void schedule() {
        handler.removeCallbacks(lookTask);
        long at = timeline.nextLookAt();
        if (at >= 0L) handler.postAtTime(lookTask, at);
    }

    private void fill() {
        look.topPkg = topPackage();
        look.panoStart = property(PROP_PANO_START);
        BydCameraViewActions.snapshot(look.counts);
        // OverDrive steps back while the view is up: each look is one more word on it (BYD's property stands in where
        // the task list can't be read).
        int view = BydCameraViewTimeline.viewOf(look);
        com.overdrive.app.priority.ReversePriority.onViewLook(view == BydCameraViewTimeline.UNKNOWN ? null
                : view == BydCameraViewTimeline.UP);
    }

    /** The package on top of display 0 (one task query), or null when unreadable. */
    @Nullable
    private static String topPackage() {
        try {
            com.overdrive.app.server.GlassWidgetsApiHandler.Top top =
                    com.overdrive.app.server.GlassWidgetsApiHandler.mainDisplayTopActivity();
            return top != null ? top.pkg : null;
        } catch (Throwable unreadable) {
            return null;
        }
    }

    @Nullable
    private String property(String key) {
        try {
            Method m = propertyGet;
            if (m == null) {
                m = Class.forName("android.os.SystemProperties").getMethod("get", String.class, String.class);
                propertyGet = m;
            }
            Object v = m.invoke(null, key, "");
            return v instanceof String ? (String) v : null;
        } catch (Throwable unreadable) {
            return null;
        }
    }

    /**
     * BYD's camera app in the events log since {@code sinceWallMs} ({@code logcat -d}: it dumps and exits), at most
     * {@link #LOG_READ_TIMEOUT_MS}. Only when a line is logged, so a few times per R at most.
     */
    private String readBydLog(long sinceWallMs, long exitWallMs) {
        bydLog.clear();
        Process p = null;
        Thread killer = null;
        String first = null;
        try {
            String since = String.format(Locale.US, "%d.%03d", sinceWallMs / 1000L, sinceWallMs % 1000L);
            p = new ProcessBuilder("logcat", "-b", "events", "-d", "-v", "epoch", "-t", since)
                    .redirectErrorStream(true).start();
            final Process target = p;
            killer = new Thread(() -> {
                try {
                    Thread.sleep(LOG_READ_TIMEOUT_MS);
                    target.destroyForcibly();
                } catch (InterruptedException done) {
                    // Read in time.
                }
            }, "BydViewLogRead");
            killer.setDaemon(true);
            killer.start();
            int read = 0;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(),
                    StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null && read < LOG_READ_MAX_LINES; read++) {
                    if (first == null) first = line;
                    bydLog.add(line);
                }
            }
            if (bydLog.lines() == 0) {
                return first == null ? "events log empty" : "events log unreadable (" + clip(first) + ")";
            }
            return bydLog.describe(exitWallMs);
        } catch (Throwable t) {
            return "events log unreadable (" + t.getClass().getSimpleName() + ")";
        } finally {
            if (killer != null) killer.interrupt();
            if (p != null) p.destroy();
        }
    }

    private static String clip(String s) {
        String t = s.trim();
        return t.length() > 80 ? t.substring(0, 80) + "..." : t;
    }
}
