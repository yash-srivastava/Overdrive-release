package com.overdrive.app.overlay;

import androidx.annotation.NonNull;

import com.overdrive.rails.bar.HomeStatus;

/**
 * What each segment of the status pill shows (REC, MIC, CLIP, TRIP), from the poll's state: whether it shows, its
 * icon, its label and its colour. Pure, so the floating pill and the OverDrive home's chips ({@link HomeStatus}) read
 * the same rules, and the rules are tested on the JVM. Inputs are the service's fields as updateUI reads them.
 */
public final class StatusPillModel {
    /** The segment's colour: the pill's status tokens. */
    public enum Tone { OFF, LIVE, ARMED, FAULT, SAVED }

    /** REC's label: the mode. */
    public enum RecLabel { OFF, REC, PROX }

    /** The CLIP segment's icon. */
    public enum ClipIcon { IDLE, RECORDING, SAVED }

    /** The poll's state. Plain fields: build one, set what is known, then {@link #of}. */
    public static final class Input {
        public boolean cameraVisible = true;
        public boolean tripVisible = true;
        public boolean replayVisible = true;
        /** The action bar is open (it keeps the REC anchor even with the camera segment off). */
        public boolean actionBarOpen;
        @NonNull public String mode = "NONE";
        public boolean isRecording;
        public boolean modeActive;
        public boolean pipelineRunning;
        public boolean wedged;
        public boolean accOn;
        @NonNull public String gear = "P";
        public boolean daemonReachable;
        public boolean audioEnabled;
        /** The cabin microphone capture is running. */
        public boolean capturing;
        /** A capture start failed recently. */
        public boolean audioFailedRecently;
        public boolean replayConfigured;
        /** idle, recording, saved or failed. */
        @NonNull public String replay = "idle";
        public boolean tripEnabled;
        public boolean tripActive;

        /** A copy with every field. */
        @NonNull
        public Input copy() {
            Input c = new Input();
            c.cameraVisible = cameraVisible;
            c.tripVisible = tripVisible;
            c.replayVisible = replayVisible;
            c.actionBarOpen = actionBarOpen;
            c.mode = mode;
            c.isRecording = isRecording;
            c.modeActive = modeActive;
            c.pipelineRunning = pipelineRunning;
            c.wedged = wedged;
            c.accOn = accOn;
            c.gear = gear;
            c.daemonReachable = daemonReachable;
            c.audioEnabled = audioEnabled;
            c.capturing = capturing;
            c.audioFailedRecently = audioFailedRecently;
            c.replayConfigured = replayConfigured;
            c.replay = replay;
            c.tripEnabled = tripEnabled;
            c.tripActive = tripActive;
            return c;
        }
    }

    public final boolean recShown;
    public final boolean recIconActive;
    @NonNull public final RecLabel recLabel;
    @NonNull public final Tone recTone;
    public final boolean micShown;
    public final boolean micIconActive;
    @NonNull public final Tone micTone;
    public final boolean clipShown;
    @NonNull public final ClipIcon clipIcon;
    @NonNull public final Tone clipTone;
    public final boolean tripShown;
    public final boolean tripIconActive;
    @NonNull public final Tone tripTone;

    private StatusPillModel(boolean recShown, boolean recIconActive, RecLabel recLabel, Tone recTone,
                            boolean micShown, boolean micIconActive, Tone micTone,
                            boolean clipShown, ClipIcon clipIcon, Tone clipTone,
                            boolean tripShown, boolean tripIconActive, Tone tripTone) {
        this.recShown = recShown;
        this.recIconActive = recIconActive;
        this.recLabel = recLabel;
        this.recTone = recTone;
        this.micShown = micShown;
        this.micIconActive = micIconActive;
        this.micTone = micTone;
        this.clipShown = clipShown;
        this.clipIcon = clipIcon;
        this.clipTone = clipTone;
        this.tripShown = tripShown;
        this.tripIconActive = tripIconActive;
        this.tripTone = tripTone;
    }

    /** A recording mode is set (not off, and known). */
    public static boolean recConfigured(@NonNull String mode) {
        return !"NONE".equals(mode) && !"UNKNOWN".equals(mode);
    }

    /**
     * Whether recording should be running now: CONTINUOUS whenever ACC is on; DRIVE_MODE in D, S, M or N (R never
     * starts it, #1802); PROXIMITY_GUARD in every gear but P.
     */
    public static boolean shouldRecord(boolean accOn, @NonNull String mode, @NonNull String gear) {
        if (!accOn) return false;
        switch (mode) {
            case "CONTINUOUS":
                return true;
            case "DRIVE_MODE":
                return isDrivingGear(gear) && !"R".equals(gear);
            case "PROXIMITY_GUARD":
                return !"P".equals(gear);
            default:
                return false;
        }
    }

    /** D, R, S, M or N: not P. N counts, since BYD's Auto Hold reports N while stopped at lights. */
    public static boolean isDrivingGear(@NonNull String gear) {
        return "D".equals(gear) || "R".equals(gear) || "S".equals(gear) || "M".equals(gear) || "N".equals(gear);
    }

    @NonNull
    public static StatusPillModel of(@NonNull Input in) {
        boolean recConfigured = recConfigured(in.mode);
        boolean keepAlive = in.actionBarOpen && in.cameraVisible;

        // REC: while the camera segment is on it always shows (it is the only way to the mode chips).
        boolean recShown = in.cameraVisible || keepAlive;
        boolean proximity = "PROXIMITY_GUARD".equals(in.mode);
        // The daemon's modeActive covers the deferred-record window, but never a wedged encoder.
        boolean deferredActive = !proximity && in.modeActive && in.pipelineRunning && !in.wedged;
        boolean live = (in.isRecording && !in.wedged) || deferredActive;
        boolean recIconActive = false;
        RecLabel recLabel = RecLabel.REC;
        Tone recTone;
        if (!recConfigured) {
            recLabel = RecLabel.OFF;
            recTone = Tone.OFF;
        } else if (live) {
            recIconActive = true;
            recLabel = proximity ? RecLabel.PROX : RecLabel.REC;
            recTone = Tone.LIVE;
        } else if (proximity) {
            // armed and waiting for the radar: the normal state for most of a drive
            recLabel = RecLabel.PROX;
            recTone = Tone.ARMED;
        } else if (shouldRecord(in.accOn, in.mode, in.gear)) {
            recTone = Tone.FAULT;
        } else {
            // standby, e.g. drive mode in P
            recTone = Tone.OFF;
        }

        // MIC: with audio on, a mode set and the camera segment on.
        boolean micShown = in.audioEnabled && recConfigured && in.cameraVisible;
        boolean wantCapture = in.audioEnabled && in.daemonReachable && in.accOn
                && ("CONTINUOUS".equals(in.mode) || "DRIVE_MODE".equals(in.mode) || "PROXIMITY_GUARD".equals(in.mode));
        boolean micIconActive = false;
        Tone micTone;
        if (in.capturing && in.isRecording && !in.wedged) {
            micIconActive = true;
            micTone = Tone.LIVE;
        } else if (wantCapture && !in.capturing && in.audioFailedRecently) {
            micTone = Tone.FAULT;
        } else {
            // capturing but not saved yet, or armed: the cabin may be listened to without a clip being written
            micTone = Tone.ARMED;
        }

        // CLIP: only when a replay binding or automation exists.
        boolean clipShown = in.replayConfigured && in.cameraVisible && in.replayVisible;
        ClipIcon clipIcon;
        Tone clipTone;
        switch (in.replay) {
            case "recording":
                clipIcon = ClipIcon.RECORDING;
                clipTone = Tone.LIVE;
                break;
            case "saved":
                clipIcon = ClipIcon.SAVED;
                clipTone = Tone.SAVED;
                break;
            case "failed":
                clipIcon = ClipIcon.IDLE;
                clipTone = Tone.FAULT;
                break;
            default:
                clipIcon = ClipIcon.IDLE;
                clipTone = Tone.OFF;
                break;
        }

        boolean tripShown = in.tripEnabled && in.tripVisible;
        return new StatusPillModel(recShown, recIconActive, recLabel, recTone,
                micShown, micIconActive, micTone,
                clipShown, clipIcon, clipTone,
                tripShown, in.tripActive, in.tripActive ? Tone.LIVE : Tone.FAULT);
    }

    /**
     * The segments OverDrive's home shows as chips for [in]. Its header always has the camera group (REC, with the
     * microphone and clip by their own rules): Settings → Status overlay's camera switch is the floating pill's, over
     * other apps (the home's recording panel turns it on and off, and the REC chip is the way into that panel). The
     * clip and trip switches apply as they do over other apps.
     */
    @NonNull
    public static StatusPillModel home(@NonNull Input in) {
        Input h = in.copy();
        h.cameraVisible = true;
        return of(h);
    }

    /** True when at least one segment shows. */
    public boolean anyShown() {
        return recShown || micShown || clipShown || tripShown;
    }

    /** Labels in the app's language for the home's chips: REC's three, then MIC, CLIP and TRIP. */
    public static final class Labels {
        @NonNull public final String off, rec, prox, mic, clip, trip;

        public Labels(@NonNull String off, @NonNull String rec, @NonNull String prox,
                      @NonNull String mic, @NonNull String clip, @NonNull String trip) {
            this.off = off;
            this.rec = rec;
            this.prox = prox;
            this.mic = mic;
            this.clip = clip;
            this.trip = trip;
        }
    }

    /** The OverDrive home's chips: the segments that show, in the pill's order (REC, MIC, CLIP, TRIP). */
    @NonNull
    public HomeStatus homeStatus(@NonNull Labels labels) {
        int[] kinds = new int[4];
        int[] tones = new int[4];
        String[] text = new String[4];
        int n = 0;
        if (recShown) {
            kinds[n] = HomeStatus.KIND_REC;
            tones[n] = tone(recTone);
            text[n++] = recLabel == RecLabel.OFF ? labels.off : recLabel == RecLabel.PROX ? labels.prox : labels.rec;
        }
        if (micShown) {
            kinds[n] = HomeStatus.KIND_MIC;
            tones[n] = tone(micTone);
            text[n++] = labels.mic;
        }
        if (clipShown) {
            kinds[n] = HomeStatus.KIND_CLIP;
            tones[n] = tone(clipTone);
            text[n++] = labels.clip;
        }
        if (tripShown) {
            kinds[n] = HomeStatus.KIND_TRIP;
            tones[n] = tone(tripTone);
            text[n++] = labels.trip;
        }
        return HomeStatus.of(java.util.Arrays.copyOf(kinds, n), java.util.Arrays.copyOf(tones, n),
                java.util.Arrays.copyOf(text, n));
    }

    private static int tone(@NonNull Tone t) {
        switch (t) {
            case LIVE: return HomeStatus.TONE_LIVE;
            case ARMED: return HomeStatus.TONE_ARMED;
            case FAULT: return HomeStatus.TONE_FAULT;
            case SAVED: return HomeStatus.TONE_SAVED;
            default: return HomeStatus.TONE_OFF;
        }
    }
}
