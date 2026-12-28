package com.overdrive.rails.panes;

import com.overdrive.rails.panes.IPaneCallback;
import com.overdrive.rails.panes.PaneApp;
import com.overdrive.rails.panes.PaneSpec;
import com.overdrive.rails.panes.PaneState;
import com.overdrive.rails.panes.TouchBatch;

/**
 * Core's app panes (PanesContract), reached through ILauncherRails.extension("panes"). Core checks every caller.
 * Synchronous calls belong on a worker thread; everything that streams is one way.
 */
interface IRailsPanes {
    /** Registers the launcher's callback (one per process; a new one replaces it). PanesContract.OK or ERR_*. */
    int attach(IPaneCallback callback, int clientVersion);

    /**
     * Opens pane {@code spec.key}, or reclaims it with its display and app when it already exists (a launcher
     * restart). Returns the pane id (> 0) or PanesContract.ERR_*. onSurface and onState follow.
     */
    int open(in PaneSpec spec);

    /** The launcher is done with the pane. PanesContract.RELEASE_*. */
    oneway void release(int paneId, int mode);

    /** Starts the app in the pane, or moves its running task here. */
    oneway void launch(int paneId, in PaneApp app);

    /** The pane's new size; the app relayouts once, and onFrame names the layer of the new size. */
    oneway void resize(int paneId, int width, int height, int densityDpi);

    /** Whether the launcher shows the pane; a hidden pane may be parked to spare the GPU. */
    oneway void setShown(int paneId, boolean shown);

    /** One touch event in the pane's display pixels. */
    oneway void touch(int paneId, in TouchBatch batch);

    /** A key for the pane's app (KEYCODE_BACK). */
    oneway void key(int paneId, int keyCode);

    /** Moves the pane's app full screen onto the head unit. */
    oneway void promote(int paneId);

    /** Moves a head-unit task into the pane: {@code taskId}, or the head unit's front app when -1. */
    oneway void demote(int paneId, int taskId);

    /** Gives input focus back to the launcher's task (after the user touched launcher UI). */
    oneway void focusHome(int launcherTaskId);

    /** PanesContract.FIDELITY_*: how hard core may work for panes (recording and thermal also count in core). */
    oneway void setFidelity(int level);

    /** The colour under the app while it starts or relayouts (follows the theme). */
    oneway void setBackdrop(int paneId, int argb);

    /** The pane's state now, or null. */
    PaneState state(int paneId);

    /**
     * panefit (contract 2): the owner chose {@code mode} (PaneFit.MODE_*) for {@code packageName}. The pane's display
     * follows at once while that app runs here (the app relayouts once), else when it comes back.
     */
    oneway void setFit(int paneId, String packageName, int mode);

    /**
     * panesize (contract 3): the owner chose a Size of {@code percent} (PaneFit.SIZE_MIN to SIZE_MAX, SIZE_AUTO = 100)
     * for {@code packageName}: the density its fit plans, scaled. The pane's display follows at once while that app
     * runs here (the app relayouts once), else when it comes back.
     */
    oneway void setSize(int paneId, String packageName, int percent);
}
