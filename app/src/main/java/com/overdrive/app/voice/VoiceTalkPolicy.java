package com.overdrive.app.voice;

import androidx.annotation.Nullable;

import com.overdrive.rails.bar.VoiceTalk;

/**
 * The rules of the launcher's talk buttons ({@link VoiceTalkLink}), apart from Android so they are tested on the JVM:
 * what a press does, how often the level goes, and who watches it.
 */
public final class VoiceTalkPolicy {

    private VoiceTalkPolicy() {
    }

    /**
     * What a press does with the assistant [enabled] and in [talkState] ({@link VoiceTalk}), with a phone call on
     * ([call]) or BYD's camera view up ([camera]): a press during a turn ends it, as the steering-wheel key's does,
     * whatever else holds; otherwise it starts one only when nothing says why not. A {@link VoiceTalk} TALK_* code.
     */
    public static int decide(boolean enabled, int talkState, boolean call, boolean camera) {
        if (!enabled) return VoiceTalk.TALK_OFF;
        if (VoiceTalk.inTurn(talkState)) return VoiceTalk.TALK_ENDED;
        if (call) return VoiceTalk.TALK_NOT_NOW_CALL;
        if (camera) return VoiceTalk.TALK_NOT_NOW_CAMERA;
        if (talkState != VoiceTalk.IDLE) return VoiceTalk.TALK_UNAVAILABLE;
        return VoiceTalk.TALK_STARTED;
    }

    /**
     * Paces the level to a watching launcher: at most once every {@link VoiceTalk#LEVEL_MIN_INTERVAL_MS}, and a code
     * already sent only again after {@link #REPEAT_MS} (a new turn's first level). Any thread.
     */
    public static final class LevelGate {
        static final long REPEAT_MS = 1000;
        private long lastAt;
        private int lastCode = -1;

        /** The code to send now for [level] at [nowMs], or -1 for none. */
        public synchronized int next(long nowMs, float level) {
            int code = VoiceTalk.levelCode(level);
            if (lastCode >= 0) {
                long since = nowMs - lastAt;
                if (since < VoiceTalk.LEVEL_MIN_INTERVAL_MS) return -1;
                if (code == lastCode && since < REPEAT_MS) return -1;
            }
            lastAt = nowMs;
            lastCode = code;
            return code;
        }

        /** Nothing sent yet: the next level goes at once. */
        public synchronized void reset() {
            lastCode = -1;
        }
    }

    /** Sends to a watcher; any failure means it is gone. */
    public interface Sender<T> {
        void send(T to) throws Exception;
    }

    /** The one launcher that watches, forgotten when a send to it fails (its process died). Any thread. */
    public static final class Watch<T> {
        @Nullable private T held;

        public synchronized void set(@Nullable T to) {
            held = to;
        }

        /** [to] stops watching; another watcher stays. */
        public synchronized void clear(@Nullable T to) {
            if (to != null && to.equals(held)) held = null;
        }

        @Nullable
        public synchronized T get() {
            return held;
        }

        /** Sends to the watcher through [sender]: false when none watches, or the send failed (then none does). */
        public boolean send(Sender<T> sender) {
            T to = get();
            if (to == null) return false;
            try {
                sender.send(to);
                return true;
            } catch (Exception gone) {
                clear(to);
                return false;
            }
        }
    }
}
