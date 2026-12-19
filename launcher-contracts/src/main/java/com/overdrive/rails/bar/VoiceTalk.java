package com.overdrive.rails.bar;

import androidx.annotation.NonNull;

/**
 * The voice assistant's talk buttons on the launcher (contract {@link #VERSION}): what they show and the link a press
 * goes through. Both ride the main app's status chips ({@link BarContract#ACTION_HOME_STATUS}, sent on every change):
 * the state is {@link HomeStatus#voice()} ({@link #EXTRA_VOICE}), and {@link #EXTRA_VOICE_LINK} is a Messenger in the
 * main app's process, whose binder dies with it.
 *
 * <p>On the link the launcher sends {@link #MSG_TALK} for a press (a turn starts, or the one running ends as the engine
 * allows; the answer comes back on {@link #MSG_TALK_RESULT}) and {@link #MSG_WATCH} while one of its talk buttons is
 * on screen; the main app then sends the microphone's level ({@link #MSG_LEVEL}) while a turn listens, at most once
 * every {@link #LEVEL_MIN_INTERVAL_MS}, and nothing else, until {@link #MSG_UNWATCH} or the launcher's process dies.
 * Only a caller signed like the main app (or the official launcher) is heard.
 *
 * <p>An older main app sends neither extra: the launcher's buttons then say the assistant can't be reached from here.
 * An older launcher ignores both. Codes are only ever added.
 */
public final class VoiceTalk {
    /** Contract version. 1: the states, the link and its messages. */
    public static final int VERSION = 1;

    // ── States ({@link HomeStatus#voice()}) ─────────────────────────────────────────────────────────────────────
    /** No word: a main app older than this contract, or none running. */
    public static final int NONE = 0;
    /** The assistant is off in the main app's settings (or a hidden Service Mode visit runs). */
    public static final int OFF = 1;
    /** On, but it can't listen now: the car is off, core doesn't answer, or its engine stopped. */
    public static final int UNAVAILABLE = 2;
    /** Ready: a press starts a turn (the wake word may listen meanwhile). */
    public static final int IDLE = 3;
    /** A turn hears the driver. */
    public static final int LISTENING = 4;
    /** A turn works on what it heard. */
    public static final int THINKING = 5;
    /** A turn answers: a reply, a prompt or a confirmation. */
    public static final int SPEAKING = 6;

    // ── A press's answer ({@link #MSG_TALK_RESULT} arg1) ─────────────────────────────────────────────────────────
    public static final int TALK_STARTED = 0;
    /** The press came during a turn: it ended, or cancelled, or stopped the reply, as the engine allows. */
    public static final int TALK_ENDED = 1;
    public static final int TALK_OFF = 2;
    public static final int TALK_UNAVAILABLE = 3;
    /** A phone call has the cabin's audio. */
    public static final int TALK_NOT_NOW_CALL = 4;
    /** BYD's camera view (or R) holds the screen. */
    public static final int TALK_NOT_NOW_CAMERA = 5;
    /** The caller isn't signed like the main app. */
    public static final int TALK_REFUSED = 6;

    // ── Messages on the link ─────────────────────────────────────────────────────────────────────────────────────
    /** Launcher to main app: a press. arg1 the request's id, arg2 the launcher's {@link #VERSION}; replyTo answers. */
    public static final int MSG_TALK = 1;
    /** Launcher to main app: replyTo watches (a talk button shows); arg2 the launcher's {@link #VERSION}. */
    public static final int MSG_WATCH = 2;
    /** Launcher to main app: replyTo no longer watches. */
    public static final int MSG_UNWATCH = 3;
    /** Main app to launcher: arg1 a TALK_* answer, arg2 the request's id. */
    public static final int MSG_TALK_RESULT = 11;
    /** Main app to launcher: arg1 the microphone's level, 0..{@link #LEVEL_MAX}, while a turn listens. */
    public static final int MSG_LEVEL = 12;

    /** {@link BarContract#ACTION_HOME_STATUS}: the state, an int; left out when there is none. */
    public static final String EXTRA_VOICE = "com.overdrive.app.extra.STATUS_VOICE";
    /** {@link BarContract#ACTION_HOME_STATUS}: the link, a Messenger; left out when there is no state. */
    public static final String EXTRA_VOICE_LINK = "com.overdrive.app.extra.STATUS_VOICE_LINK";

    public static final int LEVEL_MAX = 255;
    /** The level goes at most this often: about 15 times a second. */
    public static final long LEVEL_MIN_INTERVAL_MS = 67;

    private VoiceTalk() {}

    /** Whether [state] is one this contract defines (NONE isn't a state, only its absence). */
    public static boolean known(int state) {
        return state >= OFF && state <= SPEAKING;
    }

    /** A turn runs: listening, thinking or speaking. */
    public static boolean inTurn(int state) {
        return state >= LISTENING && state <= SPEAKING;
    }

    /** The level [level] (0..1) as it travels: 0..{@link #LEVEL_MAX}; anything else is clamped, NaN is 0. */
    public static int levelCode(float level) {
        if (!(level > 0f)) return 0;
        if (level >= 1f) return LEVEL_MAX;
        return Math.round(level * LEVEL_MAX);
    }

    /** A travelling level back as 0..1. */
    public static float level(int code) {
        if (code <= 0) return 0f;
        if (code >= LEVEL_MAX) return 1f;
        return code / (float) LEVEL_MAX;
    }

    /** A short English name of a state, for logs. */
    @NonNull
    public static String name(int state) {
        switch (state) {
            case NONE: return "none";
            case OFF: return "off";
            case UNAVAILABLE: return "unavailable";
            case IDLE: return "idle";
            case LISTENING: return "listening";
            case THINKING: return "thinking";
            case SPEAKING: return "speaking";
            default: return "state-" + state;
        }
    }
}
