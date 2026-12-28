package com.overdrive.app.mcp.tools;

import org.json.JSONObject;

/**
 * What a camera snapshot does, from what the camera service reports: sample now, wait for a start already under
 * way, wake the cameras, use an event clip, or refuse. Pure JVM; {@link CameraLive} reads the facts.
 */
final class CameraPolicy {

    /** Longest wait on the request thread for a first live frame after a wake. */
    static final long WAIT_MS = 8_000L;
    /** Running this long without a picture (as seen across calls) means the cameras aren't delivering. */
    static final long STUCK_MS = 30_000L;
    /** A look this long after the previous one starts a new not-ready span. */
    static final long OBSERVE_GAP_MS = 15_000L;
    /**
     * A waking or waiting call refreshes the camera-preview lease only this long after this tool's last wake. The
     * lease then lapses (30 s later) and the preview's watchdog stops a pipeline nothing else uses.
     */
    static final long LEASE_WINDOW_MS = 60_000L;

    static final int RETRY_WARMING_SEC = 3;
    static final int RETRY_RESTART_SEC = 15;
    static final int RETRY_CAR_VIEW_SEC = 30;
    static final int RETRY_IN_USE_SEC = 3;

    /** Sentry's low-battery cutoff when the owner never set one ({@code SocCutoffMonitor}'s default). */
    static final int DEFAULT_SOC_CUTOFF_PERCENT = 10;
    /** The car's 12 V level code for "low" (the bodywork level Sentry stops on). */
    static final int VOLTAGE_LEVEL_LOW = 0;

    enum Action {
        /** Cameras running with a picture: sample now. */
        SAMPLE,
        /** Running without a first frame yet, or a start is under way: wait, no wake. */
        WAIT,
        /** Cameras off: wake them (rate-limited), then wait. Never on DiLink 5. */
        WAKE,
        /** DiLink 5 with no camera consumer holding an open source: the agent can't wake it. */
        DILINK5_ASLEEP,
        /** No live picture is possible on this setup: use the latest event clip. */
        CLIP,
        /** One combined picture only: single cameras aren't available. */
        SINGLE_UNSUPPORTED,
        /** The camera service is shutting down for a restart. */
        BUSY_RESTART,
        /** The car's own camera view has the cameras, or it is reversing with them off. */
        BUSY_CAR_VIEW,
        /** Running for a while without ever sending a picture. */
        NO_PICTURE
    }

    /** One look at the camera service. */
    static final class Facts {
        /** A camera pipeline exists in this daemon. */
        boolean pipeline;
        /** DiLink 5 is selected but its camera backend isn't supported on this firmware. */
        boolean backendMissing;
        /** Per-camera tiles exist (not the one-picture mode). */
        boolean singleViews = true;
        /** The camera service is shutting down for a restart. */
        boolean restarting;
        /** The pipeline and its camera are running. */
        boolean running;
        /** A first frame arrived, probing is done and no camera restart is under way. */
        boolean ready;
        /** DiLink 5 released (or is reopening) its idle camera source. */
        boolean sourceReleased;
        /** The car's own camera view holds the cameras (yield, system 360 view, car-view hold). */
        boolean carView;
        /** The car is in reverse (fresh gear reading). */
        boolean reversing;
        /** A camera-preview cold start is under way. */
        boolean starting;
        /** How long the cameras have been running without a picture, as seen by these calls. */
        long notReadyMs;
        /** The DiLink 5 camera path (its source closes while nothing needs it, and only a consumer reopens it). */
        boolean diLink5;
        /** RecordingModeManager's last reconcile found a camera consumer holding the DiLink 5 source. */
        boolean consumerHeld;
        /** A consumer is live right now: ACC on, recording, Sentry active, live view, camera view or blind spot. */
        boolean liveConsumer;
        /** DiLink 5: how long a live consumer has been seen without one holding the source, across calls. */
        long noHolderMs;
    }

    private CameraPolicy() {}

    static Action decide(Facts f, boolean singleCamera) {
        if (!f.pipeline || f.backendMissing) return Action.CLIP;
        if (singleCamera && !f.singleViews) return Action.SINGLE_UNSUPPORTED;
        if (f.restarting) return Action.BUSY_RESTART;
        if (f.carView) return Action.BUSY_CAR_VIEW;
        if (f.diLink5) return decideDiLink5(f);
        if (f.running && f.ready) return Action.SAMPLE;
        if (f.running) return f.notReadyMs >= STUCK_MS ? Action.NO_PICTURE : Action.WAIT;
        if (f.starting) return Action.WAIT;
        // Opening the cameras while the car shows its own reverse view races that view.
        return f.reversing ? Action.BUSY_CAR_VIEW : Action.WAKE;
    }

    /**
     * DiLink 5: the agent never wakes or reopens the camera source. A still is taken only while a real camera
     * consumer holds an open source. A consumer that is live but doesn't hold it yet (the car was just switched on:
     * RecordingModeManager reopens the source and records it at its next reconcile) is waited for, which only reads
     * facts; with no live consumer the answer is asleep.
     */
    static Action decideDiLink5(Facts f) {
        if (diLink5ConsumerHolds(f)) {
            if (f.ready) return Action.SAMPLE;
            return f.notReadyMs >= STUCK_MS ? Action.NO_PICTURE : Action.WAIT;
        }
        return diLink5WithoutHolder(f);
    }

    /**
     * DiLink 5 with nobody holding the source: wait while a consumer is live ({@link #diLink5WaitForHolder}); after
     * that, a running pipeline with a live consumer is a slow reopen on a car that's on (no picture), and anything
     * else is asleep.
     */
    static Action diLink5WithoutHolder(Facts f) {
        if (diLink5WaitForHolder(f)) return Action.WAIT;
        if (f.liveConsumer && f.running) return Action.NO_PICTURE;
        return Action.DILINK5_ASLEEP;
    }

    /**
     * DiLink 5 without a holding consumer: wait while one is live, for at most {@link #STUCK_MS} across calls (a
     * stopped pipeline nothing restarts never gets one).
     */
    static boolean diLink5WaitForHolder(Facts f) {
        return f.liveConsumer && f.noHolderMs < STUCK_MS;
    }

    /**
     * True when a camera consumer holds the DiLink 5 source now: RecordingModeManager saw one at its last reconcile,
     * one is live at this call, and the source is running and open (not released). A stale or unknown verdict
     * refuses, so an agent still never counts as demand on an idle source.
     */
    static boolean diLink5ConsumerHolds(Facts f) {
        return f.consumerHeld && f.liveConsumer && f.running && !f.sourceReleased;
    }

    /** A live camera consumer from call-time readings. */
    static boolean liveConsumer(boolean accOn, boolean recording, boolean sentryActive, boolean liveView,
                                boolean cameraView, boolean blindSpotShown) {
        return accOn || recording || sentryActive || liveView || cameraView || blindSpotShown;
    }

    /** True once a wait may go on to sample (on DiLink 5 only while a consumer holds the source). */
    static boolean liveReady(Facts f) {
        if (f.diLink5 && !diLink5ConsumerHolds(f)) return false;
        return f.pipeline && !f.backendMissing && !f.restarting && !f.carView && f.running && f.ready;
    }

    /** DiLink 5 with nobody holding the source and nothing to wait for or report: the agent can't bring it up. */
    static boolean diLink5Asleep(Facts f) {
        return f.diLink5 && !diLink5ConsumerHolds(f) && diLink5WithoutHolder(f) == Action.DILINK5_ASLEEP;
    }

    /** True when waiting longer can't produce a live picture. */
    static boolean waitHopeless(Facts f) {
        return !f.pipeline || f.backendMissing || f.restarting || f.carView;
    }

    /** True when no start is in flight and the pipeline isn't running: a start that was waited on ended badly. */
    static boolean startEnded(Facts f) {
        return f.pipeline && !f.starting && !f.running;
    }

    /**
     * True when a still needs the battery check although nothing is woken: DiLink 5 parked, where the cameras stay
     * on only while something needs them.
     */
    static boolean guardParkedSample(boolean diLink5, boolean accOn) {
        return diLink5 && !accOn;
    }

    /**
     * Start (elapsed ms, 0 = none) of a span (running without a picture; DiLink 5 waiting for a holder) after a look
     * at {@code nowMs}. A look more than {@link #OBSERVE_GAP_MS} after the previous one starts a new span, so an old
     * span never carries over.
     */
    static long notReadySince(long sinceMs, long lastLookMs, boolean notReady, long nowMs) {
        if (!notReady) return 0L;
        if (sinceMs <= 0L || nowMs - lastLookMs > OBSERVE_GAP_MS) return nowMs;
        return sinceMs;
    }

    /** Whole seconds to wait for {@code ms}, at least 1 and at most an hour. */
    static int retrySeconds(long ms) {
        return (int) Math.max(1L, Math.min(3600L, (ms + 999L) / 1000L));
    }

    /**
     * True when a call that is waking or waiting may refresh the camera-preview lease: within
     * {@link #LEASE_WINDOW_MS} of this tool's last wake ({@code lastWakeMs}, elapsed ms; 0 = never).
     */
    static boolean mayRefreshLease(long lastWakeMs, long nowMs) {
        return lastWakeMs > 0L && nowMs >= lastWakeMs && nowMs - lastWakeMs < LEASE_WINDOW_MS;
    }

    /** Sentry's own low-SoC cutoff from the config's {@code power} section, read as SocCutoffMonitor reads it. */
    static int socCutoffPercent(JSONObject power) {
        if (power == null || !power.has("lowSocCutoffPercent")) return DEFAULT_SOC_CUTOFF_PERCENT;
        int pct = power.optInt("lowSocCutoffPercent", DEFAULT_SOC_CUTOFF_PERCENT);
        return Math.max(0, Math.min(100, pct));
    }

    /** A charging gun in (2 AC, 3 DC, 4 AC+DC); 5 is vehicle-to-load, which discharges. */
    static boolean pluggedIn(int chargingGunState) {
        return chargingGunState == 2 || chargingGunState == 3 || chargingGunState == 4;
    }

    /**
     * Too little battery to wake the cameras, by the readings Sentry acts on: the car reports its 12 V battery
     * low, or (not charging) Sentry's low-SoC cutoff latched for this park or the HV battery is at or below the
     * cutoff ({@code cutoffPercent} 0 = off). An unknown reading ({@code NaN}, 0 or below) never blocks.
     */
    static boolean batteryTooLow(double hvSocPercent, int cutoffPercent, boolean cutoffLatched, boolean charging,
                                 int voltageLevel) {
        if (voltageLevel == VOLTAGE_LEVEL_LOW) return true;
        if (charging) return false;
        if (cutoffLatched) return true;
        return cutoffPercent > 0 && hvSocPercent > 0.0 && hvSocPercent <= cutoffPercent;
    }
}
