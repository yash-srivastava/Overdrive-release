package com.overdrive.app.recording;

/**
 * Bridge between the pano dashcam recording lifecycle (RecordingModeManager)
 * and the OEM Dashcam pipeline.
 *
 * <p>Three modes the user picks on recording.html → OEM tab:
 * <ul>
 *   <li>{@code off}        — never start the OEM mirror.</li>
 *   <li>{@code continuous} — record dvr_*.mp4 the whole time the pipeline
 *                            is up, independent of pano dashcam state.</li>
 *   <li>{@code smart}      — mirror whatever the pano dashcam is doing.
 *                            Pano starts → OEM starts; pano stops → OEM
 *                            stops. dvr_*.mp4 stays aligned with cam_*.mp4
 *                            without the user managing two settings.</li>
 * </ul>
 *
 * <p>This class only handles the {@code recordingMode} side. The {@code
 * surveillanceMode} side fires from {@code SurveillanceEngineGpu} via the
 * existing OEM-event hooks.
 */
public final class OemDashcamMirror {
    private OemDashcamMirror() {}

    /** Pano dashcam started writing cam_*.mp4. Mirror to OEM iff smart. */
    public static void onPanoRecordingStarted() {
        if (!"smart".equals(getRecordingMode())) return;
        kickLifecycle();
    }

    /** True while the OEM dashcam pipeline has its camera open. */
    public static boolean isDashcamCameraOpen() {
        com.overdrive.app.camera.OemDashcamPipeline oem = oemPipeline();
        return oem != null && oem.isRunning();
    }

    /** The gear left R with the pano dashcam recording: start a mirror that waited (#2898). */
    public static void onReverseEnded() {
        com.overdrive.app.camera.OemDashcamPipeline oem = oemPipeline();
        if (oem == null || !oem.isRecording()) onPanoRecordingStarted();
    }

    /** Pano dashcam stopped writing cam_*.mp4. Stop the OEM mirror iff smart;
     *  applyTriggerLifecycleFromUcm decides whether the pipeline can fully
     *  tear down (no other consumer left) or merely stop recording.
     *
     *  <p>We DO NOT early-return on `!oem.isRecording()` — pano can stop
     *  before OEM finishes its 4-9s warm-up + waitForEncoderFormat, and
     *  in that race the recalc must still fire so the lifecycle worker
     *  picks up "recordingDesired=false" the moment pano went away.
     *  Otherwise the deferred OEM start would write a stranded dvr_*.mp4
     *  that nobody asked for. */
    public static void onPanoRecordingStopped() {
        if (!"smart".equals(getRecordingMode())) return;
        com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc();
    }

    // True while a parked Proximity Guard recording is mirrored (rec=smart). Recording
    // mode is the drive-time axis; this is its one deliberate parked consumer, so the
    // resolver admits a parked smart mirror only while this is set (#1786).
    private static volatile boolean proximityMirrorActive = false;

    /** Proximity Guard started a pano recording: mirror to OEM iff smart, even parked. */
    public static void onProximityRecordingStarted() {
        proximityMirrorActive = true;
        onPanoRecordingStarted();
    }

    /** Proximity Guard stopped its pano recording. */
    public static void onProximityRecordingStopped() {
        proximityMirrorActive = false;
        onPanoRecordingStopped();
    }

    public static boolean isProximityMirrorActive() {
        return proximityMirrorActive;
    }

    // Pano Proximity low-power monitor rate while it waits; 0 = not waiting.
    private static volatile int proximityMonitorFps = 0;

    /** Proximity controller state edge: its low-power monitor rate, or 0 when it
     *  leaves MONITORING (event, stop). Cheap and non-blocking; the OEM pipeline
     *  only re-strides when its opt-in throttle is on. */
    public static void onProximityMonitorFps(int monitorFps) {
        int v = Math.max(0, monitorFps);
        if (proximityMonitorFps == v) return;
        proximityMonitorFps = v;
        try {
            com.overdrive.app.camera.OemDashcamPipeline oem =
                com.overdrive.app.daemon.CameraDaemon.getOemDashcamPipeline();
            if (oem != null) oem.onProximityMonitorChanged();
        } catch (Throwable ignored) {
        }
    }

    public static int getProximityMonitorFps() {
        return proximityMonitorFps;
    }

    /** Resolved recordingMode: "off" | "continuous" | "smart". */
    private static String getRecordingMode() {
        try {
            return com.overdrive.app.config.UnifiedConfigManager.getOemRecordingMode();
        } catch (Throwable t) { return "off"; }
    }

    private static com.overdrive.app.camera.OemDashcamPipeline oemPipeline() {
        try {
            return com.overdrive.app.daemon.CameraDaemon.getOemDashcamPipeline();
        } catch (Throwable t) { return null; }
    }

    private static void kickLifecycle() {
        // Schedule on the dedicated lifecycle executor — it dedups burst
        // clicks and never blocks the caller. Pano recorder must not stall
        // waiting for OEM to come up.
        com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc();
    }
}
