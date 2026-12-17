package com.overdrive.app.launcher.layout;

import android.graphics.Rect;

import com.overdrive.app.byd.routing.DrivingSafetyGuard;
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
 * opens hidden behind them. This display covers only the layout's projection area (the bounding
 * box of its slots), so it never hides what the layout leaves visible, and it is composited
 * one step above the slots and below OverDrive's speed and camera layers. It is see-through
 * wherever the app draws nothing. It is removed once no task is left on it, and when the layout
 * stops, changes or its projection closes, and when the car starts moving while the owner keeps the
 * "App window on the cluster" driving-safety guard on (checked every second while it is shown);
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
    private static volatile int currentDisplay = -1;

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
            if (current != null && currentGeneration == generation
                    && !current.isReleased() && current.lastFailure().isEmpty())
                return current.virtualDisplayId;
            retireLocked("replaced");
            Rect area = projectionArea(ClusterLayouts.inputSlots());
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

    /**
     * The area the layout projects into: the slots' bounding box when the slots fill it (a band), else
     * the largest slot, so a box spanning a gap (two side slots around the car's own speedometer) is
     * never used. Null without slots.
     */
    static Rect projectionArea(List<ClusterLayouts.InputSlot> slots) {
        List<int[]> boxes = new ArrayList<>();
        for (ClusterLayouts.InputSlot s : slots) boxes.add(new int[] {s.left, s.top, s.width, s.height});
        int[] b = chooseArea(boxes);
        return b == null ? null : new Rect(b[0], b[1], b[0] + b[2], b[1] + b[3]);
    }

    /** [boxes] are {left, top, width, height}; their bounding box, ignoring empty ones; null if none. */
    static int[] unionArea(List<int[]> boxes) {
        int l = Integer.MAX_VALUE, t = Integer.MAX_VALUE, r = Integer.MIN_VALUE, b = Integer.MIN_VALUE;
        for (int[] x : boxes) {
            if (x[2] <= 0 || x[3] <= 0) continue;
            l = Math.min(l, x[0]);
            t = Math.min(t, x[1]);
            r = Math.max(r, x[0] + x[2]);
            b = Math.max(b, x[1] + x[3]);
        }
        return l == Integer.MAX_VALUE ? null : new int[] {l, t, r - l, b - t};
    }

    /** The bounding box when the boxes fill it (within 1 %), else the largest box; null if none. */
    static int[] chooseArea(List<int[]> boxes) {
        int[] union = unionArea(boxes);
        if (union == null) return null;
        long sum = 0;
        int[] largest = null;
        for (int[] x : boxes) {
            if (x[2] <= 0 || x[3] <= 0) continue;
            sum += (long) x[2] * x[3];
            if (largest == null || (long) x[2] * x[3] > (long) largest[2] * largest[3]) largest = x;
        }
        long box = (long) union[2] * union[3];
        return sum >= box - box / 100 ? union : largest;
    }

    /** True while [tasks] has a task on [displayId]; true also when the list could not be read. */
    static boolean hasTask(List<ClusterTask> tasks, int displayId) {
        if (tasks == null) return true;
        for (ClusterTask t : tasks) if (t.getDisplayId() == displayId) return true;
        return false;
    }

    /**
     * True when the car moves and the owner keeps the "App window on the cluster" guard on: the window
     * was opened while parked and must not stay up while driving. Removing the overlay moves the app
     * back to the head unit.
     */
    private static boolean movingBlocked() {
        try {
            return DrivingSafetyGuard.isActionBlocked(DrivingSafetyGuard.GUARD_CLUSTER_APP_WINDOW);
        } catch (Throwable t) {
            // Fail closed: a guard that can't be read must not leave a window up over the cluster.
            CameraDaemon.log("Cluster layouts: app overlay guard check failed, removing: " + t);
            return true;
        }
    }

    private static void check(ClusterLayoutSurfaceHost.SlotResource resource, BooleanSupplier live) {
        synchronized (LOCK) {
            if (current != resource) return;
        }
        String why;
        try {
            why = !live.getAsBoolean() ? "layout ended"
                    : movingBlocked() ? "car moving, driving-safety guard"
                    : hasTask(ClusterTaskSnapshot.read(), resource.virtualDisplayId) ? null : "app closed";
        } catch (Throwable t) {
            why = "check failed: " + t;   // fail closed
        }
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
