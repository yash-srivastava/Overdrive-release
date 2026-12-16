package com.overdrive.app.priority;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * App process: the camera daemon's word on whether OverDrive steps back ({@link ReversePriority},
 * {@link PriorityWord}): its broadcast on every change, and core's /status on each status poll for a broadcast that
 * was missed (the app started meanwhile). Without either (an older daemon, or none) nothing holds, as before.
 */
public final class PriorityClient {

    /** Hears {@link #held} or {@link #reverse} change; on the thread that heard the word. Keep it short. */
    public interface Listener {
        void onPriority(boolean held, boolean reverse);
    }

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    /** The daemon run and the order of its word last taken (LOCK); -1: none. */
    private static long epoch = -1L;
    private static long seq = -1L;
    private static volatile boolean held;
    private static volatile boolean reverse;
    @Nullable private static BroadcastReceiver receiver;

    private PriorityClient() {}

    /** Non-critical work waits now (BYD's camera view, or the ACC-on start-up). Any thread. */
    public static boolean held() {
        return held;
    }

    /** BYD's camera view (or R) is why, or the short hold after it. Any thread. */
    public static boolean reverse() {
        return reverse;
    }

    public static void addListener(Listener l) {
        if (l != null) listeners.addIfAbsent(l);
    }

    public static void removeListener(Listener l) {
        listeners.remove(l);
    }

    /**
     * A word from the daemon: taken when it comes from another daemon run than the last, or later in the same run,
     * so a status read before a broadcast can't undo it. True when {@link #held} or {@link #reverse} changed.
     */
    static boolean apply(long wordEpoch, long wordSeq, boolean wordHeld, boolean wordReverse) {
        boolean changed;
        synchronized (LOCK) {
            if (wordEpoch == epoch && wordSeq <= seq) return false;
            epoch = wordEpoch;
            seq = wordSeq;
            changed = wordHeld != held || wordReverse != reverse;
            held = wordHeld;
            reverse = wordReverse;
        }
        if (changed) tell(wordHeld, wordReverse);
        return changed;
    }

    /**
     * The status poll's copy ({@link PriorityWord#STATUS_KEY}). A status without it (a daemon from before) means
     * nothing holds; null (the daemon unreachable) leaves the last word, which the next status settles.
     */
    public static void fromStatus(@Nullable JSONObject status) {
        if (status == null) return;
        JSONObject p = status.optJSONObject(PriorityWord.STATUS_KEY);
        if (p == null) {
            free();
            return;
        }
        apply(p.optLong(PriorityWord.EXTRA_EPOCH, -1L), p.optLong(PriorityWord.EXTRA_SEQ, -1L),
                p.optBoolean(PriorityWord.EXTRA_HELD, false), p.optBoolean(PriorityWord.EXTRA_REVERSE, false));
    }

    /** No daemon to say otherwise (it is gone, or older): nothing holds. */
    public static void free() {
        boolean changed;
        synchronized (LOCK) {
            epoch = -1L;
            seq = -1L;
            changed = held || reverse;
            held = false;
            reverse = false;
        }
        if (changed) tell(false, false);
    }

    /**
     * Listens for the daemon's broadcast (only the shell daemon may send it) on {@code handler}'s thread. Main thread;
     * once per process (a second call is a no-op until {@link #unregister}).
     */
    public static void register(Context context, Handler handler) {
        synchronized (LOCK) {
            if (receiver != null) return;
            receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent == null || !PriorityWord.ACTION.equals(intent.getAction())) return;
                    apply(intent.getLongExtra(PriorityWord.EXTRA_EPOCH, -1L),
                            intent.getLongExtra(PriorityWord.EXTRA_SEQ, -1L),
                            intent.getBooleanExtra(PriorityWord.EXTRA_HELD, false),
                            intent.getBooleanExtra(PriorityWord.EXTRA_REVERSE, false));
                }
            };
        }
        try {
            context.getApplicationContext().registerReceiver(receiver, new IntentFilter(PriorityWord.ACTION),
                    PriorityWord.SENDER_PERMISSION, handler);
        } catch (Throwable t) {
            synchronized (LOCK) {
                receiver = null;
            }
        }
    }

    public static void unregister(Context context) {
        BroadcastReceiver r;
        synchronized (LOCK) {
            r = receiver;
            receiver = null;
        }
        if (r == null) return;
        try {
            context.getApplicationContext().unregisterReceiver(r);
        } catch (Throwable ignored) {
            // Already gone.
        }
    }

    private static void tell(boolean h, boolean r) {
        for (Listener l : listeners) {
            try {
                l.onPriority(h, r);
            } catch (Throwable ignored) {
                // A listener's failure is its own.
            }
        }
    }

    /** Tests: back to no word heard. */
    static void resetForTest() {
        synchronized (LOCK) {
            epoch = -1L;
            seq = -1L;
            held = false;
            reverse = false;
        }
        listeners.clear();
    }
}
