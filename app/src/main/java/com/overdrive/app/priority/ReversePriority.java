package com.overdrive.app.priority;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.overdrive.app.foreground.ForegroundTracker;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.GearMonitor;

import org.json.JSONObject;

import java.util.ArrayDeque;

/**
 * Camera daemon: the one place that says when OverDrive steps back for BYD's own camera view, so the view (R, the
 * 360 view, the turn-signal side view) gets the head unit's cores, and when non-critical work may start after ACC-on.
 * Car log 2026-12-16: both reverses came 14-18 s after ACC-on with all 8 cores busy, the app process at 1.2 cores
 * (wake word, car microphones, RoadSense's IMU) behind BYD's view.
 *
 * <p>{@link #held()}: non-critical work waits now, for {@link ReversePriorityRules}' reasons: R, BYD's camera view up
 * (its app in front on display 0, from the foreground tracker's task-stack notices, or the camera view watch's look),
 * 2 s after both, and the first 45 s after ACC-on. {@link #reverse()}: the camera view's part of it. What waits: the
 * voice assistant's always-on listening (the app process, told by {@link PriorityWord}), RoadSense's detection
 * (RoadSenseController), the background jobs that ask {@link #whenFree}, and, for the camera view only, the cluster's
 * roof check (its looks; its last verdict stands). What never waits: recording, Proximity Guard, Sentry, what the
 * cluster draws, the bar, safety alerts, the camera path, anything the driver sees.
 *
 * <p>Costs nothing between changes: a thread of its own that sleeps until an input (gear edges, the app in front, ACC
 * edges) or the end of a hold; the foreground tracker only runs with ACC on. One log line per change.
 */
public final class ReversePriority {
    private static final DaemonLogger log = DaemonLogger.getInstance("ReversePriority");

    /** Jobs that waited are let go this far apart, so the end of a hold isn't a storm of its own. */
    static final long FREE_SPACING_MS = 1_000L;

    private static volatile ReversePriority instance;

    private final Handler handler;
    private final ReversePriorityRules rules = new ReversePriorityRules();
    /** Names this daemon run in the word (the app keeps the newest run's words). */
    private final long epoch = System.currentTimeMillis();
    private final Runnable tick = this::evaluateNow;
    private final Runnable release = this::releaseNext;
    /** Jobs waiting for {@link #held} to end; the priority thread only. */
    private final ArrayDeque<Runnable> waiting = new ArrayDeque<>();
    private final ForegroundTracker.Listener front = (pkg, hasLauncherIcon, preinstalled) -> {
        boolean camera = isCameraApp(pkg);
        long now = SystemClock.uptimeMillis();
        post(() -> {
            rules.front(camera, now);
            evaluate(now);
        });
    };

    private volatile boolean held;
    private volatile boolean reverse;
    private volatile long viewSince = -1L;
    private volatile long seq;
    /** The priority thread only. */
    private boolean tracking;
    private long reverseSince;
    private long heldSince;
    @Nullable private Context shell;
    private boolean shellFailed;

    private ReversePriority(Handler handler) {
        this.handler = handler;
    }

    /** Camera daemon start, once the app context exists. Returns at once; never throws. */
    public static synchronized void start() {
        if (instance != null) return;
        try {
            HandlerThread t = com.overdrive.app.daemon.DaemonThreads.handlerThread("ReversePriority",
                    com.overdrive.app.daemon.DaemonThreads.Work.CONTROL);
            t.start();
            ReversePriority p = new ReversePriority(new Handler(t.getLooper()));
            instance = p;
            // Until ACC is heard the daemon's start counts as a start-up; ACC heard before this ran is taken as is
            // (read on the priority thread: never older than an edge it has already applied).
            p.post(() -> {
                long now = SystemClock.uptimeMillis();
                p.rules.boot(now);
                if (com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative()) {
                    p.accNow(com.overdrive.app.monitor.AccMonitor.isAccOn(), now);
                }
                GearMonitor gm = GearMonitor.getInstance();
                if (gm.isRunning()) p.rules.gear(gm.getCurrentGear() == GearMonitor.GEAR_R, now);
                p.evaluate(now);
            });
        } catch (Throwable t) {
            log.warn("Reverse priority unavailable: " + t);
        }
    }

    /** An ACC edge (AccMonitor's, de-duplicated). Returns at once. */
    public static void onAcc(boolean on) {
        ReversePriority p = instance;
        if (p == null) return;
        long now = SystemClock.uptimeMillis();
        p.post(() -> {
            p.accNow(on, now);
            p.evaluate(now);
        });
    }

    /** The daemon's gear edges (GearMonitor's poll thread). Returns at once. */
    public static void onGear(int gear) {
        ReversePriority p = instance;
        if (p == null) return;
        long now = SystemClock.uptimeMillis();
        boolean r = gear == GearMonitor.GEAR_R;
        p.post(() -> {
            p.rules.gear(r, now);
            p.evaluate(now);
        });
    }

    /**
     * A look of the camera view watch ({@code com.overdrive.app.camera.BydCameraViewWatch}): the view up or down, null
     * when it couldn't tell. Returns at once.
     */
    public static void onViewLook(@Nullable Boolean up) {
        ReversePriority p = instance;
        if (p == null || up == null) return;
        long now = SystemClock.uptimeMillis();
        boolean seen = up;
        p.post(() -> {
            p.rules.look(seen, now);
            p.evaluate(now);
        });
    }

    /** Non-critical work waits now (BYD's camera view, the hold after it, or the ACC-on start-up). Any thread. */
    public static boolean held() {
        ReversePriority p = instance;
        return p != null && p.held;
    }

    /** BYD's camera view (or R) holds now, or did a moment ago. Any thread. */
    public static boolean reverse() {
        ReversePriority p = instance;
        return p != null && p.reverse;
    }

    /** Since when BYD's own camera view is up (uptime ms), or -1 when it isn't seen. Any thread. */
    public static long cameraViewSince() {
        ReversePriority p = instance;
        return p == null ? -1L : p.viewSince;
    }

    /**
     * Runs {@code job} on the priority thread once non-critical work may run: right away when nothing holds, else when
     * the hold ends (jobs that waited go {@link #FREE_SPACING_MS} apart, in order). Judged after every input posted
     * before it, so a job asked for just after an ACC-on edge waits out the start-up. The job should only hand its
     * work to its own thread. Without a running priority (not the camera daemon) it runs at once on this thread.
     */
    public static void whenFree(Runnable job) {
        ReversePriority p = instance;
        if (p == null) {
            job.run();
            return;
        }
        p.post(() -> {
            if (!p.held && p.waiting.isEmpty()) {
                p.runJob(job);
                return;
            }
            p.waiting.add(job);
        });
    }

    /** The word for /status ({@link PriorityWord#STATUS_KEY}); null without a running priority. */
    @Nullable
    public static JSONObject status() {
        ReversePriority p = instance;
        if (p == null) return null;
        try {
            return new JSONObject()
                    .put(PriorityWord.EXTRA_HELD, p.held)
                    .put(PriorityWord.EXTRA_REVERSE, p.reverse)
                    .put(PriorityWord.EXTRA_EPOCH, p.epoch)
                    .put(PriorityWord.EXTRA_SEQ, p.seq);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Whether {@code pkg} is BYD's camera app (its view: R, the 360 view; {@link com.overdrive.rails.CameraApps}, the
     * list the bar, the panes and Modes share); also the panes' (panehealth).
     */
    public static boolean isCameraApp(@Nullable String pkg) {
        return com.overdrive.rails.CameraApps.isCameraApp(pkg);
    }

    // ── The priority thread ──────────────────────────────────────────────────────────────────────────────────

    private void post(Runnable r) {
        handler.post(() -> {
            try {
                r.run();
            } catch (Throwable t) {
                log.warn("Reverse priority: " + t);
            }
        });
    }

    private void accNow(boolean on, long now) {
        rules.acc(on, now);
        // The app in front matters only with ACC on: the tracker (task-stack notices, no polling) runs then only.
        if (on && !tracking) {
            tracking = true;
            ForegroundTracker.addListener(front);
        } else if (!on && tracking) {
            tracking = false;
            ForegroundTracker.removeListener(front);
        }
    }

    private void evaluateNow() {
        evaluate(SystemClock.uptimeMillis());
    }

    private void evaluate(long now) {
        int reasons = rules.reasons(now);
        viewSince = rules.viewSince(now);
        boolean h = reasons != 0;
        boolean r = (reasons & ReversePriorityRules.REVERSE) != 0;
        if (h != held || r != reverse) changed(h, r, reasons, now);
        handler.removeCallbacks(tick);
        long at = rules.nextChangeAt(now);
        if (at >= 0L) handler.postAtTime(tick, Math.max(at, now + 1L));
    }

    private void changed(boolean h, boolean r, int reasons, long now) {
        boolean wasHeld = held;
        boolean wasReverse = reverse;
        if (r && !wasReverse) reverseSince = now;
        if (h && !wasHeld) heldSince = now;
        held = h;
        reverse = r;
        seq++;
        log.info(line(h, r, wasHeld, wasReverse, reasons, now));
        sendWord();
        if (!h) {
            handler.removeCallbacks(release);
            if (!waiting.isEmpty()) handler.post(release);
        }
    }

    /** The one line per change: "reverse priority on/off: paused …, resumed after N ms". */
    private String line(boolean h, boolean r, boolean wasHeld, boolean wasReverse, int reasons, long now) {
        String what = "voice listening, RoadSense, background work";
        String reverseWhat = "voice listening, RoadSense, the cluster's roof check, background work";
        if (r && !wasReverse) {
            return "Reverse priority on (" + ReversePriorityRules.describe(reasons) + "): paused " + reverseWhat;
        }
        if (!r && wasReverse) {
            long ms = now - reverseSince;
            return h ? "Reverse priority off after " + ms + " ms (the roof check resumed); the start-up hold goes on ("
                    + ReversePriorityRules.describe(reasons) + ")"
                    : "Reverse priority off: resumed " + reverseWhat + " after " + ms + " ms"
                            + (waiting.isEmpty() ? "" : "; " + waiting.size() + " waiting job(s) follow");
        }
        if (h && !wasHeld) {
            return "Start-up hold (" + ReversePriorityRules.describe(reasons) + "): " + what + " start "
                    + (ReversePriorityRules.STARTUP_MS / 1000L) + " s after ACC-on, and not while BYD's camera view"
                    + " is up";
        }
        return "Start-up hold over after " + (now - heldSince) + " ms: " + what + " start"
                + (waiting.isEmpty() ? "" : "; " + waiting.size() + " waiting job(s) follow");
    }

    /** Lets the waiting jobs go one at a time while nothing holds. */
    private void releaseNext() {
        if (held) return;
        Runnable job = waiting.poll();
        if (job == null) return;
        runJob(job);
        if (!waiting.isEmpty()) handler.postDelayed(release, FREE_SPACING_MS);
    }

    private void runJob(Runnable job) {
        try {
            job.run();
        } catch (Throwable t) {
            log.warn("Reverse priority: a job that waited failed: " + t);
        }
    }

    /**
     * Tells the app process (its voice assistant): an explicit broadcast to core's registered receiver, from the shell
     * context the panes host uses for OverDrive Map, so it is a binder call, never an {@code am} process.
     */
    private void sendWord() {
        Context c = shell();
        if (c == null) return;
        try {
            c.sendBroadcast(new Intent(PriorityWord.ACTION)
                    .setPackage(PriorityWord.CORE)
                    .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY | Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(PriorityWord.EXTRA_HELD, held)
                    .putExtra(PriorityWord.EXTRA_REVERSE, reverse)
                    .putExtra(PriorityWord.EXTRA_EPOCH, epoch)
                    .putExtra(PriorityWord.EXTRA_SEQ, seq));
        } catch (Throwable t) {
            log.warn("Reverse priority: the app not told (" + t.getClass().getSimpleName() + "); its status poll will");
        }
    }

    @Nullable
    private Context shell() {
        if (shell != null || shellFailed) return shell;
        try {
            Context base = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (base == null) return null;
            shell = com.overdrive.app.launcher.layout.ClusterLayoutSurfaceHost.shellDisplayContext(base);
        } catch (Throwable t) {
            shellFailed = true;
            log.warn("Reverse priority: no shell context (" + t.getClass().getSimpleName()
                    + "); the app hears it from its status poll");
        }
        return shell;
    }
}
