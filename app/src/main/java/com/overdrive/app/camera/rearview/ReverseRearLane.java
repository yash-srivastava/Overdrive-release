package com.overdrive.app.camera.rearview;

import android.os.Handler;

import com.overdrive.app.camera.PanoramicCameraGpu;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.streaming.GpuStreamScaler;
import com.overdrive.app.surveillance.BsNativeLayer;
import com.overdrive.app.surveillance.GpuSurveillancePipeline;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The rear view's own layer on the head unit's screen and what draws it from the running camera: the blind-spot
 * card's rear-only look (mirrored, rounded, the whole fisheye), without its lane, so neither can disturb the other.
 * Building it compiles a shader on the camera's GL thread, so {@link ReverseRearView} does it before the car is in R.
 * The caller's lock guards every call.
 */
final class ReverseRearLane {
    private static final DaemonLogger log = DaemonLogger.getInstance("ReverseRearView");

    /** 1:1 at the largest size on a 1920 px screen. */
    private static final int BUFFER_W = 800;
    private static final int BUFFER_H = 600;
    /** Above every window, under the blind-spot card and the speed badge. */
    private static final int Z_ORDER = Integer.MAX_VALUE - 2;
    private static final int VIEW_BLIND_SPOT_CARD = 7;
    private static final int MERGE_REAR_ONLY = 2;
    private static final long GL_WAIT_MS = 2_000L;

    private final PanoramicCameraGpu camera;
    private final Handler gl;
    private final BsNativeLayer layer;
    private final GpuStreamScaler scaler;

    private ReverseRearLane(PanoramicCameraGpu camera, Handler gl, BsNativeLayer layer, GpuStreamScaler scaler) {
        this.camera = camera;
        this.gl = gl;
        this.layer = layer;
        this.scaler = scaler;
    }

    /** Null while the camera isn't running or isn't the kind this view is made for. Blocks for the GL thread. */
    static ReverseRearLane build(GpuSurveillancePipeline pipeline) throws Exception {
        PanoramicCameraGpu camera = pipeline.getCamera();
        Handler gl = camera == null ? null : camera.getGlHandler();
        if (!pipeline.isRunning() || gl == null || !camera.isLegacyAvmPath()) return null;
        BsNativeLayer layer = new BsNativeLayer(BUFFER_W, BUFFER_H, "RearViewInReverse", Z_ORDER);
        if (!layer.create()) throw new IllegalStateException("no layer");
        GpuStreamScaler scaler = new GpuStreamScaler(BUFFER_W, BUFFER_H, pipeline.quadrantStripOffsets(),
                camera.isTexture2D());
        try {
            scaler.setCameraLayout(camera.getCameraLayoutMode());
            scaler.setViewMode(VIEW_BLIND_SPOT_CARD);
            scaler.setBlindSpotMergeMode(MERGE_REAR_ONLY);
            CountDownLatch done = new CountDownLatch(1);
            Throwable[] failed = {null};
            boolean posted = gl.post(() -> {
                try {
                    scaler.initWithSurface(camera.getEglCore(), layer.getSurface());
                } catch (Throwable t) {
                    failed[0] = t;
                } finally {
                    done.countDown();
                }
            });
            if (!posted || !done.await(GL_WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("the camera's GL thread didn't answer");
            }
            if (failed[0] != null) throw new IllegalStateException("drawing could not be set up", failed[0]);
            if (!pipeline.isRunning()) throw new IllegalStateException("the camera stopped");
            camera.setRearViewScaler(scaler);
            return new ReverseRearLane(camera, gl, layer, scaler);
        } catch (Throwable t) {
            release(gl, scaler, layer);
            throw t;
        }
    }

    long frames() {
        return camera.getRearViewFrames();
    }

    long lastFrameAt() {
        return camera.getRearViewFrameAt();
    }

    /** On the screen at {@code r}; empty until the next camera frame is drawn. */
    void show(int[] r) {
        camera.setRearViewVisible(true);
        layer.setGeometry(r[0], r[1], r[2], r[3]);
    }

    /** Off the screen at once; the last picture is wiped, so the next show can't start with it. */
    void hide() {
        camera.setRearViewVisible(false);
        layer.hide();
        gl.post(scaler::clearFrame);
    }

    /** Before the camera's GL context goes. Waits for the GL thread. */
    void release() {
        camera.setRearViewVisible(false);
        camera.setRearViewScaler(null);
        layer.hide();
        release(gl, scaler, layer);
    }

    /** The drawing's surface goes on the GL thread, after any frame in flight, and before the layer it draws into. */
    private static void release(Handler gl, GpuStreamScaler scaler, BsNativeLayer layer) {
        CountDownLatch done = new CountDownLatch(1);
        boolean posted = gl.post(() -> {
            try {
                scaler.release();
            } catch (Throwable t) {
                log.warn("Rear view: release: " + t.getMessage());
            } finally {
                done.countDown();
            }
        });
        if (posted) {
            try {
                if (!done.await(GL_WAIT_MS, TimeUnit.MILLISECONDS)) log.warn("Rear view: the GL thread didn't release it in time");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        try {
            layer.release();
        } catch (Throwable t) {
            log.warn("Rear view: layer release: " + t.getMessage());
        }
    }
}
