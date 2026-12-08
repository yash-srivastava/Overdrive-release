package com.overdrive.app.camera;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * What OverDrive does that can keep BYD's own camera view ({@code com.byd.avc}) up after R, counted for
 * {@link BydCameraViewWatch}'s lines: BYD's bar settings written on display 0 (the launcher bar's overscan and
 * {@code policy_control}), {@code com.byd.avc} started or force-stopped by OverDrive, view keys sent to BYD's camera
 * app, and OverDrive's own camera opened.
 *
 * <p>Plain counters, any thread, never reset (the watch takes the difference since R). Each process counts its own;
 * only the camera daemon's are logged. Nothing here touches Android, so JVM tests may call through it.
 */
public final class BydCameraViewActions {
    static final int BAR_WRITES = 0;
    static final int AVC_LAUNCHES = 1;
    static final int VIEW_KEYS = 2;
    static final int CAMERA_OPENS = 3;
    static final int COUNT = 4;

    private static final AtomicInteger barWrites = new AtomicInteger();
    private static final AtomicInteger avcLaunches = new AtomicInteger();
    private static final AtomicInteger viewKeys = new AtomicInteger();
    private static final AtomicInteger cameraOpens = new AtomicInteger();

    private BydCameraViewActions() {}

    /** BYD's bar settings on display 0 were written (an apply, a restore or a repair that changed something). */
    public static void barWrite() {
        barWrites.incrementAndGet();
    }

    /** OverDrive ran {@code am start} or {@code am force-stop} for {@code com.byd.avc}. */
    public static void avcLaunch() {
        avcLaunches.incrementAndGet();
    }

    /** A view key (AUTO_VIDEO_BUTTON) went to BYD's camera app. */
    public static void viewKey() {
        viewKeys.incrementAndGet();
    }

    /** OverDrive opened a camera itself. */
    public static void cameraOpen() {
        cameraOpens.incrementAndGet();
    }

    /** The counts now, into {@code out} (at least {@link #COUNT} long), in the order of the constants above. */
    static void snapshot(int[] out) {
        out[BAR_WRITES] = barWrites.get();
        out[AVC_LAUNCHES] = avcLaunches.get();
        out[VIEW_KEYS] = viewKeys.get();
        out[CAMERA_OPENS] = cameraOpens.get();
    }
}
