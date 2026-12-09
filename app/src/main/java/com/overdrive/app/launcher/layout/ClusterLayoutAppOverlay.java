package com.overdrive.app.launcher.layout;

import android.graphics.Rect;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.launcher.ClusterLayouts;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * A display for an app window opened on the cluster while a layout runs. Layout slots are
 * compositor layers above every window of the physical cluster display, so an app started there
 * opens hidden behind them. This display covers the whole cluster, is composited one step above
 * the slots, and is see-through wherever the app draws nothing, so a floating window (a dialer)
 * shows over the layout and the layout stays visible around it. It is removed once no task is left
 * on it, or when the layout stops or changes.
 */
public final class ClusterLayoutAppOverlay {
    private static final long FIRST_CHECK_MS = 3_000, CHECK_MS = 1_000;
    private static final int FALLBACK_DPI = 320;
    private static final Object LOCK = new Object();
    private static ClusterLayoutSurfaceHost.SlotResource current;
    private static long currentGeneration;

    private ClusterLayoutAppOverlay() {}

    /**
     * The display to start an app on over the running layout, created when needed; -1 when no
     * layout runs or the display cannot be made. Blocking; call on a worker, not the main thread.
     */
    public static int displayForApp() {
        synchronized (LOCK) {
            long generation = ClusterLayouts.generation();
            int physical = ClusterLayouts.physicalDisplayId();
            if (!ClusterLayouts.isActive() || physical <= 0 || generation <= 0) return -1;
            if (current != null && !current.isReleased() && currentGeneration == generation)
                return current.virtualDisplayId;
            releaseLocked("replaced");
            BooleanSupplier live = () -> ClusterLayouts.isActive() && ClusterLayouts.generation() == generation;
            ClusterLayoutSurfaceHost.SlotResource resource;
            try {
                Rect panel = ClusterLayoutSurfaceHost.physicalDisplayBounds(physical);
                int dpi = ClusterLayoutSurfaceHost.physicalDisplayDpi(physical, FALLBACK_DPI);
                resource = ClusterLayoutSurfaceHost.createAppOverlay(generation, physical, panel, dpi, live);
                if (!ClusterLayoutSurfaceHost.showAll(Collections.singletonList(resource), live)) {
                    resource.release();
                    CameraDaemon.log("Cluster layouts: app overlay not shown (layout ended)");
                    return -1;
                }
            } catch (ClusterLayoutSurfaceHost.CreateException e) {
                if (e.resource != null) e.resource.release();
                CameraDaemon.log("Cluster layouts: app overlay failed: " + e.getMessage());
                return -1;
            } catch (Throwable t) {
                CameraDaemon.log("Cluster layouts: app overlay failed: " + t);
                return -1;
            }
            current = resource;
            currentGeneration = generation;
            CameraDaemon.log("Cluster layouts: app overlay display=" + resource.virtualDisplayId
                    + " over physical=" + physical + " generation=" + generation);
            watch(resource, live);
            return resource.virtualDisplayId;
        }
    }

    /** Removes the overlay once its app has left it, or the layout it belongs to ended. */
    private static void watch(ClusterLayoutSurfaceHost.SlotResource resource, BooleanSupplier live) {
        Thread t = new Thread(() -> {
            sleep(FIRST_CHECK_MS);
            while (true) {
                synchronized (LOCK) {
                    if (current != resource || resource.isReleased()) return;
                }
                String why = !live.getAsBoolean() ? "layout ended"
                        : hasTask(resource.virtualDisplayId) ? null : "app closed";
                if (why != null) {
                    synchronized (LOCK) {
                        if (current == resource) releaseLocked(why);
                    }
                    return;
                }
                sleep(CHECK_MS);
            }
        }, "ClusterAppOverlay");
        t.setDaemon(true);
        t.start();
    }

    private static void releaseLocked(String why) {
        if (current == null) return;
        int display = current.virtualDisplayId;
        boolean released = current.release();
        CameraDaemon.log("Cluster layouts: app overlay display=" + display + " removed (" + why + ")"
                + (released ? "" : " cleanup unconfirmed: " + current.lastFailure()));
        if (released) current = null;
    }

    /** True while `am stack list` shows a task on [displayId]; true also when it cannot be read. */
    static boolean hasTask(int displayId) {
        String out;
        try {
            Process p = new ProcessBuilder("am", "stack", "list").redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null; ) sb.append(line).append('\n');
            }
            if (!p.waitFor(5, TimeUnit.SECONDS)) { p.destroy(); return true; }
            out = sb.toString();
        } catch (Throwable t) {
            return true;
        }
        return stackListHasTask(out, displayId);
    }

    /** Parses `am stack list`: a stack line carries displayId=N, its tasks follow as taskId= lines. */
    static boolean stackListHasTask(String out, int displayId) {
        if (out == null || !out.contains("displayId=")) return true;
        boolean onDisplay = false;
        for (String line : out.split("\n")) {
            String s = line.trim();
            if (s.startsWith("Stack id=") || s.contains(" displayId=")) {
                onDisplay = s.matches(".*\\bdisplayId=" + displayId + "\\b.*");
            } else if (onDisplay && s.startsWith("taskId=")) {
                return true;
            }
        }
        return false;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }
}
