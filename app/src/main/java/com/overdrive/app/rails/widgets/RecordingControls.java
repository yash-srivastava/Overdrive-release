package com.overdrive.app.rails.widgets;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.overlay.StatusPillModel;
import com.overdrive.rails.CommandResult;
import com.overdrive.rails.widgets.WidgetsContract;
import com.overdrive.rails.widgets.WidgetsState;

import org.json.JSONObject;

/**
 * The widgets extension's dashcam recording (WidgetsState.SECTION_RECORDING, WidgetsContract.ACTION_RECORDING_MODE
 * and ACTION_STATUS_OVERLAY): the recording mode and what it does now, by the floating status pill's own rules
 * ({@link StatusPillModel}), and the pill's two controls through the paths the pill uses: its mode chips'
 * setRecordingMode (the daemon's {@code CameraDaemon.setRecordingMode}, as the TCP command and
 * {@code POST /api/recording/mode} run it) and Settings → Status overlay's switches
 * ({@code UnifiedConfigManager.setStatusOverlay}). Both are core's own settings, so they run for real under the debug
 * car too. {@link Core} is the daemon's side, so the rules are tested on the JVM.
 */
final class RecordingControls {
    private RecordingControls() {}

    /** The daemon's recording and settings. */
    interface Core {
        /** False while the daemon has no recording manager (it is starting, or failed to). */
        boolean recordingAvailable();

        /** The recording mode (WidgetsContract.REC_MODE_*). */
        @NonNull
        String mode();

        boolean isRecording();

        boolean modeActive();

        boolean pipelineRunning();

        boolean wedged();

        boolean accOn();

        /** "P", "R", "N", "D", "M" or "S". */
        @NonNull
        String gear();

        /** The pill's mode chips' path: sets the mode and returns once core has taken it. */
        void setMode(@NonNull String mode);

        /** Settings → Status overlay's switch [key]: the saved value, true when never set (the pill's default). */
        boolean overlay(@NonNull String key);

        /** Saves switch [key]; false when the settings could not be written. */
        boolean setOverlay(@NonNull String key, boolean on);
    }

    /** An action's end: a CommandResult phase and reason, and an English diagnostic. */
    static final class Outcome {
        final int phase;
        final int reason;
        @NonNull final String why;

        Outcome(int phase, int reason, @NonNull String why) {
            this.phase = phase;
            this.reason = reason;
            this.why = why;
        }

        @NonNull
        @Override
        public String toString() {
            return CommandResult.phaseName(phase) + "/" + reason + " (" + why + ")";
        }
    }

    /** Fills the recording section from [core]. */
    static void fill(@NonNull Core core, @NonNull WidgetsState out) {
        if (core.recordingAvailable()) {
            String mode = core.mode();
            out.recMode = mode;
            out.recStatus = status(mode, core.isRecording(), core.modeActive(), core.pipelineRunning(), core.wedged(),
                    core.accOn(), core.gear());
        } else {
            out.recMode = null;
            out.recStatus = WidgetsState.UNKNOWN;
        }
        out.overlayCamera = core.overlay(WidgetsContract.OVERLAY_CAMERA) ? WidgetsState.YES : WidgetsState.NO;
        out.overlayReplay = core.overlay(WidgetsContract.OVERLAY_REPLAY) ? WidgetsState.YES : WidgetsState.NO;
        out.overlayTrip = core.overlay(WidgetsContract.OVERLAY_TRIP) ? WidgetsState.YES : WidgetsState.NO;
    }

    /**
     * What [mode] does now (WidgetsState.REC_*), from the state the floating pill reads in /status and by its rules: a
     * mode that isn't set is off; with the car off a set mode waits for it (a Sentry recording then is not this
     * mode's); else the pill's REC colour: green recording, amber Proximity Guard armed, red a fault, grey standby.
     */
    static int status(@NonNull String mode, boolean isRecording, boolean modeActive, boolean pipelineRunning,
                      boolean wedged, boolean accOn, @NonNull String gear) {
        if (!StatusPillModel.recConfigured(mode)) return WidgetsState.REC_OFF;
        if (!accOn) return WidgetsState.REC_STANDBY;
        StatusPillModel.Input in = new StatusPillModel.Input();
        in.mode = mode;
        in.isRecording = isRecording;
        in.modeActive = modeActive;
        in.pipelineRunning = pipelineRunning;
        in.wedged = wedged;
        in.accOn = true;
        in.gear = gear;
        in.daemonReachable = true;
        switch (StatusPillModel.of(in).recTone) {
            case LIVE: return WidgetsState.REC_RECORDING;
            case ARMED: return WidgetsState.REC_ARMED;
            case FAULT: return WidgetsState.REC_FAULT;
            default: return WidgetsState.REC_STANDBY;
        }
    }

    /** Whether [action] is one of these with valid arguments. */
    static boolean handles(int action) {
        return action == WidgetsContract.ACTION_RECORDING_MODE || action == WidgetsContract.ACTION_STATUS_OVERLAY;
    }

    static boolean valid(int action, int arg, @Nullable String text) {
        switch (action) {
            case WidgetsContract.ACTION_RECORDING_MODE:
                return WidgetsContract.validRecordingMode(text);
            case WidgetsContract.ACTION_STATUS_OVERLAY:
                return (arg == 0 || arg == 1) && WidgetsContract.validOverlaySwitch(text);
            default:
                return false;
        }
    }

    /** Carries out [action] (already {@link #valid}) on [core]: confirmed only once the change reads back. */
    @NonNull
    static Outcome run(@NonNull Core core, int action, int arg, @NonNull String text) {
        switch (action) {
            case WidgetsContract.ACTION_RECORDING_MODE: {
                if (!core.recordingAvailable()) {
                    return new Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_UNSUPPORTED,
                            "no recording manager");
                }
                core.setMode(text);
                String now = core.mode();
                return text.equals(now)
                        ? new Outcome(CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK, "mode " + now)
                        : new Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_FAILED,
                                "the mode reads " + now);
            }
            case WidgetsContract.ACTION_STATUS_OVERLAY: {
                boolean on = arg == 1;
                if (!core.setOverlay(text, on)) {
                    return new Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_FAILED,
                            "the settings could not be saved");
                }
                return core.overlay(text) == on
                        ? new Outcome(CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK, "saved")
                        : new Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_FAILED,
                                "the setting did not change");
            }
            default:
                return new Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_UNSUPPORTED, "unknown action");
        }
    }

    /** The daemon's side. */
    static final Core DAEMON = new Core() {
        @Nullable
        private com.overdrive.app.recording.RecordingModeManager rmm() {
            return com.overdrive.app.daemon.CameraDaemon.getRecordingModeManager();
        }

        @Nullable
        private com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline() {
            return com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
        }

        @Override
        public boolean recordingAvailable() {
            return rmm() != null;
        }

        @NonNull
        @Override
        public String mode() {
            com.overdrive.app.recording.RecordingModeManager m = rmm();
            return m != null ? m.getCurrentMode().name() : WidgetsContract.REC_MODE_NONE;
        }

        @Override
        public boolean isRecording() {
            com.overdrive.app.surveillance.GpuSurveillancePipeline p = pipeline();
            return p != null && p.isRecording();
        }

        @Override
        public boolean modeActive() {
            com.overdrive.app.recording.RecordingModeManager m = rmm();
            return m != null && m.isModeActive();
        }

        @Override
        public boolean pipelineRunning() {
            com.overdrive.app.surveillance.GpuSurveillancePipeline p = pipeline();
            return p != null && p.isRunning();
        }

        @Override
        public boolean wedged() {
            com.overdrive.app.recording.RecordingModeManager m = rmm();
            return m != null && m.isRecordingWedged();
        }

        @Override
        public boolean accOn() {
            com.overdrive.app.recording.RecordingModeManager m = rmm();
            return m != null && m.isAccOn();
        }

        @NonNull
        @Override
        public String gear() {
            com.overdrive.app.recording.RecordingModeManager m = rmm();
            return m != null
                    ? com.overdrive.app.recording.RecordingModeManager.gearToString(m.getCurrentGear()) : "P";
        }

        @Override
        public void setMode(@NonNull String mode) {
            com.overdrive.app.daemon.CameraDaemon.setRecordingMode(mode);
        }

        @Override
        public boolean overlay(@NonNull String key) {
            try {
                return com.overdrive.app.config.UnifiedConfigManager.getStatusOverlay().optBoolean(key, true);
            } catch (Throwable t) {
                return true;
            }
        }

        @Override
        public boolean setOverlay(@NonNull String key, boolean on) {
            try {
                return com.overdrive.app.config.UnifiedConfigManager.setStatusOverlay(
                        new JSONObject().put(key, on));
            } catch (Throwable t) {
                return false;
            }
        }
    };
}
