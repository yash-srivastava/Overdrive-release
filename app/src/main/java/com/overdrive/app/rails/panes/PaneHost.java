package com.overdrive.app.rails.panes;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.SparseArray;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.rails.host.RailsExtensions;
import com.overdrive.rails.ProjectionApps;
import com.overdrive.rails.panes.IPaneCallback;
import com.overdrive.rails.panes.IRailsPanes;
import com.overdrive.rails.panes.PaneApp;
import com.overdrive.rails.panes.PaneFit;
import com.overdrive.rails.panes.PaneSpec;
import com.overdrive.rails.panes.PaneState;
import com.overdrive.rails.panes.PaneSurface;
import com.overdrive.rails.panes.PanesContract;
import com.overdrive.rails.panes.TouchBatch;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Core's app panes for the launcher (rails extension "panes", {@link PanesContract}): one public virtual display per
 * pane, the apps on them, their output layers, touch and key injection, a watchdog over their tasks, and FidelityGate.
 *
 * <p>Threads: one "PaneHost" thread owns every pane and display; binder threads only check the caller and post to it,
 * except touches, which inject on the binder thread (one way, in order) for the lowest latency. With no pane open,
 * nothing runs.
 *
 * <p>Lifecycle: started by the daemon after the rails, stopped at shutdown. If the launcher dies, its panes linger
 * with their apps for {@link #LINGER_MS}, on fresh output layers, so a restarted launcher reclaims them by key; then
 * they are released and their apps go to the head unit's background.
 */
public final class PaneHost {
    static final String TAG = "Panes";
    static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    private static final long LINGER_MS = 60_000L;
    private static final long WATCH_MS = 1_000L;
    private static final long WATCH_FAST_MS = 200L;
    private static final long WATCH_FAST_FOR_MS = 6_000L;
    private static final long THERMAL_MS = 5_000L;
    private static final long DIAGNOSTICS_MS = 60_000L;
    private static final long CALL_TIMEOUT_MS = 3_000L;
    private static final String LAUNCHER = "com.overdrive.launcher";

    private static PaneHost instance;

    /** Starts the panes with the daemon. Returns at once and never throws. */
    public static synchronized void start() {
        if (instance != null) return;
        if (Build.VERSION.SDK_INT < 29) {
            logger.info("Panes need Android 10; not started");
            return;
        }
        try {
            PaneHost h = new PaneHost();
            h.begin();
            instance = h;
        } catch (Throwable t) {
            logger.warn("Panes unavailable: " + t);
        }
    }

    /** Stops the panes (daemon shutdown): every app goes to the head unit, behind the launcher. Bounded. */
    public static synchronized void stop(String why) {
        PaneHost h = instance;
        instance = null;
        if (h != null) h.end(why);
    }

    private final HandlerThread thread = com.overdrive.app.daemon.DaemonThreads.handlerThread("PaneHost",
            com.overdrive.app.daemon.DaemonThreads.Work.ON_SCREEN);
    private Handler handler;
    private volatile boolean ended;

    // Host thread.
    private final SparseArray<Pane> panes = new SparseArray<>();
    private int nextId = 1;
    @Nullable private Context shell;
    @Nullable private IPaneCallback callback;
    private int clientUid = -1;
    /** panefit: the attached launcher lays its panes' layers out by their fit (contract 2). */
    private boolean clientFits;
    /** panesize: the attached launcher sends the owner's Size per app (contract 3). */
    private boolean clientSizes;
    @Nullable private IBinder.DeathRecipient death;
    private long clientGoneAt;
    private int launcherTask = -1;
    private int launcherFidelity = PanesContract.FIDELITY_FULL;
    private int coreFidelity = PanesContract.FIDELITY_FULL;
    private long thermalAt;
    private float socTempC = Float.NaN;
    private boolean watching;
    private long fastUntil;
    private int lastIme;
    /** panehealth: BYD's camera view is up (its app in front on the head unit, or R), as the watchdog last saw it. */
    private boolean viewUp;
    private long viewSince;

    /** panezoom: Android's task-moved notices, while panes exist (host thread). */
    @Nullable private PaneTaskMoves moves;
    /** panefit: a pane display turned (its app asked for the other orientation), while panes exist (host thread). */
    @Nullable private DisplayManager.DisplayListener turns;

    /** Binder threads look panes up here for touches and keys. */
    private final ConcurrentHashMap<Integer, Pane> live = new ConcurrentHashMap<>();
    private final AtomicInteger touchRejects = new AtomicInteger();

    private PaneHost() {}

    private void begin() {
        thread.start();
        handler = new Handler(thread.getLooper()) {
            @Override
            public void dispatchMessage(android.os.Message msg) {
                // One failing task (a platform call that throws) must not end this thread, and every pane with it.
                try {
                    super.dispatchMessage(msg);
                } catch (Throwable t) {
                    logger.warn("Panes: host task failed: " + t);
                }
            }
        };
        RailsExtensions.register(PanesContract.EXTENSION, binder);
        handler.post(PaneDrawing::copies); // panecopy: known before the first pane needs it
        // lv2-optin: the diagnostics line runs only while there are panes (none without a launcher).
        logger.info("Panes up (injection " + (PaneInput.available() ? "in process" : "unavailable") + ")");
    }

    private void end(String why) {
        ended = true;
        RailsExtensions.unregister(PanesContract.EXTENSION, binder);
        CountDownLatch done = new CountDownLatch(1);
        handler.post(() -> {
            try {
                for (int i = panes.size() - 1; i >= 0; i--) {
                    Pane p = panes.valueAt(i);
                    try {
                        p.release(PanesContract.RELEASE_KEEP_APP, LAUNCHER, launcherTask);
                    } catch (Throwable t) {
                        // The next pane still goes behind the launcher.
                        logger.warn("Pane " + p.key + ": release failed: " + t);
                    }
                }
                panes.clear();
                live.clear();
                watchMoves();
                dropClient();
            } finally {
                done.countDown();
            }
        });
        await(done, 2_500L);
        thread.quitSafely();
        logger.info("Panes stopped (" + why + ")");
    }

    // ── Binder (any thread) ──────────────────────────────────────────────────────────────────────────────────────

    private final IRailsPanes.Stub binder = new IRailsPanes.Stub() {
        @Override
        public int attach(IPaneCallback cb, int clientVersion) {
            if (!RailsExtensions.callerAllowed("panes.attach")) return PanesContract.ERR_REFUSED;
            if (cb == null) return PanesContract.ERR_INVALID;
            if (clientVersion < 1) return PanesContract.ERR_INCOMPATIBLE;
            int uid = Binder.getCallingUid();
            boolean fits = clientVersion >= PanesContract.VERSION_FIT;
            boolean sizes = clientVersion >= PanesContract.VERSION_SIZE;
            return call(() -> attachClient(cb, uid, fits, sizes), PanesContract.ERR_UNAVAILABLE);
        }

        @Override
        public int open(PaneSpec spec) {
            if (!RailsExtensions.callerAllowed("panes.open")) return PanesContract.ERR_REFUSED;
            if (spec == null || !spec.valid()) return PanesContract.ERR_INVALID;
            int uid = Binder.getCallingUid();
            return call(() -> openPane(spec, uid), PanesContract.ERR_UNAVAILABLE);
        }

        @Override
        public void release(int paneId, int mode) {
            if (!RailsExtensions.callerAllowed("panes.release")) return;
            int uid = Binder.getCallingUid();
            post(() -> {
                Pane p = owned(paneId, uid);
                if (p == null) return;
                remove(p);
                p.release(mode == PanesContract.RELEASE_CLOSE_APP ? mode : PanesContract.RELEASE_KEEP_APP, LAUNCHER,
                        launcherTask);
                // The pane's display had the focus if its app was touched last: back to the home in front.
                refocusHeadUnit();
            });
        }

        @Override
        public void launch(int paneId, PaneApp app) {
            if (!RailsExtensions.callerAllowed("panes.launch")) return;
            // odmap: core's own activities only by their names (OverDrive Map, OverDrive's entry), never a class
            if (app == null || !app.valid() || !PaneMap.allowed(app.packageName, app.className)) return;
            int uid = Binder.getCallingUid();
            post(() -> {
                Pane p = owned(paneId, uid);
                if (p != null) p.launch(app);
            });
        }

        @Override
        public void resize(int paneId, int width, int height, int densityDpi) {
            if (!RailsExtensions.callerAllowed("panes.resize")) return;
            if (!PanesContract.validSize(width, height, densityDpi)) return;
            int uid = Binder.getCallingUid();
            post(() -> {
                Pane p = owned(paneId, uid);
                if (p != null) p.resize(width, height, densityDpi);
            });
        }

        @Override
        public void setShown(int paneId, boolean shown) {
            if (!RailsExtensions.callerAllowed("panes.setShown")) return;
            int uid = Binder.getCallingUid();
            post(() -> {
                Pane p = owned(paneId, uid);
                if (p == null) return;
                p.setShown(shown);
                watchSoon();
            });
        }

        @Override
        public void touch(int paneId, TouchBatch batch) {
            if (!RailsExtensions.callerAllowed("panes.touch")) return;
            Pane p = live.get(paneId);
            if (p == null || p.ownerUid != Binder.getCallingUid() || batch == null) {
                touchRejects.incrementAndGet();
                return;
            }
            p.touch(batch);
        }

        @Override
        public void key(int paneId, int keyCode) {
            if (!RailsExtensions.callerAllowed("panes.key")) return;
            Pane p = live.get(paneId);
            if (p == null || p.ownerUid != Binder.getCallingUid()) return;
            p.key(keyCode);
        }

        @Override
        public void promote(int paneId) {
            if (!RailsExtensions.callerAllowed("panes.promote")) return;
            int uid = Binder.getCallingUid();
            post(() -> {
                Pane p = owned(paneId, uid);
                if (p != null) p.promote();
            });
        }

        @Override
        public void demote(int paneId, int taskId) {
            if (!RailsExtensions.callerAllowed("panes.demote")) return;
            int uid = Binder.getCallingUid();
            post(() -> {
                Pane p = owned(paneId, uid);
                if (p != null) p.demote(taskId, LAUNCHER);
            });
        }

        @Override
        public void focusHome(int task) {
            if (!RailsExtensions.callerAllowed("panes.focusHome")) return;
            post(() -> {
                if (task > 0) launcherTask = task;
                // panecam: focusing the home's task brings it in front: never over BYD's camera view
                if (cameraInFront(PaneTasks.roots())) {
                    logger.info("Panes: the home's focus asked for with BYD's camera view in front; it stays in front");
                    return;
                }
                PaneTasks.focusTask(task > 0 ? task : launcherTask);
                watchSoon();
            });
        }

        @Override
        public void setFidelity(int level) {
            if (!RailsExtensions.callerAllowed("panes.setFidelity")) return;
            post(() -> launcherFidelity = Math.max(PanesContract.FIDELITY_FULL,
                    Math.min(PanesContract.FIDELITY_MINIMAL, level)));
        }

        @Override
        public void setBackdrop(int paneId, int argb) {
            if (!RailsExtensions.callerAllowed("panes.setBackdrop")) return;
            int uid = Binder.getCallingUid();
            post(() -> {
                Pane p = owned(paneId, uid);
                if (p != null) p.setBackdrop(argb);
            });
        }

        @Override
        public PaneState state(int paneId) {
            if (!RailsExtensions.callerAllowed("panes.state")) return null;
            Pane p = live.get(paneId);
            return p == null || p.ownerUid != Binder.getCallingUid() ? null : p.state().copy();
        }

        @Override
        public void setFit(int paneId, String packageName, int mode) {
            if (!RailsExtensions.callerAllowed("panes.setFit")) return;
            // panefit: a package name the launcher knows (OverDrive Map's included), and a mode the owner can choose
            if (packageName == null || !new PaneApp(packageName, null).valid() || !PaneFit.choosable(mode)) return;
            int uid = Binder.getCallingUid();
            post(() -> {
                Pane p = owned(paneId, uid);
                if (p != null) p.setFit(packageName, mode);
            });
        }

        @Override
        public void setSize(int paneId, String packageName, int percent) {
            if (!RailsExtensions.callerAllowed("panes.setSize")) return;
            // panesize: a package name the launcher knows (OverDrive Map's included), and a Size the owner can choose
            if (packageName == null || !new PaneApp(packageName, null).valid() || !PaneFit.sizeChoosable(percent)) {
                return;
            }
            int uid = Binder.getCallingUid();
            post(() -> {
                Pane p = owned(paneId, uid);
                if (p != null) p.setSize(packageName, percent);
            });
        }
    };

    private void post(Runnable r) {
        if (!ended) handler.post(r);
    }

    private interface Call {
        int run();
    }

    /** Runs on the host thread and waits for the result (bounded). */
    private int call(Call c, int fallback) {
        if (ended) return fallback;
        if (Thread.currentThread() == thread) return c.run();
        int[] out = {fallback};
        CountDownLatch done = new CountDownLatch(1);
        handler.post(() -> {
            try {
                out[0] = c.run();
            } catch (Throwable t) {
                logger.warn("Panes call failed: " + t);
            } finally {
                done.countDown();
            }
        });
        return await(done, CALL_TIMEOUT_MS) ? out[0] : fallback;
    }

    // ── Host thread ──────────────────────────────────────────────────────────────────────────────────────────────

    private int attachClient(IPaneCallback cb, int uid, boolean fits, boolean sizes) {
        IBinder b = cb.asBinder();
        IPaneCallback old = callback;
        if (old != null && old.asBinder() == b) {
            fitClient(fits, sizes);
            return PanesContract.OK;
        }
        dropClient();
        IBinder.DeathRecipient d = () -> post(() -> clientDied(b));
        try {
            b.linkToDeath(d, 0);
        } catch (RemoteException gone) {
            return PanesContract.ERR_UNAVAILABLE;
        }
        callback = cb;
        death = d;
        clientUid = uid;
        clientGoneAt = 0L;
        fitClient(fits, sizes);
        logger.info("Launcher attached to panes: uid " + uid + " (" + panes.size() + " pane(s) kept"
                + (fits ? ", fits panes" : "") + (sizes ? ", sizes apps" : "") + ")");
        return PanesContract.OK;
    }

    /**
     * panefit: the attached launcher does (or doesn't) lay layers out by their fit; panesize: and sends the owner's
     * Size per app. Every pane follows. Host thread.
     */
    private void fitClient(boolean fits, boolean sizes) {
        clientFits = fits;
        clientSizes = sizes;
        for (int i = 0; i < panes.size(); i++) panes.valueAt(i).setAware(fits, sizes);
    }

    private void dropClient() {
        IPaneCallback cb = callback;
        if (cb != null && death != null) {
            try {
                cb.asBinder().unlinkToDeath(death, 0);
            } catch (Throwable ignored) {
                // Already dead.
            }
        }
        callback = null;
        death = null;
    }

    private void clientDied(IBinder b) {
        IPaneCallback cb = callback;
        if (cb == null || cb.asBinder() != b) return;
        dropClient();
        clientGoneAt = SystemClock.uptimeMillis();
        // Its SurfaceViews are gone, and with them maybe the output layers parented under them: fresh ones.
        for (int i = 0; i < panes.size(); i++) panes.valueAt(i).renewOutput();
        for (int i = 0; i < panes.size(); i++) panes.valueAt(i).setShown(false);
        logger.info("Launcher gone; " + panes.size() + " pane(s) linger " + LINGER_MS / 1000 + " s for its return");
        handler.postDelayed(lingerCheck, LINGER_MS + 100L);
        watchSoon();
    }

    private final Runnable lingerCheck = () -> {
        if (callback != null || clientGoneAt == 0L) return;
        if (SystemClock.uptimeMillis() - clientGoneAt < LINGER_MS) return;
        for (int i = panes.size() - 1; i >= 0; i--) {
            Pane p = panes.valueAt(i);
            remove(p);
            p.release(PanesContract.RELEASE_KEEP_APP, LAUNCHER, -1);
        }
        logger.info("Launcher did not return; panes released");
    };

    private int openPane(PaneSpec spec, int uid) {
        if (callback == null || clientUid != uid) return PanesContract.ERR_NOT_ATTACHED;
        for (int i = 0; i < panes.size(); i++) {
            Pane p = panes.valueAt(i);
            if (p.key.equals(spec.key) && p.ownerUid == uid && p.alive()) {
                // Reclaimed (a launcher restart, or the same pane asked for again): same display, same app.
                if (p.width != spec.width || p.height != spec.height || p.density != spec.densityDpi) {
                    p.resize(spec.width, spec.height, spec.densityDpi);
                }
                p.setBackdrop(spec.backdropArgb);
                sendSurface(p, p.surface());
                PaneSurface n = p.nextSurface();
                if (n != null) sendSurface(p, n);
                sendState(p, p.state().copy());
                logger.info("Pane " + p.key + " reclaimed: " + p.describe());
                return p.id;
            }
        }
        if (panes.size() >= PanesContract.MAX_PANES) return PanesContract.ERR_LIMIT;
        Context ctx = shell();
        if (ctx == null) return PanesContract.ERR_UNAVAILABLE;
        Pane p = new Pane(nextId++, spec, uid, handler, ctx, this);
        p.setAware(clientFits, clientSizes); // panefit, panesize
        panes.put(p.id, p);
        if (!p.create(spec)) {
            panes.remove(p.id);
            p.destroy();
            return PanesContract.ERR_UNAVAILABLE;
        }
        live.put(p.id, p);
        watchMoves();
        sendSurface(p, p.surface());
        p.publish();
        watchSoon();
        if (!diagnosing) {
            diagnosing = true;
            handler.postDelayed(diagnostics, DIAGNOSTICS_MS);
        }
        return p.id;
    }

    @Nullable
    private Context shell() {
        Context c = shell;
        if (c != null) return c;
        try {
            Context base = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (base == null) return null;
            c = com.overdrive.app.launcher.layout.ClusterLayoutSurfaceHost.shellDisplayContext(base);
            shell = c;
            return c;
        } catch (Throwable t) {
            logger.warn("Panes: no shell context: " + t);
            return null;
        }
    }

    @Nullable
    private Pane owned(int paneId, int uid) {
        Pane p = panes.get(paneId);
        return p != null && p.ownerUid == uid ? p : null;
    }

    private void remove(Pane p) {
        panes.remove(p.id);
        live.remove(p.id);
        watchMoves();
    }

    /** panezoom: listens for tasks moving to the head unit while there are panes, and only then. Host thread. */
    private void watchMoves() {
        watchTurns(); // panefit
        if (panes.size() > 0 && !ended) {
            if (moves == null) {
                PaneTaskMoves m = new PaneTaskMoves(handler, this::onTaskOnHeadUnit, this::onLaunchRefused);
                if (m.start()) {
                    moves = m;
                } else {
                    logger.info("Panes: no task-move notices on this Android; the watchdog catches apps leaving");
                }
            }
        } else if (moves != null) {
            moves.stop();
            moves = null;
        }
    }

    /** panefit: listens for pane displays turning while there are panes, and only then. Host thread. */
    private void watchTurns() {
        Context c = shell();
        DisplayManager dm = c == null ? null : c.getSystemService(DisplayManager.class);
        if (dm == null) return;
        if (panes.size() > 0 && !ended) {
            if (turns != null) return;
            DisplayManager.DisplayListener l = new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayChanged(int displayId) {
                    // Delivered by DisplayManager's own handler on this thread, outside the host handler's guard: a
                    // throw here would end the thread, and every pane with it
                    try {
                        for (int i = 0; i < panes.size(); i++) {
                            Pane p = panes.valueAt(i);
                            if (p.displayId == displayId) p.onDisplayChanged();
                        }
                    } catch (Throwable t) {
                        logger.warn("Panes: display " + displayId + " change not followed: " + t);
                    }
                }

                @Override
                public void onDisplayAdded(int displayId) {
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                }
            };
            try {
                dm.registerDisplayListener(l, handler);
                turns = l;
            } catch (Throwable t) {
                logger.info("Panes: no display notices here; a turned pane keeps its fit (" + t + ")");
            }
        } else if (turns != null) {
            try {
                dm.unregisterDisplayListener(turns);
            } catch (Throwable ignored) {
                // Gone with the daemon.
            }
            turns = null;
        }
    }

    private void onTaskOnHeadUnit(int taskId) {
        for (int i = 0; i < panes.size(); i++) panes.valueAt(i).taskOnHeadUnit(taskId);
    }

    /** panestay: Android refused a screen on display {@code requested}; the pane on it decides. */
    private void onLaunchRefused(int taskId, @Nullable android.content.ComponentName top,
            @Nullable android.content.ComponentName base, int requested) {
        for (int i = 0; i < panes.size(); i++) {
            Pane p = panes.valueAt(i);
            if (p.displayId == requested) {
                p.launchRefused(taskId, top, base);
                return;
            }
        }
    }

    /**
     * Gives input focus back to the head unit after an app started or moved into a pane: Android focuses the display
     * an activity starts on, and HOME or Back would then go to the pane. The launcher gets it while it is the head
     * unit's front task; otherwise the head unit's front app keeps it. Never pulls anything in front.
     */
    void refocusHeadUnit() {
        PaneTasks.Root front = PaneTasks.rawFront(PaneTasks.roots(), android.view.Display.DEFAULT_DISPLAY);
        if (front == null) return;
        if (front.top != null && LAUNCHER.equals(front.top.getPackageName())) {
            // The task in front is the launcher's own (the one it last named may be from before a restart).
            PaneTasks.focusTask(launcherTask > 0 && front.holds(launcherTask) ? launcherTask : front.topTask());
            return;
        }
        if (isPaneDisplay(PaneTasks.focusedDisplay())) PaneTasks.focusTask(front.topTask());
    }

    // ── projpane: phone projection in a pane ─────────────────────────────────────────────────────────────────────

    private long uprightAt;
    private boolean upright;

    /**
     * projpane: whether the head unit's screen stands upright now, as the projection receivers read it (BYD's
     * physical orientation, else display 0's real size); read at most every 500 ms. Host thread.
     */
    boolean upright() {
        long now = SystemClock.uptimeMillis();
        if (uprightAt != 0L && now - uprightAt < 500L) return upright;
        uprightAt = now;
        int[] raw = headUnitRaw();
        upright = ProjectionApps.upright(PaneTasks.physicalOrientation(), raw == null ? 0 : raw[0],
                raw == null ? 0 : raw[1]);
        return upright;
    }

    /** projpane: display 0's real size as it stands now (width, height, density), or null. */
    @Nullable
    private int[] headUnitRaw() {
        try {
            Context c = shell();
            DisplayManager dm = c == null ? null : c.getSystemService(DisplayManager.class);
            android.view.Display d = dm == null ? null : dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (d == null) return null;
            android.graphics.Point p = new android.graphics.Point();
            d.getRealSize(p);
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            d.getRealMetrics(m);
            return new int[] {p.x, p.y, m.densityDpi};
        } catch (Throwable unreadable) {
            return null;
        }
    }

    /**
     * projpane: display 0's real size and density, landscape (the longer side first) whichever way it stands: what a
     * projection receiver's window takes there, as its phone picture is negotiated (CarPlay's panel size takes the
     * longer side as its width). An upright head unit never turns a projection pane's display upright. Null when
     * unreadable.
     */
    @Nullable
    int[] headUnitReal() {
        int[] raw = headUnitRaw();
        if (raw == null) return null;
        int w = Math.max(raw[0], raw[1]);
        int h = Math.min(raw[0], raw[1]);
        return PanesContract.validSize(w, h, raw[2]) ? new int[] {w, h, raw[2]} : null;
    }

    /**
     * projpane: whether a task of {@code pkg} is on the cluster's projection display (Custom Layouts' Navigator, which
     * the main app hosts): a pane never takes it from there.
     */
    boolean onCluster(@Nullable List<PaneTasks.Root> roots, @Nullable String pkg) {
        if (roots == null || pkg == null) return false;
        Context c = shell();
        DisplayManager dm = c == null ? null : c.getSystemService(DisplayManager.class);
        if (dm == null) return false;
        for (PaneTasks.Root r : roots) {
            if (r.displayId <= 0 || isPaneDisplay(r.displayId) || !r.holdsPackage(pkg)) continue;
            android.view.Display d = dm.getDisplay(r.displayId);
            if (d != null && ProjectionApps.isProjectionDisplay(d.getName())) return true;
        }
        return false;
    }

    /**
     * projpane: a pane lets go of CarPlay's screen (replaced, closed, released): it hears what BYD's bar tells it when
     * the driver leaves it, so it closes its screen and tells the iPhone the head unit took the screen. Moved to the
     * head unit's background instead, its screen stayed there unseen, and its icon did nothing (its entry closes itself
     * while the screen runs). Android Auto's entry brings its own screen forward, so it needs none.
     */
    void handOverCarPlay(String why) {
        Context c = shell();
        if (c == null) return;
        try {
            c.sendBroadcast(ProjectionApps.handOver(LAUNCHER));
            logger.info("Panes: told CarPlay the head unit took its screen (" + why + ")");
        } catch (Throwable t) {
            logger.warn("Panes: CarPlay hand-over not sent: " + t);
        }
    }

    /**
     * panenav: moves root {@code r} off a pane's display to the head unit's background (host thread). Android 10 puts
     * it behind the head unit's front task; where that call is missing (Android 12+) it goes to the head unit, and the
     * task that was in front there (the launcher, or an app full screen) comes back on top of it, as a release does.
     * False when neither move worked.
     */
    boolean toBackground(PaneTasks.Root r) {
        if (PaneTasks.moveRootToBack(r.id)) return true;
        PaneTasks.Root front = PaneTasks.rawFront(PaneTasks.roots(), android.view.Display.DEFAULT_DISPLAY);
        if (!PaneTasks.moveRoot(r.id, android.view.Display.DEFAULT_DISPLAY)) return false;
        if (front != null && front.id != r.id) {
            boolean launcher = front.top != null && LAUNCHER.equals(front.top.getPackageName());
            PaneTasks.toFront(launcher && launcherTask > 0 && front.holds(launcherTask) ? launcherTask : front.topTask());
        }
        return true;
    }

    boolean isPaneDisplay(int displayId) {
        if (displayId <= 0) return false;
        for (int i = 0; i < panes.size(); i++) if (panes.valueAt(i).displayId == displayId) return true;
        return false;
    }

    /** paneapps: whether the pane on display {@code displayId} shows now; false for a display that is no pane's. */
    boolean paneShows(int displayId) {
        if (displayId <= 0) return false;
        for (int i = 0; i < panes.size(); i++) {
            Pane p = panes.valueAt(i);
            if (p.displayId == displayId) return p.shown;
        }
        return false;
    }

    // ── To the launcher (host thread, one way) ───────────────────────────────────────────────────────────────────

    void sendSurface(Pane p, PaneSurface s) {
        IPaneCallback cb = callback;
        if (cb == null) return;
        try {
            cb.onSurface(s);
        } catch (RemoteException | RuntimeException gone) {
            post(() -> clientDied(cb.asBinder()));
        }
    }

    void sendState(Pane p, PaneState s) {
        IPaneCallback cb = callback;
        if (cb == null) return;
        try {
            cb.onState(s);
        } catch (RemoteException | RuntimeException gone) {
            post(() -> clientDied(cb.asBinder()));
        }
    }

    void sendFrame(Pane p, int generation) {
        IPaneCallback cb = callback;
        if (cb == null || !p.alive()) return;
        try {
            cb.onFrame(p.id, generation);
        } catch (RemoteException | RuntimeException gone) {
            post(() -> clientDied(cb.asBinder()));
        }
    }

    // ── Watchdog, IME, fidelity, parking ─────────────────────────────────────────────────────────────────────────

    /** Looks fast for a while: something was just started, moved or shown. */
    void watchSoon() {
        fastUntil = SystemClock.uptimeMillis() + WATCH_FAST_FOR_MS;
        if (!watching) {
            watching = true;
            handler.post(watch);
        } else {
            handler.removeCallbacks(watch);
            handler.postDelayed(watch, 50L);
        }
    }

    /**
     * panecopy: the outputs that apps draw straight into, for the watch over the screen ({@link PaneDrawing}). Also the
     * moment a display is given one: a screen that stops takes this thread along at its next call to Android.
     */
    void tellDrawing() {
        List<PaneLayers.Output> straight = new ArrayList<>();
        for (int i = 0; !ended && i < panes.size(); i++) {
            PaneLayers.Output o = panes.valueAt(i).drawsStraight();
            if (o != null) straight.add(o);
        }
        PaneDrawing.drawsStraight(straight, () -> handler.post(this::renewStraight));
    }

    /** panecopy: the screen stopped on outputs drawn into straight, and was let go: the panes get copied ones. */
    private void renewStraight() {
        for (int i = 0; i < panes.size(); i++) panes.valueAt(i).renewStraight();
    }

    private final Runnable watch = new Runnable() {
        @Override
        public void run() {
            if (ended || panes.size() == 0) {
                watching = false;
                tellDrawing(); // panecopy
                viewUp = false; // panehealth: the next pane hears the view from its first look
                return;
            }
            long now = SystemClock.uptimeMillis();
            List<PaneTasks.Root> roots = PaneTasks.roots();
            int focused = PaneTasks.focusedDisplay();
            boolean paneFocused = isPaneDisplay(focused);
            int ime = paneFocused ? Math.max(0, PaneTasks.imeHeight()) : 0;
            for (int i = 0; i < panes.size(); i++) panes.valueAt(i).watch(roots, focused, ime, now);
            tellDrawing(); // panecopy
            followView(roots, now); // panehealth
            fidelity(now);
            park(now);
            // While a pane has the IME (or something just changed), look often.
            long next = now < fastUntil || ime > 0 || lastIme > 0 ? WATCH_FAST_MS : WATCH_MS;
            lastIme = ime;
            handler.postDelayed(this, next);
        }
    };

    /**
     * panehealth: BYD's camera view (R, the 360 view; CameraApps: com.byd.avc, DiLink 5's com.byd.avm) in front on the
     * head unit, as the task list the watchdog reads anyway shows it, or R as reverse priority hears it (a view that is
     * no task): when it closes, every pane that shows looks at what it draws and asks a held start at once, a pane apart
     * ({@link #VIEW_CLOSED_GAP_MS}). The hidden ones look when they show. Nothing runs for it between the watchdog's
     * looks. Host thread.
     */
    private void followView(@Nullable List<PaneTasks.Root> roots, long now) {
        boolean front = viewUp; // the last look's, while the task list can't be read
        if (roots != null) {
            PaneTasks.Root f = PaneTasks.rawFront(roots, android.view.Display.DEFAULT_DISPLAY);
            front = f != null && f.top != null
                    && com.overdrive.app.priority.ReversePriority.isCameraApp(f.top.getPackageName());
        }
        boolean up = front || com.overdrive.app.priority.ReversePriority.reverse();
        if (up == viewUp) return;
        viewUp = up;
        if (up) {
            viewSince = now;
            int shown = 0;
            for (int i = 0; i < panes.size(); i++) {
                Pane p = panes.valueAt(i);
                if (p.shown) shown++;
                else p.viewWhileHidden = true;
            }
            logger.info("Panes: BYD's camera view up (" + panes.size() + " pane(s), " + shown + " shown)");
            return;
        }
        long ms = now - viewSince;
        int n = 0;
        for (int i = 0; i < panes.size(); i++) {
            Pane p = panes.valueAt(i);
            if (!p.shown) continue;
            handler.postDelayed(() -> {
                if (p.alive()) p.onViewClosed(ms);
            }, n++ * VIEW_CLOSED_GAP_MS);
        }
        logger.info("Panes: BYD's camera view closed after " + ms / 1000 + " s; " + n + " shown pane(s) look at what"
                + " they draw");
        watchSoon();
    }

    /** panecam: BYD's camera view ({@link com.overdrive.rails.CameraApps}) is the head unit's front task. */
    private static boolean cameraInFront(@Nullable List<PaneTasks.Root> roots) {
        PaneTasks.Root f = PaneTasks.rawFront(roots, android.view.Display.DEFAULT_DISPLAY);
        return f != null && f.top != null && com.overdrive.rails.CameraApps.isCameraApp(f.top.getPackageName());
    }

    /** panehealth: shown panes look one after another this far apart as BYD's camera view closes. */
    private static final long VIEW_CLOSED_GAP_MS = 250L;

    /** panehealth: BYD's camera view is up, as the watchdog last saw it. Host thread. */
    boolean cameraViewUp() {
        return viewUp;
    }

    private void fidelity(long now) {
        if (now - thermalAt >= THERMAL_MS) {
            thermalAt = now;
            try {
                socTempC = com.overdrive.app.safekeep.util.Thermal.readCelsius();
            } catch (Throwable unavailable) {
                socTempC = Float.NaN;
            }
        }
        boolean recording = false;
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline g =
                    com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
            recording = g != null && g.isEncoderWriting();
        } catch (Throwable unavailable) {
            recording = false;
        }
        boolean hot = socTempC >= 80f;
        boolean warm = socTempC >= 70f;
        coreFidelity = recording && hot ? PanesContract.FIDELITY_MINIMAL
                : recording || warm ? PanesContract.FIDELITY_REDUCED : PanesContract.FIDELITY_FULL;
    }

    /**
     * Hidden panes stop rendering after two minutes, after one second only when the SoC is hot while recording. The
     * launcher's own level (Reduce motion, its recording look) shapes its drawing, never how long a pane app stays
     * ready, so it isn't read here. OverDrive Map told it is hidden draws nothing meanwhile and never parks
     * ({@link PaneMap#parkAfterMs}).
     */
    private void park(long now) {
        int level = coreFidelity;
        for (int i = 0; i < panes.size(); i++) {
            Pane p = panes.valueAt(i);
            if (!p.shown && !p.parked() && now - p.hiddenSince >= PaneMap.parkAfterMs(level, p.mapQuiet())) p.park();
        }
    }

    /** odmap: tells OverDrive Map on pane display {@code displayId} whether it shows. False when it wasn't sent. */
    boolean tellMap(int displayId, boolean shown) {
        Context c = shell();
        if (c == null) return false;
        try {
            c.sendBroadcast(PaneMap.shownIntent(displayId, shown));
            return true;
        } catch (Throwable t) {
            logger.warn("Panes: OverDrive Map not told its pane " + (shown ? "shows" : "is hidden") + ": " + t);
            return false;
        }
    }

    /** lv2-optin: the diagnostics line is scheduled (only while panes exist). Host thread. */
    private boolean diagnosing;

    private final Runnable diagnostics = new Runnable() {
        @Override
        public void run() {
            if (ended || panes.size() == 0) {
                diagnosing = false;
                return;
            }
            if (panes.size() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < panes.size(); i++) {
                    Pane p = panes.valueAt(i);
                    long n;
                    long sum;
                    long max;
                    synchronized (p.inputLock) {
                        n = p.input.events;
                        sum = p.input.delaySumMs;
                        max = p.input.delayMaxMs;
                        p.input.events = 0;
                        p.input.delaySumMs = 0;
                        p.input.delayMaxMs = 0;
                    }
                    sb.append("\n  ").append(p.describe()).append(String.format(Locale.ROOT,
                            "; touches %d (send-to-inject avg %.1f ms, max %d ms)", n, n == 0 ? 0.0 : sum / (double) n,
                            max));
                }
                logger.info("Panes: fidelity core " + coreFidelity + " launcher " + launcherFidelity + ", soc "
                        + socTempC + " C, rejected touches " + touchRejects.getAndSet(0) + sb);
            }
            handler.postDelayed(this, DIAGNOSTICS_MS);
        }
    };

    private static boolean await(CountDownLatch l, long ms) {
        try {
            return l.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
