package com.overdrive.app.voice;

import androidx.annotation.Nullable;

import com.overdrive.app.voice.ui.VoiceOrbView;
import com.overdrive.rails.bar.VoiceTalk;

/**
 * What the launcher's talk buttons show of a turn ({@link VoiceTalk}): its phase as the voice overlay shows it
 * (listening, thinking, speaking; idle once it finishes or hides) and the microphone's level while it listens. The
 * overlay is the one place every turn's look goes through (a wake word, a press, a briefing, a training), so its
 * calls set the phase here, from any thread. The listener hears each change (it must only post); the level sink hears
 * levels only while a turn listens. Process-wide; nothing here runs while no turn does.
 */
public final class VoiceTalkState {

    /** Hears the microphone's level (0..1) while a turn listens, on the thread that measured it: it must not block. */
    public interface LevelSink {
        void onLevel(float level);
    }

    private static volatile int phase = VoiceTalk.IDLE;
    private static volatile float level;
    @Nullable private static volatile Runnable listener;
    @Nullable private static volatile LevelSink sink;
    /** Debug builds' scripted status: OFF, UNAVAILABLE or IDLE stands in for the engine's; -1 the real one. */
    private static volatile int debugAvailability = -1;

    private VoiceTalkState() {
    }

    /** The phase an overlay state shows: what it hears, works on, or answers with (a confirmation or a refusal too). */
    public static int phaseFor(int orbState) {
        switch (orbState) {
            case VoiceOrbView.STATE_LISTENING: return VoiceTalk.LISTENING;
            case VoiceOrbView.STATE_THINKING: return VoiceTalk.THINKING;
            default: return VoiceTalk.SPEAKING;
        }
    }

    /** The overlay shows [orbState] (VoiceOverlay.show). Any thread. */
    public static void shown(int orbState) {
        set(phaseFor(orbState));
    }

    /** The overlay finished its turn, hid or went (VoiceOverlay.finish, hide, release). Any thread. */
    public static void ended() {
        set(VoiceTalk.IDLE);
    }

    /** The microphone's level, 0..1 (VoiceOverlay.setLevel): kept, and handed on while a turn listens. Any thread. */
    public static void level(float value) {
        float l = value > 0f ? Math.min(1f, value) : 0f;
        if (phase != VoiceTalk.LISTENING) return;
        level = l;
        LevelSink s = sink;
        if (s != null) s.onLevel(l);
    }

    /** The phase now: {@link VoiceTalk#IDLE}, LISTENING, THINKING or SPEAKING. */
    public static int phase() {
        return phase;
    }

    /** The level last heard while listening; 0 out of a listening turn. */
    public static float lastLevel() {
        return level;
    }

    /** [l] runs on every change of phase (null: none); on the thread that changed it, so it must only post. */
    public static void setListener(@Nullable Runnable l) {
        listener = l;
    }

    /** [s] hears levels while a turn listens (null: none). */
    public static void setLevelSink(@Nullable LevelSink s) {
        sink = s;
    }

    /**
     * The state the home's chips carry: {@link VoiceTalk#OFF} while the assistant is off, UNAVAILABLE while it can't
     * listen ([ready] false: no engine and none it may start for a press), else the turn's [phase].
     */
    public static int of(boolean enabled, boolean ready, int phase) {
        if (!enabled) return VoiceTalk.OFF;
        if (!ready) return VoiceTalk.UNAVAILABLE;
        return phase;
    }

    /**
     * Debug builds only (StatusOverlayDemoReceiver on an emulator, which has no car): [availability] OFF, UNAVAILABLE
     * or IDLE (ready) stands in for the engine's, the phase still the overlay's; -1 the real one again.
     */
    public static void debugAvailability(int availability) {
        debugAvailability = availability;
    }

    /** The scripted availability, or -1. */
    static int debugAvailability() {
        return debugAvailability;
    }

    /** Tests: the idle phase, no level. */
    static void resetForTest() {
        phase = VoiceTalk.IDLE;
        level = 0f;
    }

    private static void set(int p) {
        if (p == phase) return;
        phase = p;
        if (p != VoiceTalk.LISTENING) level = 0f;
        Runnable l = listener;
        if (l != null) l.run();
    }
}
