package com.overdrive.app.launcher.layout;

import android.graphics.Rect;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.launcher.ClusterLayouts;
import com.overdrive.app.launcher.ClusterTask;
import com.overdrive.app.launcher.ClusterTaskSnapshot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * A display for an app window opened on the cluster while a layout runs. Layout slots are
 * compositor layers above every window of the physical cluster display, so an app started there
 * opens hidden behind them. This display covers only the layout's projection area (its map slot,
 * else its largest slot), so it never hides what the layout leaves visible, and it is composited
 * one step above the slots and below OverDrive's speed and camera layers. It is see-through
 * wherever the app draws nothing. It is removed once no task is left on it, and when the layout
 * stops, changes or its projection closes; a release that does not complete is retried until it
 * does, and a display being removed is never handed out again.
 */
public final class ClusterLayoutAppOverlay {
    private static final long FIRST_CHECK_MS = 3_000, CHECK_MS = 1_000;
    private static final long RETRY_FAST_MS = 500, RETRY_SLOW_MS = 5_000;
    private static final int FAST_RETRIES = 20;
    private static final int FALLBACK_DPI = 320;
    private static final Object LOCK = new Object();
    private static final ScheduledExecutorService WORKER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ClusterAppOverlay");
        t.setDaemon(true);
        return t;
    });
    private static ClusterLayoutSurfaceHost.SlotResource current;
    private static long currentGeneration;
    private static boolean currentWhole;
    private static volatile int currentDisplay = -1;

    private ClusterLayoutAppOverlay() {}

    /**
     * The display to start an app on over the running layout, created when needed; -1 when no
     * layout runs or the display cannot be made. Blocking; call on a worker, not the main thread.
     */
    public static int displayForApp() { return displayForApp(false); }

    /** As {@link #displayForApp()}; {@code wholeCluster}: the overlay covers the whole panel. */
    public static int displayForApp(boolean wholeCluster) {
        synchronized (LOCK) {
            long generation = ClusterLayouts.generation();
            int physical = ClusterLayouts.physicalDisplayId();
            if (!ClusterLayouts.isActive() || physical <= 0 || generation <= 0) return -1;
            if (current != null && currentGeneration == generation && currentWhole == wholeCluster
                    && !current.isReleased() && current.lastFailure().isEmpty())
                return current.virtualDisplayId;
            retireLocked("replaced");
            Rect area;
            try {
                area = wholeCluster ? ClusterLayoutSurfaceHost.physicalDisplayBounds(physical)
                        : projectionArea(ClusterLayouts.inputSlots());
            } catch (ClusterLayoutSurfaceHost.CreateException e) {
                CameraDaemon.log("Cluster layouts: app overlay failed: " + e.getMessage());
                return -1;
            }
            if (area == null) {
                CameraDaemon.log("Cluster layouts: app overlay not made (layout has no slot)");
                return -1;
            }
            BooleanSupplier live = () -> ClusterLayouts.isActive() && ClusterLayouts.generation() == generation;
            ClusterLayoutSurfaceHost.SlotResource resource;
            try {
                int dpi = ClusterLayoutSurfaceHost.physicalDisplayDpi(physical, FALLBACK_DPI);
                resource = ClusterLayoutSurfaceHost.createAppOverlay(generation, physical, area, dpi, live);
                if (!ClusterLayoutSurfaceHost.showAll(Collections.singletonList(resource), live)) {
                    retire(resource, "layout ended before it was shown");
                    return -1;
                }
            } catch (ClusterLayoutSurfaceHost.CreateException e) {
                if (e.resource != null) retire(e.resource, "create failed");
                CameraDaemon.log("Cluster layouts: app overlay failed: " + e.getMessage());
                return -1;
            } catch (Throwable t) {
                CameraDaemon.log("Cluster layouts: app overlay failed: " + t);
                return -1;
            }
            current = resource;
            currentGeneration = generation;
            currentWhole = wholeCluster;
            currentDisplay = resource.virtualDisplayId;
            CameraDaemon.log("Cluster layouts: app overlay display=" + resource.virtualDisplayId
                    + " over physical=" + physical + " bounds=" + area.toShortString()
                    + " generation=" + generation);
            WORKER.schedule(() -> check(resource, live), FIRST_CHECK_MS, TimeUnit.MILLISECONDS);
            return resource.virtualDisplayId;
        }
    }

    /** The overlay display while one is up, else -1. Never blocks. */
    public static int currentDisplayId() { return currentDisplay; }

    /**
     * The layout stopped, changed or lost its projection: remove the overlay of a generation that
     * is no longer live. Never blocks the caller (a layout stop must not wait for an overlay).
     */
    public static void layoutEnded(String why) {
        WORKER.execute(() -> {
            synchronized (LOCK) {
                if (current == null) return;
                if (ClusterLayouts.isActive() && ClusterLayouts.generation() == currentGeneration) return;
                retireLocked(why == null ? "layout ended" : why);
            }
        });
    }

    /** The map slot's bounds when the layout has one, else the largest slot's; null without slots. */
    static Rect projectionArea(List<ClusterLayouts.InputSlot> slots) {
        List<int[]> boxes = new ArrayList<>();
        int map = -1;
        for (ClusterLayouts.InputSlot s : slots) {
            if (map < 0 && LayoutPreset.MAP_PACKAGE.equals(s.pkg)) map = boxes.size();
            boxes.add(new int[] {s.left, s.top, s.width, s.height});
        }
        int[] b = chooseArea(boxes, map);
        return b == null ? null : new Rect(b[0], b[1], b[0] + b[2], b[1] + b[3]);
    }

    /** [boxes] are {left, top, width, height}; the box at [mapIndex] wins, else the largest. */
    static int[] chooseArea(List<int[]> boxes, int mapIndex) {
        if (mapIndex >= 0 && mapIndex < boxes.size() && boxes.get(mapIndex)[2] > 0
                && boxes.get(mapIndex)[3] > 0) return boxes.get(mapIndex);
        int[] best = null;
        for (int[] b : boxes) {
            if (b[2] <= 0 || b[3] <= 0) continue;
            if (best == null || (long) b[2] * b[3] > (long) best[2] * best[3]) best = b;
        }
        return best;
    }

    /** True while [tasks] has a task on [displayId]; true also when the list could not be read. */
    static boolean hasTask(List<ClusterTask> tasks, int displayId) {
        if (tasks == null) return true;
        for (ClusterTask t : tasks) if (t.getDisplayId() == displayId) return true;
        return false;
    }

    private static void check(ClusterLayoutSurfaceHost.SlotResource resource, BooleanSupplier live) {
        synchronized (LOCK) {
            if (current != resource) return;
        }
        String why = !live.getAsBoolean() ? "layout ended"
                : hasTask(ClusterTaskSnapshot.read(), resource.virtualDisplayId) ? null : "app closed";
        if (why == null) {
            WORKER.schedule(() -> check(resource, live), CHECK_MS, TimeUnit.MILLISECONDS);
            return;
        }
        synchronized (LOCK) {
            if (current == resource) retireLocked(why);
        }
    }

    private static void retireLocked(String why) {
        if (current == null) return;
        ClusterLayoutSurfaceHost.SlotResource resource = current;
        current = null;
        currentGeneration = 0;
        currentDisplay = -1;
        retire(resource, why);
    }

    private static void retire(ClusterLayoutSurfaceHost.SlotResource resource, String why) {
        WORKER.execute(() -> release(resource, why, 0));
    }

    private static void release(ClusterLayoutSurfaceHost.SlotResource resource, String why, int attempt) {
        if (resource.release()) {
            CameraDaemon.log("Cluster layouts: app overlay display=" + resource.virtualDisplayId
                    + " removed (" + why + ")" + (attempt > 0 ? " after " + (attempt + 1) + " tries" : ""));
            return;
        }
        if (attempt == 0 || attempt % FAST_RETRIES == 0)
            CameraDaemon.log("Cluster layouts: app overlay display=" + resource.virtualDisplayId
                    + " removal unconfirmed (" + why + "): " + resource.lastFailure() + "; retrying");
        WORKER.schedule(() -> release(resource, why, attempt + 1),
                attempt < FAST_RETRIES ? RETRY_FAST_MS : RETRY_SLOW_MS, TimeUnit.MILLISECONDS);
    }
}
