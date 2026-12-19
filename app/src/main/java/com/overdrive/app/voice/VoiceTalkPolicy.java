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

    /**
     * The one launcher that watches. Its death is linked as it starts ([Links]) and the link undone as it stops (an
     * UNWATCH, a failed send, another one replacing it), so a home shown and hidden all day keeps one link at most; a
     * watcher that died is forgotten ([clear]) with its link gone already. [start], [stop] and [send] come from the
     * link's own thread, [clear] from a binder thread, [get] from any.
     */
    public static final class Watch<T> {
        /** Links a watcher's death to its clearing, and undoes that. */
        public interface Links<T> {
            /** Links [to]'s death: false when it is dead already. */
            boolean link(T to);

            /** Undoes [to]'s link; [to] may have died meanwhile. */
            void unlink(T to);
        }

        private final Links<T> links;
        @Nullable private T held;

        public Watch() {
            this(new Links<T>() {
                @Override public boolean link(T to) {
                    return true;
                }

                @Override public void unlink(T to) {
                }
            });
        }

        public Watch(Links<T> links) {
            this.links = links;
        }

        /** [to] watches now: true when it is new. The one before it lets go; one dead already never watches. */
        public boolean start(T to) {
            T before;
            synchronized (this) {
                if (to.equals(held)) return false;
                before = held;
                held = to;
            }
            if (before != null) links.unlink(before);
            if (links.link(to)) return true;
            clear(to);
            return false;
        }

        /** [to] stops watching, its link undone; another watcher stays. */
        public void stop(@Nullable T to) {
            synchronized (this) {
                if (to == null || !to.equals(held)) return;
                held = null;
            }
            links.unlink(to);
        }

        /** [to] died: forgotten, its link gone with it; another watcher stays. */
        public synchronized void clear(@Nullable T to) {
            if (to != null && to.equals(held)) held = null;
        }

        @Nullable
        public synchronized T get() {
            return held;
        }

        /** Sends to the watcher through [sender]: false when none watches, or the send failed (then it stops). */
        public boolean send(Sender<T> sender) {
            T to = get();
            if (to == null) return false;
            try {
                sender.send(to);
                return true;
            } catch (Exception gone) {
                stop(to);
                return false;
            }
        }
    }

    /**
     * Who may press and watch: a caller [Check] allows (signed like this app, or the official launcher), asked again on
     * each call, so an app reinstalled under a reused uid is judged afresh; an allowed one is kept [KEEP_MS] (a stream of
     * presses doesn't read the package manager each time), as the rails' caller verifier does. Each refused caller is
     * logged once, [MAX_LOGGED] at most. Any thread.
     */
    public static final class Callers {
        static final long KEEP_MS = 5_000L;
        static final int MAX_LOGGED = 64;

        /** Whether [uid] may use the link: may read the package manager. */
        public interface Check {
            boolean allowed(int uid);
        }

        /** A caller refused for the first time. */
        public interface Refused {
            void log(int uid);
        }

        private final java.util.HashSet<Integer> logged = new java.util.HashSet<>();
        private int keptUid = -1;
        private long keptAt;

        /** Whether [uid] may use the link at [nowMs] (elapsed); no caller (below 0) never may. */
        public synchronized boolean allowed(int uid, long nowMs, Check check, Refused refused) {
            if (uid < 0) return false;
            if (uid == keptUid && nowMs - keptAt < KEEP_MS) return true;
            if (check.allowed(uid)) {
                keptUid = uid;
                keptAt = nowMs;
                return true;
            }
            if (uid == keptUid) keptUid = -1;
            if (logged.size() < MAX_LOGGED && logged.add(uid)) refused.log(uid);
            return false;
        }
    }

    /** A message the link's own thread posted (no sending uid); every one over the link carries its caller's. */
    public static boolean fromInside(int sendingUid) {
        return sendingUid < 0;
    }
}
