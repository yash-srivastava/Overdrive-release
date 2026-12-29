package com.overdrive.app.overlay;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.rails.bar.HomeStatus;

/**
 * What each segment of the status pill shows (REC, MIC, CLIP, TRIP), from the poll's state: whether it shows, its
 * icon, its label and its colour. Pure, so the floating pill and the OverDrive home's chips ({@link HomeStatus}) read
 * the same rules, and the rules are tested on the JVM. Inputs are the service's fields as updateUI reads them.
 */
public final class StatusPillModel {
    /** The main app's pages a tap on the home's MIC chip opens (navigate_to names): why the microphone is open. */
    public static final String PAGE_RECORDINGS = "recordings";
    /** The voice assistant's settings: the Assistant page's Provider tab, at its card. */
    public static final String PAGE_VOICE = "assistant_voice";
    /** Settings → Status overlay, whose Remote communication card has the web console's cabin listener. */
    public static final String PAGE_LISTENER = "remote_communication";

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
        /** The cabin microphone capture is running for recording (its audio goes with the video). */
        public boolean capturing;
        /** A capture start failed recently. */
        public boolean audioFailedRecently;
        /** The web console's cabin listener has the microphone: its capture is running. */
        public boolean listenerCapturing;
        /** The voice assistant's capture is running: its wake word listens, or a pressed turn hears. */
        public boolean voiceCapturing;
        /** The voice assistant is in a turn, from its wake word (or a press) until it ends: it hears a command. */
        public boolean voiceHearing;
        public boolean replayConfigured;
        /** idle, recording, saved or failed. */
        @NonNull public String replay = "idle";
        public boolean tripEnabled;
        public boolean tripActive;
        /** Wireless-pad chip (home only): off by default. */
        public boolean wirelessVisible;
        /** Left pad state known (raw != UNAVAILABLE); on means raw == 1. */
        public boolean wirelessLeftKnown;
        public boolean wirelessLeftOn;
        public boolean wirelessRightKnown;
        public boolean wirelessRightOn;
        /** The voice assistant as the launcher's talk buttons show it ({@link com.overdrive.rails.bar.VoiceTalk}). */
        public int voiceTalk = com.overdrive.rails.bar.VoiceTalk.NONE;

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
            c.listenerCapturing = listenerCapturing;
            c.voiceCapturing = voiceCapturing;
            c.voiceHearing = voiceHearing;
            c.replayConfigured = replayConfigured;
            c.replay = replay;
            c.tripEnabled = tripEnabled;
            c.tripActive = tripActive;
            c.wirelessVisible = wirelessVisible;
            c.wirelessLeftKnown = wirelessLeftKnown;
            c.wirelessLeftOn = wirelessLeftOn;
            c.wirelessRightKnown = wirelessRightKnown;
            c.wirelessRightOn = wirelessRightOn;
            c.voiceTalk = voiceTalk;
            return c;
        }
    }

    public final boolean recShown;
    public final boolean recIconActive;
    @NonNull public final RecLabel recLabel;
    @NonNull public final Tone recTone;
    public final boolean micShown;
    public final boolean micIconActive;
    /** A capture runs for one of the MIC segment's reasons: the microphone is open, so its icon never reads as off. */
    public final boolean micOpen;
    @NonNull public final Tone micTone;
    /** The page a tap on the home's MIC chip opens: why the microphone is open ({@link #PAGE_RECORDINGS} …). */
    @Nullable public final String micTarget;
    public final boolean clipShown;
    @NonNull public final ClipIcon clipIcon;
    @NonNull public final Tone clipTone;
    public final boolean tripShown;
    public final boolean tripIconActive;
    @NonNull public final Tone tripTone;
    /** Wireless-pad chip shows; {@link #padStates} is {@link HomeStatus#PAD_LEFT}/{@link HomeStatus#PAD_RIGHT}. */
    public final boolean padShown;
    public final int padStates;
    @NonNull public final Tone padTone;
    /** The launcher's talk buttons' state ({@link com.overdrive.rails.bar.VoiceTalk}), which the home's chips carry. */
    public final int talk;

    private StatusPillModel(boolean recShown, boolean recIconActive, RecLabel recLabel, Tone recTone,
                            boolean micShown, boolean micIconActive, boolean micOpen, Tone micTone,
                            String micTarget,
                            boolean clipShown, ClipIcon clipIcon, Tone clipTone,
                            boolean tripShown, boolean tripIconActive, Tone tripTone, int talk,
                            boolean padShown, int padStates, Tone padTone) {
        this.recShown = recShown;
        this.recIconActive = recIconActive;
        this.recLabel = recLabel;
        this.recTone = recTone;
        this.micShown = micShown;
        this.micIconActive = micIconActive;
        this.micOpen = micOpen;
        this.micTone = micTone;
        this.micTarget = micTarget;
        this.clipShown = clipShown;
        this.clipIcon = clipIcon;
        this.clipTone = clipTone;
        this.tripShown = tripShown;
        this.tripIconActive = tripIconActive;
        this.tripTone = tripTone;
        this.talk = talk;
        this.padShown = padShown;
        this.padStates = padStates;
        this.padTone = padTone;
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

        // MIC, with the camera segment on: whenever OverDrive's microphone is open, for any reason, and while recording
        // with cabin audio is set (audio on and a mode set) even when its capture isn't running. One segment, the
        // strongest state of its reasons: green while the audio is heard or kept (a clip saves it, the web console's
        // listener streams it, the voice assistant hears a command), red when the recording's capture failed, amber
        // while that capture runs without a clip being written (or waits), grey while only the wake word listens.
        boolean cabinAudio = in.audioEnabled && recConfigured;
        boolean micShown = in.cameraVisible && (cabinAudio || in.listenerCapturing || in.voiceCapturing);
        Tone micTone = Tone.OFF;
        if (cabinAudio) {
            boolean wantCapture = in.audioEnabled && in.daemonReachable && in.accOn
                    && ("CONTINUOUS".equals(in.mode) || "DRIVE_MODE".equals(in.mode)
                    || "PROXIMITY_GUARD".equals(in.mode));
            if (in.capturing && in.isRecording && !in.wedged) {
                micTone = Tone.LIVE;
            } else if (wantCapture && !in.capturing && in.audioFailedRecently) {
                micTone = Tone.FAULT;
            } else {
                // capturing but not saved yet, or armed: the cabin may be listened to without a clip being written
                micTone = Tone.ARMED;
            }
        }
        if (in.listenerCapturing) micTone = stronger(micTone, Tone.LIVE);
        // never green unless the assistant's capture runs: a turn without audio hears nothing
        if (in.voiceCapturing && in.voiceHearing) micTone = stronger(micTone, Tone.LIVE);
        boolean micIconActive = micTone == Tone.LIVE;
        boolean micOpen = in.capturing || in.listenerCapturing || in.voiceCapturing;
        // a tap opens the reason's page: the recordings while recording with cabin audio is set (as it always has),
        // else the listener's settings, else the voice assistant's
        String micTarget = !micShown ? null
                : cabinAudio ? PAGE_RECORDINGS : in.listenerCapturing ? PAGE_LISTENER : PAGE_VOICE;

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
        int padStates = (in.wirelessLeftKnown && in.wirelessLeftOn ? HomeStatus.PAD_LEFT : 0)
                | (in.wirelessRightKnown && in.wirelessRightOn ? HomeStatus.PAD_RIGHT : 0);
        boolean padShown = in.wirelessVisible && (in.wirelessLeftKnown || in.wirelessRightKnown);
        return new StatusPillModel(recShown, recIconActive, recLabel, recTone,
                micShown, micIconActive, micOpen, micTone, micTarget,
                clipShown, clipIcon, clipTone,
                tripShown, in.tripActive, in.tripActive ? Tone.LIVE : Tone.FAULT, in.voiceTalk,
                padShown, padStates, padStates != 0 ? Tone.LIVE : Tone.OFF);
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

    /** The stronger of two MIC states: green (heard or kept), then red, amber and grey. */
    @NonNull
    private static Tone stronger(@NonNull Tone a, @NonNull Tone b) {
        return micRank(b) > micRank(a) ? b : a;
    }

    private static int micRank(@NonNull Tone t) {
        switch (t) {
            case LIVE: return 3;
            case FAULT: return 2;
            case ARMED: return 1;
            default: return 0;
        }
    }

    /** True when at least one segment shows. */
    public boolean anyShown() {
        return recShown || micShown || clipShown || tripShown || padShown;
    }

    /** Labels in the app's language for the home's chips: REC's three, then MIC, CLIP and TRIP. */
    public static final class Labels {
        @NonNull public final String off, rec, prox, mic, clip, trip, pad;

        public Labels(@NonNull String off, @NonNull String rec, @NonNull String prox,
                      @NonNull String mic, @NonNull String clip, @NonNull String trip) {
            this(off, rec, prox, mic, clip, trip, "PAD");
        }

        public Labels(@NonNull String off, @NonNull String rec, @NonNull String prox,
                      @NonNull String mic, @NonNull String clip, @NonNull String trip, @NonNull String pad) {
            this.off = off;
            this.rec = rec;
            this.prox = prox;
            this.mic = mic;
            this.clip = clip;
            this.trip = trip;
            this.pad = pad;
        }
    }

    /**
     * The OverDrive home's chips: the segments that show, in the pill's order (REC, MIC, CLIP, TRIP); the MIC chip names
     * the page a tap opens ({@link #micTarget}), the others leave it to the home. The talk state ({@link #talk}) goes
     * with them, chip or not.
     */
    @NonNull
    public HomeStatus homeStatus(@NonNull Labels labels) {
        int[] kinds = new int[5];
        int[] tones = new int[5];
        String[] text = new String[5];
        String[] targets = new String[5];
        int[] pads = new int[5];
        int n = 0;
        if (recShown) {
            kinds[n] = HomeStatus.KIND_REC;
            tones[n] = tone(recTone);
            text[n++] = recLabel == RecLabel.OFF ? labels.off : recLabel == RecLabel.PROX ? labels.prox : labels.rec;
        }
        if (micShown) {
            kinds[n] = HomeStatus.KIND_MIC;
            tones[n] = tone(micTone);
            targets[n] = micTarget;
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
        if (padShown) {
            kinds[n] = HomeStatus.KIND_PAD;
            tones[n] = tone(padTone);
            pads[n] = padStates;
            text[n++] = labels.pad;
        }
        return HomeStatus.of(java.util.Arrays.copyOf(kinds, n), java.util.Arrays.copyOf(tones, n),
                java.util.Arrays.copyOf(text, n), java.util.Arrays.copyOf(targets, n), talk,
                java.util.Arrays.copyOf(pads, n));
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
