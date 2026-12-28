package com.overdrive.app.mcp.tools;

import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.camera.CameraConfigResolver;
import com.overdrive.app.camera.CameraRole;
import com.overdrive.app.camera.CameraSourceRef;
import com.overdrive.app.camera.PanoramicCameraGpu;
import com.overdrive.app.camera.ReverseViewCameraGate;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.camera.dilink5.DiLink5QCarCamBackend;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpRateLimiter;
import com.overdrive.app.mcp.McpToolResult;
import com.overdrive.app.monitor.AccMonitor;
import com.overdrive.app.monitor.ChargingDetector;
import com.overdrive.app.monitor.GearMonitor;
import com.overdrive.app.recording.RecordingModeManager;
import com.overdrive.app.server.SurveillanceApiHandler;
import com.overdrive.app.surveillance.GpuSurveillancePipeline;
import com.overdrive.app.surveillance.SurveillanceEngineGpu;
import com.overdrive.app.ui.model.ParkedShutdown;

import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Live stills for {@code get_camera_snapshot}. Runs on the {@code /mcp} request thread and only uses what the
 * diagnostics camera preview uses: its recording-safe samplers (a separate GL thread sharing the camera texture),
 * its single-flight cold start and its idle lease, which stops a pipeline the preview started once nobody asks.
 * This tool refreshes that lease only while one of its own calls wakes the cameras or waits for them, and only
 * within {@link CameraPolicy#LEASE_WINDOW_MS} of its last wake, so a pipeline kept only by it always lapses.
 *
 * <p>DiLink 5 never wakes or reopens: its idle camera source opens only for a real consumer, so a still is taken only
 * while RecordingModeManager's last reconcile and a call-time check both see one holding the open source.
 */
final class CameraLive {

    private static final long POLL_MS = 200L;
    /** After sampling, how long to wait for the frame counter to move (a blind-spot-only DiLink 3 runs at 1 fps). */
    private static final long ADVANCE_WAIT_MS = 2_500L;
    /** No further tile is sampled after this long in one call. */
    private static final long SAMPLE_BUDGET_MS = 12_000L;

    /** One live snapshot at a time for the whole car. */
    private static final AtomicBoolean IN_USE = new AtomicBoolean(false);

    private static final Object STATE_LOCK = new Object();
    private static long notReadySinceMs;
    private static long noHolderSinceMs;
    private static long lastLookMs;
    /** Elapsed ms of this tool's last cold-start request; 0 = none. */
    private static long lastWakeMs;

    private CameraLive() {}

    static McpToolResult snapshot(String camera) {
        if (!IN_USE.compareAndSet(false, true)) {
            return CameraTools.busy(CameraPolicy.RETRY_IN_USE_SEC,
                    "Another camera snapshot is being taken. Try again in " + CameraPolicy.RETRY_IN_USE_SEC
                            + " seconds.",
                    false, CameraTools.label(camera) + ": another snapshot running");
        }
        try {
            return snapshotAlone(camera);
        } finally {
            IN_USE.set(false);
        }
    }

    private static McpToolResult snapshotAlone(String camera) {
        boolean single = !CameraViews.ALL.equals(camera);
        CameraPolicy.Facts f = look();
        boolean woke = false;
        switch (CameraPolicy.decide(f, single)) {
            case CLIP:
                return CameraClips.clipSnapshot(camera, f.backendMissing);
            case SINGLE_UNSUPPORTED:
                return singleUnsupported(camera);
            case BUSY_RESTART:
                return restartBusy(camera);
            case BUSY_CAR_VIEW:
                return carViewBusy(camera);
            case NO_PICTURE:
                return noPicture(camera);
            case WAKE: {
                if (batteryTooLow()) return batteryLow(camera);
                McpToolResult refused = takeWakeToken(camera);
                if (refused != null) return refused;
                GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
                // The preview's own order: lease first, so its watchdog times the new pipeline from now.
                SurveillanceApiHandler.keepCameraPreviewLease();
                if (pipeline == null || !SurveillanceApiHandler.requestCameraPreviewColdStart(pipeline)) {
                    return startFailed(camera);
                }
                synchronized (STATE_LOCK) {
                    lastWakeMs = SystemClock.elapsedRealtime();
                }
                woke = true;
                CameraDaemon.log("agent camera snapshot: waking the cameras (" + camera + ")");
                McpToolResult notYet = await(camera, true);
                if (notYet != null) return notYet;
                break;
            }
            case WAIT: {
                McpToolResult notYet = await(camera, false);
                if (notYet != null) return notYet;
                break;
            }
            case DILINK5_ASLEEP:
                return diLink5Asleep(camera);
            case SAMPLE:
            default:
                break;
        }
        return sample(camera, woke);
    }

    /** Null once live frames are flowing; otherwise the answer to give. */
    private static McpToolResult await(String camera, boolean woke) {
        long deadline = SystemClock.elapsedRealtime() + CameraPolicy.WAIT_MS;
        int readyLooks = 0;
        while (true) {
            refreshOwnLease();
            CameraPolicy.Facts f = look();
            // Two looks in a row: a camera that just started publishes "running" a moment before it clears
            // the previous session's first-frame flag.
            readyLooks = CameraPolicy.liveReady(f) ? readyLooks + 1 : 0;
            if (readyLooks >= 2) return null;
            if (f.carView) return carViewBusy(camera);
            if (CameraPolicy.waitHopeless(f)) return warming(camera, woke);
            // DiLink 5 with nobody holding the source and the wait for one over: the agent doesn't keep or wake it.
            if (f.diLink5 && !CameraPolicy.diLink5ConsumerHolds(f)) {
                CameraPolicy.Action without = CameraPolicy.diLink5WithoutHolder(f);
                if (without != CameraPolicy.Action.WAIT) return withoutHolder(camera, without, woke);
            }
            // The start finished without a running pipeline (it failed on the start executor).
            if (CameraPolicy.startEnded(f)) return woke ? startFailed(camera) : warming(camera, false);
            long left = deadline - SystemClock.elapsedRealtime();
            if (left <= 0L) return warming(camera, woke);
            try {
                Thread.sleep(Math.min(POLL_MS, left));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return warming(camera, woke);
            }
        }
    }

    /** Keeps the preview lease alive for a waiting call, but only within the window after this tool's own wake. */
    private static void refreshOwnLease() {
        long last;
        synchronized (STATE_LOCK) {
            last = lastWakeMs;
        }
        if (CameraPolicy.mayRefreshLease(last, SystemClock.elapsedRealtime())) {
            SurveillanceApiHandler.keepCameraPreviewLease();
        }
    }

    private static McpToolResult sample(String camera, boolean woke) {
        GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
        PanoramicCameraGpu cam = pipeline != null ? pipeline.getCamera() : null;
        if (cam == null) return warming(camera, woke);
        CameraViews.Layout layout = CameraViews.layoutFor(DiLink5Platform.isEnabled(), cam.getCameraLayoutMode());
        boolean single = !CameraViews.ALL.equals(camera);
        if (single && layout == CameraViews.Layout.SINGLE_VIEW) return singleUnsupported(camera);
        // Parked DiLink 5 keeps its cameras only while something needs them: check the battery on every still.
        if (CameraPolicy.guardParkedSample(DiLink5Platform.isSelected(), accOn()) && batteryTooLow()) {
            return CameraTools.refuse(McpErrors.CAR_ASLEEP,
                    "The car is off and its battery is too low to use the cameras.",
                    CameraTools.label(camera) + ": battery too low for the cameras");
        }

        Map<CameraRole, CameraSourceRef> order = resolvedOrder();
        // Without the car's own mapping a tile could be labelled with the wrong camera.
        if (order == null) return warming(camera, woke);
        // DiLink 5, right before sampling: the samplers count as camera demand and reopen a released source, so a
        // still is taken only while a consumer holds the open source at this moment. A look that couldn't read the
        // camera service is a fallback (restarting): never sample on it.
        CameraPolicy.Facts now = look();
        if (now.restarting) return restartBusy(camera);
        // Keyed on the sampled instance's own path (fixed when it was built): that is what makes its samplers
        // count as idle-source demand.
        if (cam.isDiLink5QCarCamPath() && !CameraPolicy.diLink5ConsumerHolds(now)) {
            return withoutHolder(camera, CameraPolicy.diLink5WithoutHolder(now), woke);
        }
        return capture(camera, cam, layout, order, single, woke);
    }

    private static McpToolResult capture(String camera, PanoramicCameraGpu cam, CameraViews.Layout layout,
                                         Map<CameraRole, CameraSourceRef> order, boolean single, boolean woke) {
        int framesBefore = cam.getFrameCount();
        long capturedAtMs = System.currentTimeMillis();
        long startedMs = SystemClock.elapsedRealtime();
        byte[] jpeg = null;
        String[] tiles = null;
        try {
            if (single) {
                jpeg = CameraImages.fit(sampleTile(cam, layout, order, CameraViews.roleFor(camera)));
            } else if (layout == CameraViews.Layout.SINGLE_VIEW) {
                jpeg = CameraImages.fit(cam.sampleFullResMosaicJpeg());
            } else {
                String[] mosaic = CameraViews.mosaicTiles();
                byte[][] parts = new byte[mosaic.length][];
                boolean complete = true;
                for (int i = 0; i < mosaic.length && complete; i++) {
                    if (SystemClock.elapsedRealtime() - startedMs > SAMPLE_BUDGET_MS) {
                        complete = false;
                    } else {
                        parts[i] = sampleTile(cam, layout, order, CameraViews.roleFor(mosaic[i]));
                        complete = parts[i] != null;
                    }
                }
                if (complete) {
                    jpeg = CameraImages.mosaic(parts);
                    tiles = mosaic;
                }
            }
        } catch (Throwable sampleFailure) {
            // Includes running out of memory while decoding: no picture this time, the camera is untouched.
            CameraDaemon.log("agent camera snapshot failed: " + sampleFailure.getClass().getSimpleName());
            jpeg = null;
        }
        if (jpeg == null) {
            return CameraTools.busy(CameraPolicy.RETRY_WARMING_SEC,
                    "The camera picture isn't ready yet. Try again in " + CameraPolicy.RETRY_WARMING_SEC
                            + " seconds.",
                    woke, CameraTools.label(camera) + ": no frame yet");
        }
        if (!framesAdvanced(cam, framesBefore)) {
            return CameraTools.refuse(McpErrors.FAILED,
                    "The camera picture on the car isn't updating, so there is no current frame.",
                    CameraTools.label(camera) + ": camera picture not updating");
        }
        return CameraTools.liveResult(camera, capturedAtMs, System.currentTimeMillis(), jpeg, woke, tiles,
                ZoneId.systemDefault());
    }

    /** One camera's tile through the recording-safe sampler, sampled where the recorder takes it. */
    private static byte[] sampleTile(PanoramicCameraGpu cam, CameraViews.Layout layout,
                                     Map<CameraRole, CameraSourceRef> order, CameraRole role) {
        CameraViews.Window w = CameraViews.windowFor(role, CameraViews.sliceFor(role, order), layout);
        if (w == null) return null;
        return w.corner
                ? cam.samplePerQuadrantJpeg(w.stripOffsetX, w.cornerX, w.cornerY, w.flipX, w.flipY)
                : cam.samplePerQuadrantJpeg(w.stripOffsetX);
    }

    private static boolean accOn() {
        try {
            return AccMonitor.isAccOn();
        } catch (Throwable unknown) {
            // Unknown counts as parked: the battery is checked.
            return false;
        }
    }

    /** True when the camera delivered a new frame since {@code before} (a frozen feed doesn't count as live). */
    private static boolean framesAdvanced(PanoramicCameraGpu cam, int before) {
        long deadline = SystemClock.elapsedRealtime() + ADVANCE_WAIT_MS;
        while (cam.getFrameCount() == before) {
            if (SystemClock.elapsedRealtime() >= deadline) return false;
            try {
                Thread.sleep(50L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /**
     * The recorder's role-to-slice order from the camera config resolver (the one the pipeline builds its recorder
     * offsets from): camera2's HAL order, DiLink 100's and BYD100F's tile orders, the owner's saved remap, or the
     * profile's. Null when it can't be resolved.
     */
    private static Map<CameraRole, CameraSourceRef> resolvedOrder() {
        try {
            return CameraViews.orderOf(CameraConfigResolver.resolve());
        } catch (Throwable lookupFailure) {
            CameraDaemon.log("agent camera snapshot: camera mapping unavailable: "
                    + lookupFailure.getClass().getSimpleName());
            return null;
        }
    }

    /** One look at the camera service, and the running-without-picture span it extends. */
    private static CameraPolicy.Facts look() {
        CameraPolicy.Facts f = new CameraPolicy.Facts();
        try {
            GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
            PanoramicCameraGpu cam = pipeline != null ? pipeline.getCamera() : null;
            // A pipeline whose camera was released can still be started again (rate-limited wake).
            f.pipeline = pipeline != null;
            f.backendMissing = DiLink5Platform.isSelected() && !DiLink5QCarCamBackend.isSupported();
            f.restarting = SurveillanceApiHandler.isCameraPreviewShutdownLatched()
                    || CameraDaemon.isProcessRestartPending();
            if (cam != null) {
                f.singleViews = CameraViews.layoutFor(DiLink5Platform.isEnabled(), cam.getCameraLayoutMode())
                        != CameraViews.Layout.SINGLE_VIEW;
                f.running = pipeline.isRunning() && cam.isRunning();
                f.ready = cam.isFirstFrameReceived() && cam.isProbeComplete() && !cam.isCameraRestartInProgress();
                f.sourceReleased = cam.isDiLink5IdleSourceUnavailable();
                f.carView = cam.isCameraYielded() || pipeline.isCameraSourcePausedForSystemAvm()
                        || pipeline.isCarViewHoldActive();
            } else if (pipeline != null) {
                // No camera instance until it starts again: the config says whether only one combined
                // picture exists (sample() checks the started camera again).
                f.singleViews = !CameraConfigResolver.isPassiveApaModeEnabled();
            }
            // The preview's cold start, or any other caller's start() still in flight.
            f.starting = SurveillanceApiHandler.isCameraPreviewColdStartInProgress()
                    || (pipeline != null && pipeline.isStartInFlight());
            f.reversing = ReverseViewCameraGate.freshGear() == GearMonitor.GEAR_R;
            // The camera instance's own DiLink 5 path when there is one; the process's mode for the next one.
            // Either the process's mode (the next camera instance is built from it) or this instance's own path:
            // a stopped pipeline still holds its old instance, so the mode alone decides whether a wake is allowed.
            f.diLink5 = DiLink5Platform.isSelected() || (cam != null && cam.isDiLink5QCarCamPath());
            if (f.diLink5 && pipeline != null) {
                // RecordingModeManager's verdict at its last reconcile, and a live check now: both must agree.
                RecordingModeManager rmm = CameraDaemon.getRecordingModeManager();
                f.consumerHeld = rmm != null && rmm.isDiLink5CameraConsumerHeld();
                SurveillanceEngineGpu sentry = pipeline.getSentry();
                f.liveConsumer = CameraPolicy.liveConsumer(accOn(),
                        pipeline.isRecording() || pipeline.isEncoderWriting(),
                        sentry != null && sentry.isActive(),
                        pipeline.isStreamingEnabled(),
                        pipeline.isCamViewActive(),
                        pipeline.isBlindSpotLayerVisible());
            }
        } catch (Throwable unreadable) {
            // Can't tell what the cameras are doing: answer busy rather than wake, fall back or guess.
            f = new CameraPolicy.Facts();
            f.pipeline = true;
            f.restarting = true;
        }
        long now = SystemClock.elapsedRealtime();
        boolean notReady = f.running && !f.ready && !f.sourceReleased;
        boolean noHolder = f.diLink5 && f.liveConsumer && !CameraPolicy.diLink5ConsumerHolds(f);
        synchronized (STATE_LOCK) {
            notReadySinceMs = CameraPolicy.notReadySince(notReadySinceMs, lastLookMs, notReady, now);
            noHolderSinceMs = CameraPolicy.notReadySince(noHolderSinceMs, lastLookMs, noHolder, now);
            lastLookMs = now;
            f.notReadyMs = notReadySinceMs > 0L ? now - notReadySinceMs : 0L;
            f.noHolderMs = noHolderSinceMs > 0L ? now - noHolderSinceMs : 0L;
        }
        return f;
    }

    /**
     * Whether the battery is too low to wake the cameras, from the readings Sentry acts on in this process: the
     * statistic device's HV state of charge against Sentry's own cutoff (or its latched cutoff), unless charging,
     * and the car's 12 V level. An unreadable source never blocks.
     */
    private static boolean batteryTooLow() {
        double soc = Double.NaN;
        int voltageLevel = BydVehicleData.UNAVAILABLE;
        int gun = BydVehicleData.UNAVAILABLE;
        try {
            BydDataCollector collector = BydDataCollector.getInstance();
            BydVehicleData d = collector != null && collector.isInitialized() ? collector.getData() : null;
            if (d != null) {
                soc = d.socPercent;
                voltageLevel = d.voltageLevelRaw;
                gun = d.chargingGunState;
            }
        } catch (Throwable unreadable) {
            // Unknown readings don't block.
        }
        boolean charging = CameraPolicy.pluggedIn(gun);
        if (!charging) {
            try {
                charging = ChargingDetector.getInstance().isCharging();
            } catch (Throwable unreadable) {
                charging = false;
            }
        }
        boolean latched = false;
        try {
            latched = ParkedShutdown.isSocCutoffLatched();
        } catch (Throwable unreadable) {
            latched = false;
        }
        int cutoff = CameraPolicy.DEFAULT_SOC_CUTOFF_PERCENT;
        try {
            cutoff = CameraPolicy.socCutoffPercent(UnifiedConfigManager.loadConfig().optJSONObject("power"));
        } catch (Throwable unreadable) {
            cutoff = CameraPolicy.DEFAULT_SOC_CUTOFF_PERCENT;
        }
        return CameraPolicy.batteryTooLow(soc, cutoff, latched, charging, voltageLevel);
    }

    /** Null when the once-per-2-minutes camera wake is available (and now spent); else the busy answer. */
    private static McpToolResult takeWakeToken(String camera) {
        // The limiter's own monotonic clock: its buckets share one time base.
        long waitMs = McpRateLimiter.acquire(McpRateLimiter.KEY_CAR, McpRateLimiter.BUCKET_CAMERA_WAKE,
                McpRateLimiter.nowMs());
        if (waitMs <= 0L) return null;
        int sec = CameraPolicy.retrySeconds(waitMs);
        return CameraTools.busy(sec,
                "The cameras are off, and they were woken for a snapshot less than 2 minutes ago. Try again in "
                        + sec + " seconds.",
                false, CameraTools.label(camera) + ": camera wake limit");
    }

    /** The cold start was refused after the wake was spent: the next wake is due when the limiter says. */
    private static McpToolResult startFailed(String camera) {
        // The wake just spent leaves the bucket short, so this reads the wait without spending another.
        long waitMs = McpRateLimiter.acquire(McpRateLimiter.KEY_CAR, McpRateLimiter.BUCKET_CAMERA_WAKE,
                McpRateLimiter.nowMs());
        int sec = waitMs > 0L ? CameraPolicy.retrySeconds(waitMs) : CameraPolicy.RETRY_RESTART_SEC;
        return CameraTools.busy(sec,
                "The cameras couldn't be started right now. Try again in " + sec + " seconds.",
                false, CameraTools.label(camera) + ": cameras could not start");
    }

    /** The answer for a DiLink 5 still with nobody holding the source ({@code CameraPolicy.diLink5WithoutHolder}). */
    private static McpToolResult withoutHolder(String camera, CameraPolicy.Action action, boolean woke) {
        if (action == CameraPolicy.Action.WAIT) return warming(camera, woke);
        if (action == CameraPolicy.Action.NO_PICTURE) return noPicture(camera);
        return diLink5Asleep(camera);
    }

    private static McpToolResult noPicture(String camera) {
        return CameraTools.refuse(McpErrors.FAILED,
                "The cameras are on but haven't sent a picture for a while. Try again later.",
                CameraTools.label(camera) + ": no picture from the cameras");
    }

    private static McpToolResult restartBusy(String camera) {
        return CameraTools.busy(CameraPolicy.RETRY_RESTART_SEC,
                "OverDrive's camera service is restarting. Try again in "
                        + CameraPolicy.RETRY_RESTART_SEC + " seconds.",
                false, CameraTools.label(camera) + ": camera service restarting");
    }

    private static McpToolResult diLink5Asleep(String camera) {
        return CameraTools.refuse(McpErrors.CAR_ASLEEP,
                "On this car the cameras can only be used while the car is on or Sentry/recording is using them; "
                        + "an agent can't wake them.",
                CameraTools.label(camera) + ": cameras not in use (DiLink 5)");
    }

    private static McpToolResult batteryLow(String camera) {
        return CameraTools.refuse(McpErrors.CAR_ASLEEP,
                "The cameras are off and the battery is too low to wake them.",
                CameraTools.label(camera) + ": battery too low to wake the cameras");
    }

    private static McpToolResult warming(String camera, boolean woke) {
        return CameraTools.busy(CameraPolicy.RETRY_WARMING_SEC,
                "The cameras are warming up. Try again in " + CameraPolicy.RETRY_WARMING_SEC + " seconds.",
                woke, CameraTools.label(camera) + ": warming up");
    }

    private static McpToolResult carViewBusy(String camera) {
        return CameraTools.busy(CameraPolicy.RETRY_CAR_VIEW_SEC,
                "The car's own camera view is using the cameras (reversing or the 360 view). Try again in "
                        + CameraPolicy.RETRY_CAR_VIEW_SEC + " seconds.",
                false, CameraTools.label(camera) + ": car camera view in use");
    }

    private static McpToolResult singleUnsupported(String camera) {
        return CameraTools.refuse(McpErrors.NOT_SUPPORTED,
                "This car's camera feed is one combined picture, so single cameras aren't available. "
                        + "Ask for camera 'all'.",
                CameraTools.label(camera) + ": only the combined view exists");
    }
}
