package com.overdrive.app.server;

import com.overdrive.app.logging.DaemonLogger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Features that take part in Service Mode visits, by name. Before a visit starts each may say why it can't
 * ({@link Participant#refusal()}); every change of the visit is reported to each, once at registration and then on
 * every change, on one ordered background thread and never under ServiceModeManager's lock. Camera daemon.
 */
public final class ServiceModeParticipants {
    private static final String TAG = "ServiceModeParticipants";
    private static final Object LOCK = new Object();
    // Guarded by LOCK. Registration order; re-registering a name keeps its place.
    private static final Map<String, Participant> PARTICIPANTS = new LinkedHashMap<>();
    private static boolean active;
    private static boolean hidden;
    private static boolean dispatched;
    private static ExecutorService worker = newWorker();

    private ServiceModeParticipants() {}

    /** A feature that pauses for a visit or keeps one from starting. */
    public interface Participant {
        /** Why a visit can't start now (shown to the owner), or null when it may. Quick; any thread. */
        default String refusal() {
            return null;
        }

        /** The visit changed: [active] any visit is on, [hidden] it is a "Hide OverDrive" visit. Keep it short. */
        default void onVisitChanged(boolean active, boolean hidden) {}
    }

    /** Adds or replaces the participant [name]; it is told the current state at once. */
    public static void register(String name, Participant participant) {
        if (name == null || name.isEmpty() || participant == null) return;
        final boolean nowActive;
        final boolean nowHidden;
        synchronized (LOCK) {
            PARTICIPANTS.put(name, participant);
            nowActive = active;
            nowHidden = hidden;
            worker.execute(() -> tell(name, participant, nowActive, nowHidden));
        }
    }

    public static void unregister(String name) {
        if (name == null) return;
        synchronized (LOCK) {
            PARTICIPANTS.remove(name);
        }
    }

    /** The first participant's reason not to start, in registration order, or null. A throwing one is skipped. */
    public static String firstRefusal() {
        List<Map.Entry<String, Participant>> snapshot;
        synchronized (LOCK) {
            snapshot = new ArrayList<>(PARTICIPANTS.entrySet());
        }
        for (Map.Entry<String, Participant> entry : snapshot) {
            try {
                String why = entry.getValue().refusal();
                if (why != null && !why.trim().isEmpty()) return why;
            } catch (Throwable error) {
                warn("refusal of " + entry.getKey() + " failed: " + error.getClass().getSimpleName());
            }
        }
        return null;
    }

    /** ServiceModeManager only: report the visit's state; participants hear of changes only. */
    static void dispatch(boolean nowActive, boolean nowHidden) {
        synchronized (LOCK) {
            if (dispatched && active == nowActive && hidden == nowHidden) return;
            dispatched = true;
            active = nowActive;
            hidden = nowHidden;
            List<Map.Entry<String, Participant>> snapshot = new ArrayList<>(PARTICIPANTS.entrySet());
            worker.execute(() -> {
                for (Map.Entry<String, Participant> entry : snapshot) {
                    tell(entry.getKey(), entry.getValue(), nowActive, nowHidden);
                }
            });
        }
    }

    private static void tell(String name, Participant participant, boolean nowActive, boolean nowHidden) {
        try {
            participant.onVisitChanged(nowActive, nowHidden);
        } catch (Throwable error) {
            warn(name + " failed on a visit change: " + error.getClass().getSimpleName());
        }
    }

    private static void warn(String message) {
        try {
            DaemonLogger.getInstance(TAG).warn(message);
        } catch (Throwable ignored) {
            // Logging must never break a visit change (JVM tests have no android.util.Log).
        }
    }

    private static ExecutorService newWorker() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ServiceModeParticipants");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Waits until every call queued so far has run. */
    static void drainForTest() {
        CountDownLatch done = new CountDownLatch(1);
        worker.execute(done::countDown);
        try {
            done.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    static void resetForTest() {
        // Every call queued so far finishes first, as ServiceVisit's reset does. shutdownNow alone does not wait for
        // one the old thread has already taken, which would then reach a participant the next test registers. Outside
        // LOCK: a participant may register or ask for refusals.
        drainForTest();
        synchronized (LOCK) {
            worker.shutdownNow();
            worker = newWorker();
            PARTICIPANTS.clear();
            active = false;
            hidden = false;
            dispatched = false;
        }
    }
}
