package com.overdrive.app.camera.rearview;

import android.content.Context;
import android.graphics.Point;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.overdrive.app.camera.PanoramicCameraGpu;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.daemon.DaemonThreads;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.AccMonitor;
import com.overdrive.app.monitor.GearMonitor;
import com.overdrive.app.priority.ReversePriority;
import com.overdrive.app.recording.RecordingModeManager;
import com.overdrive.app.surveillance.BsNativeLayer;
import com.overdrive.app.surveillance.GpuSurveillancePipeline;

/**
 * Camera daemon: the whole rear camera as a small view over BYD's reverse screen, which crops it (#2204). Off by
 * default, DiLink 3 only.
 *
 * <p>BYD's view always goes first ({@link ReverseRearViewRules}), and nothing here may slow it down: this never opens,
 * restarts or releases the camera, so the view shows only while OverDrive's camera already runs (recording, Proximity
 * Guard or Blind Spot), and its layer is built while the car is not in R. With only Blind Spot running the camera
 * delivers a frame a second; for the time in R it is asked for the viewing rate, as for a blind-spot card.
 *
 * <p>Costs nothing while it's off: no thread, no layer.
 */
public final class ReverseRearView {
    private static final DaemonLogger log = DaemonLogger.getInstance("ReverseRearView");

    /** A look this often while in R. */
    private static final long TICK_MS = 150L;
    /** While there is no layer yet: a look for a running camera this often, and this long after a failed try. */
    private static final long PREPARE_MS = 3_000L;
    private static final long PREPARE_AFTER_FAILURE_MS = 30_000L;
    /** The camera has run this long before a layer is built on it: its start is the busiest moment. */
    private static final long CAMERA_SETTLED_MS = 5_000L;

    private static volatile ReverseRearView instance;
    private static volatile boolean wantsFrames;

    private final Handler handler;
    private final Runnable tick = this::tick;
    private final Runnable prepare = this::prepare;
    /** Guards {@link #lane}: the pipeline's stop takes it away from its own thread. */
    private final Object laneLock = new Object();
    @Nullable private ReverseRearLane lane;

    // The rear view's thread only.
    private final ReverseRearViewRules rules = new ReverseRearViewRules();
    private ReverseRearViewConfig config = ReverseRearViewConfig.parse(null);
    private boolean featureEnabled;
    private boolean accOn;
    @Nullable private PanoramicCameraGpu seenCamera;
    private long cameraSince;
    private boolean shown;
    private long shownAt;
    private long framesAtShow;
    private long oldestPictureMs;
    @Nullable private ReverseRearViewRules.Verdict last;

    private ReverseRearView(Handler handler) {
        this.handler = handler;
    }

    /** Whether this head unit can have it: BYD's reverse screen over the four-camera strip (DiLink 3). */
    public static boolean isSupported() {
        return !CameraDaemon.isDilink4ModeActiveStatic()
                && !com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
    }

    /** With nothing recording: the camera should deliver at a viewing rate now. Any thread. */
    public static boolean wantsFrames() {
        return wantsFrames;
    }

    /** At the daemon's start, and after its settings were saved. Returns at once; never throws. */
    public static synchronized void sync() {
        try {
            if (instance == null) {
                if (!isSupported() || !ReverseRearViewConfig.load().enabled
                        || ServiceModeFeatureGate.isPaused("rear_view")) return;
                HandlerThread t = DaemonThreads.handlerThread("ReverseRearView", DaemonThreads.Work.CONTROL);
                t.start();
                ReverseRearView v = new ReverseRearView(new Handler(t.getLooper()));
                instance = v;
                v.post(v::begin);
            }
            instance.post(instance::reload);
        } catch (Throwable t) {
            log.warn("Rear view in reverse unavailable: " + t);
        }
    }

    /** The daemon's gear edges. Returns at once. */
    public static void onGear(int gear) {
        ReverseRearView v = instance;
        if (v == null) return;
        long now = SystemClock.uptimeMillis();
        v.post(() -> v.gear(gear == GearMonitor.GEAR_R, now));
    }

    /** An ACC edge. Returns at once. */
    public static void onAcc(boolean on) {
        ReverseRearView v = instance;
        if (v == null) return;
        long now = SystemClock.uptimeMillis();
        v.post(() -> v.acc(on, now));
    }

    /** The pipeline stops: the layer draws on its camera's GL context, so it goes first. Blocks until it has. */
    public static void onPipelineStopping() {
        ReverseRearView v = instance;
        if (v != null && v.releaseLane()) v.post(v::laneGone);
    }

    // ── The rear view's thread ───────────────────────────────────────────────────────────────────────────────

    private void post(Runnable r) {
        handler.post(() -> {
            try {
                r.run();
            } catch (Throwable t) {
                log.warn("Rear view in reverse: " + t);
            }
        });
    }

    /** Turned on while the car may already be driving. */
    private void begin() {
        accOn = AccMonitor.isAccOn();
        GearMonitor gm = GearMonitor.getInstance();
        if (accOn && gm.isRunning()) rules.gear(gm.getCurrentGear() == GearMonitor.GEAR_R, SystemClock.uptimeMillis());
    }

    private void reload() {
        config = ReverseRearViewConfig.load();
        boolean paused = ServiceModeFeatureGate.isPaused("rear_view");
        featureEnabled = config.enabled && !paused;
        if (!featureEnabled) {
            hide(paused ? "paused by Service Mode" : "turned off");
            releaseLane();
        } else if (shown) {
            place();
        }
        prepareIn(0L);
        tick();
    }

    private void acc(boolean on, long now) {
        accOn = on;
        if (!on) gear(false, now);
        prepareIn(PREPARE_MS);
    }

    private void gear(boolean r, long now) {
        if (r == rules.inR()) return;
        rules.gear(r, now);
        last = null;
        if (!r) prepareIn(PREPARE_MS);
        tick();
    }

    private void tick() {
        handler.removeCallbacks(tick);
        long now = SystemClock.uptimeMillis();
        ReverseRearViewRules.Verdict v = rules.decide(now, look());
        boolean show = v == ReverseRearViewRules.Verdict.SHOW;
        if (show && !shown) show(now);
        else if (!show && shown) hide(describe(v));
        else if (v != last && rules.inR()) log.debug("Rear view in reverse: " + describe(v));
        last = v;
        demandFrames(featureEnabled && rules.wantsFrames());
        if (rules.inR() && featureEnabled) handler.postDelayed(tick, TICK_MS);
    }

    private ReverseRearViewRules.Look look() {
        ReverseRearViewRules.Look l = new ReverseRearViewRules.Look();
        l.on = featureEnabled && accOn && !ServiceVisit.isHidden();
        l.bydSince = ReversePriority.cameraViewSince();
        GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
        l.covered = p != null && p.isHeadUnitCardVisible();
        synchronized (laneLock) {
            l.ready = lane != null;
            if (lane != null) {
                l.frames = lane.frames();
                l.lastFrameAt = lane.lastFrameAt();
            }
        }
        if (shown) oldestPictureMs = Math.max(oldestPictureMs, SystemClock.uptimeMillis() - Math.max(l.lastFrameAt, shownAt));
        return l;
    }

    private void show(long now) {
        shown = true;
        shownAt = now;
        oldestPictureMs = 0L;
        int[] r = place();
        long byd = ReversePriority.cameraViewSince();
        log.info("Rear view in reverse: shown " + r[2] + "x" + r[3] + " at " + r[0] + "," + r[1] + ", "
                + rules.inRFor(now) + " ms after the shift into R"
                + (byd >= 0L ? ", " + (now - byd) + " ms after BYD's view came up" : ", BYD's view not seen"));
    }

    private int[] place() {
        Context ctx = CameraDaemon.getAppContext();
        Point screen = ctx == null ? new Point(1920, 1080) : BsNativeLayer.displaySize(ctx);
        int[] r = config.rect(screen.x, screen.y);
        synchronized (laneLock) {
            if (lane != null) {
                framesAtShow = lane.frames();
                lane.show(r);
            }
        }
        return r;
    }

    private void hide(String why) {
        if (!shown) return;
        shown = false;
        long drawn = 0L;
        synchronized (laneLock) {
            if (lane != null) {
                drawn = lane.frames() - framesAtShow;
                lane.hide();
            }
        }
        long ms = SystemClock.uptimeMillis() - shownAt;
        log.info("Rear view in reverse: hidden after " + ms + " ms (" + why + "); " + drawn
                + " frames, the oldest picture was " + oldestPictureMs + " ms old");
    }

    private static String describe(ReverseRearViewRules.Verdict v) {
        switch (v) {
            case NOT_IN_R: return "left R";
            case OFF: return "off now";
            case BYD_FIRST: return "waits for BYD's view";
            case COVERED: return "a blind-spot card or camera view is on the screen";
            case NO_PICTURE: return "no moving picture from the camera";
            default: return "shown";
        }
    }

    /** Only matters while nothing records: RecordingModeManager then keeps the camera at Blind Spot's idle rate. */
    private void demandFrames(boolean wanted) {
        if (wanted == wantsFrames) return;
        wantsFrames = wanted;
        RecordingModeManager rmm = CameraDaemon.getRecordingModeManager();
        if (rmm != null) rmm.onRearViewDemandChanged();
    }

    // ── The layer ────────────────────────────────────────────────────────────────────────────────────────────

    private void prepareIn(long ms) {
        handler.removeCallbacks(prepare);
        if (featureEnabled && accOn) handler.postDelayed(prepare, ms);
    }

    /** Builds the layer once the camera has settled; never while the car is in R. */
    private void prepare() {
        if (!featureEnabled || !accOn || rules.inR()) return;
        GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
        PanoramicCameraGpu camera = p != null && p.isRunning() ? p.getCamera() : null;
        long now = SystemClock.uptimeMillis();
        if (camera != seenCamera) {
            seenCamera = camera;
            cameraSince = now;
        }
        long next = PREPARE_MS;
        if (camera != null && now - cameraSince >= CAMERA_SETTLED_MS) {
            synchronized (laneLock) {
                if (lane != null) return;
                try {
                    lane = ReverseRearLane.build(p);
                    if (lane != null) {
                        log.info("Rear view in reverse: ready in " + (SystemClock.uptimeMillis() - now) + " ms");
                        return;
                    }
                } catch (Throwable t) {
                    log.warn("Rear view in reverse: not ready (" + t.getMessage() + ")");
                    next = PREPARE_AFTER_FAILURE_MS;
                }
            }
        }
        prepareIn(next);
    }

    private boolean releaseLane() {
        synchronized (laneLock) {
            if (lane == null) return false;
            lane.release();
            lane = null;
            return true;
        }
    }

    private void laneGone() {
        hide("the camera stopped");
        seenCamera = null;
        prepareIn(PREPARE_MS);
    }
}
