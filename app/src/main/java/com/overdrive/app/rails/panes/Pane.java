package com.overdrive.app.rails.panes;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Display;
import android.view.SurfaceControl;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.CameraApps;
import com.overdrive.rails.ProjectionApps;
import com.overdrive.rails.panes.PaneApp;
import com.overdrive.rails.panes.PaneFit;
import com.overdrive.rails.panes.PaneSpec;
import com.overdrive.rails.panes.PaneState;
import com.overdrive.rails.panes.PaneSurface;
import com.overdrive.rails.panes.PanesContract;
import com.overdrive.rails.panes.TouchBatch;

import java.util.List;

/**
 * One app pane: a public virtual display owned by the daemon, the app running on it, and the layers it renders into.
 *
 * <p>The display always renders somewhere, so its app never stops while the launcher is away: into the current
 * {@link PaneLayers.Output} (which the launcher shows), or into a {@link PaneLayers.Probe} while an app starts,
 * relayouts or wakes, until there is a frame worth showing. A resize makes a new output generation at the new size;
 * the launcher keeps the old one up until {@code onFrame} names the new one, so the user never sees a half-drawn or
 * black frame. The pane is parked (no output, the app stops) only when it stays hidden under FidelityGate pressure,
 * and wakes behind its last frame.
 *
 * <p>Host thread only, except {@link #touch}, which runs on a binder thread under {@link #inputLock}, and the volatile
 * geometry it reads.
 */
final class Pane implements PaneLayers.ProbeListener {
    private static final DaemonLogger logger = PaneHost.logger;
    /** PUBLIC | OWN_CONTENT_ONLY: anyone may start activities there, and it never mirrors the head unit. */
    private static final int FLAGS = 1 | 8;
    /** Android 11's VIRTUAL_DISPLAY_FLAG_TRUSTED: the IME can show inside the pane. */
    private static final int FLAG_TRUSTED = 1 << 10;
    /** A launch that shows nothing by then has failed. */
    private static final long LAUNCH_TIMEOUT_MS = 10_000L;
    /** A moved or promoted app is looked for this long before the pane calls it gone. */
    private static final long LOOK_GRACE_MS = 1_500L;
    /** panenav: a root that didn't move off the display is tried again after this. */
    private static final long OUT_RETRY_MS = 10_000L;
    /**
     * projpane: how long after a start a projection receiver's screen opening on the head unit is this pane's: CarPlay's
     * service opens it once the phone answers (0.4-1.5 s on the car, 2026-12-01/02).
     */
    private static final long SCREEN_WAIT_MS = 8_000L;
    /**
     * paneapps: how long after a start a task of the pane's app that opens on the head unit is the start's: an entry (a
     * splash) that opens the app's real screen with no display, as Fotoo's does within 150 ms (log_QD45TYB6,
     * 2026-12-06: ten starts in a pane, each "opened on the head unit").
     */
    private static final long OPENED_WAIT_MS = 8_000L;
    /** paneapps: at most this many such screens per start come here; an app that keeps opening there stays there. */
    private static final int OPENED_TAKES = 2;
    /** paneapps: how long a pane that shows looks for its app to come back after the launcher asked for it. */
    private static final long BACK_WAIT_MS = 3_000L;
    /**
     * panestay: after the pane's task moves to the head unit, how long the watchdog waits for Android's notice that it
     * refused a screen on this display ({@link #launchRefused}) before calling the app gone full screen. The notice is
     * sent by the same start, milliseconds after the move.
     */
    private static final long REFUSED_WAIT_MS = 500L;
    /** panestay: at most this many refused screens a minute come back here; an app that keeps opening there stays. */
    private static final int REFUSED_TAKES = 8;
    /**
     * paneedit: refused screens the driver opened (a tap in the pane, or typing with its keyboard up, within
     * {@link #USER_ACTION_MS}) come back up to this many times a minute: editing in an app (a search, its results, a
     * place, settings) opens one screen after another, and each one is refused here. Still a cap, never a tug of war.
     */
    private static final int REFUSED_USER_TAKES = 40;
    /** paneedit: a refused screen this soon after a tap in the pane, or its keyboard showing, is the driver's doing. */
    static final long USER_ACTION_MS = 3_000L;
    private static final long REFUSED_PER_MS = 60_000L;
    /** panefit: an app turning its display is followed this many times a minute at most (never a tug of war). */
    private static final int MAX_TURNS = 4;
    private static final long TURNS_MS = 60_000L;
    /** panefit: a display is read for a turn this long after its last change (a resize and Android's turn after it). */
    private static final long TURN_SETTLE_MS = 500L;
    /**
     * panesecure: after a new screen or task shows here, when its windows are read for a secure one: soon, and again
     * for a player whose secure window comes once its video starts. Only then, never on a timer.
     */
    private static final long[] SECURE_LOOKS_MS = {600L, 3_000L, 10_000L};

    final int id;
    final String key;
    final int ownerUid;
    private final Handler handler;
    private final Context shell;
    private final DisplayManager displays;
    private final PaneHost host;
    final boolean floating;

    private VirtualDisplay vd;
    volatile int displayId = -1;
    /** The display's size and density now (touches map into it). */
    volatile int width;
    volatile int height;
    volatile int density;
    /** What the launcher asked for (its tile); the display differs while it stands in for the head unit. */
    private int askedWidth;
    private int askedHeight;
    private int askedDensity;
    /**
     * panezoom: the pane's app went to the head unit (its pane's Full screen, the dock, or a start from anywhere). The
     * display stays, empty and parked, at the head unit's app size and density until an app is put back: an app keeps
     * the Display it was started on and may size what it draws from it after the move. A renderer that does drew the
     * tile's size stretched across the head unit ("zoomed") while the tile's display still reported the tile.
     */
    private boolean away;
    /**
     * panezoom: the pane's app can't resize (Android's size compatibility mode). It runs at the head unit's app size,
     * which the launcher scales into the tile: Android keeps such an app at the first size it got, so one started at
     * the tile's size stayed tile-sized full screen, letterboxed, and one started full screen tiny in the tile.
     * panefit: also an app the owner set to Scaled; either way its plan is {@link PaneFit#KIND_SCALED}.
     */
    private boolean fixedSize;
    /** panefit: the launcher lays layers out by their fit (contract 2): the display follows the app's fit plan. */
    private boolean fitAware;
    /** panefit: the owner's fit ({@link PaneFit}{@code .MODE_*}) for {@link #fitPkg}; any other app here gets Auto. */
    private int fitMode = PaneFit.MODE_AUTO;
    @Nullable private String fitPkg;
    /** panesize: the launcher sends the owner's Size per app (contract 3): the display's density follows it. */
    private boolean sizeAware;
    /**
     * panesize: the owner's Size (a percentage, {@link PaneFit}{@code .SIZE_*}) for {@link #sizePkg}; any other app
     * here gets Auto.
     */
    private int sizePercent = PaneFit.SIZE_AUTO;
    @Nullable private String sizePkg;
    /** panefit: the shape of the app here ({@link PaneFit}{@code .SHAPE_*}), from its activity and what panefit knows. */
    private int shape;
    /** panefit: the display's plan now (null before an app came, and for a phone projection receiver). */
    @Nullable private PaneFit.Plan plan;
    /** panefit: when the app here last turned its display (asked for the other orientation), and how often since. */
    private long turnedAt;
    private int turns;
    private boolean trusted;
    private int backdropArgb;
    @Nullable private SurfaceControl backdrop;

    private PaneLayers.Output output;
    /** panesecure: what this pane's windows were last read for (package/screen#task), and the looks' generation. */
    @Nullable private String secureKey;
    private int secureGen;
    /** panesecuremirror: the app here shows a secure window (the last look's answer). */
    private boolean secureSeen;
    /** panesecuremirror: the app and task ({@link #appKey}) the mirror failed for here: not tried again for them. */
    @Nullable private String mirrorFailedFor;
    /** panesecuremirror: draws a secure window's video through a secure display ({@link PaneSecureMirror}). */
    private final PaneSecureMirror mirror = new PaneSecureMirror();
    /** The output generation the probe will switch to (the current one, or a new size's). */
    @Nullable private PaneLayers.Output next;
    /** Outputs the launcher may still show; released once a newer generation has its first frame. */
    private final java.util.ArrayList<PaneLayers.Output> retired = new java.util.ArrayList<>(2);
    @Nullable private PaneLayers.Probe probe;
    private int generation;
    private boolean parked;

    // App
    @Nullable private PaneApp app;
    private long launchAt;
    private int taskId = -1;
    private int promotedTask = -1;
    private long missingSince;
    /** panenav: counts the apps put here (a launch, a demote), so a held start's retry knows it is still wanted. */
    private int launchSeq;
    /** panenav: until when (uptime ms) the launch waits for Android to let a held-back start through. */
    private long heldUntil;
    private int heldTries;
    /** A held-back start that waits for the pane to show ({@link #setShown}); null when none. Host thread. */
    @Nullable private Runnable heldForShown;
    /** panehealth: a held start's next ask, posted; BYD's camera view closing asks it at once. Null when none. */
    @Nullable private Runnable heldRetry;
    /** panehealth: how the pane's app was started here (asked again to bring it back); null for a moved-in app. */
    @Nullable private Intent startIntent;
    /** panehealth: brings the app's picture back while the shown pane draws nothing of it ({@link PaneHeal}). */
    private final PaneHeal heal = new PaneHeal();
    private final Runnable healStep = this::healStep;
    /** panehealth: the display's second half of a re-wake: on again, into a new output. */
    private final Runnable rewakeOn = this::rewakeOn;
    /** panehealth: the next showing looks at what the pane draws, however briefly it was hidden. */
    private boolean checkOnShow;
    /** panehealth: when the last look began (uptime ms; -1: none), and why, for its settled line. */
    private long checkedAt = -1L;
    @Nullable private String checkWhy;
    /** panehealth: a look asked while another probe looked: taken when that one settles without the app's picture. */
    @Nullable private String lookAfter;
    /** panehealth: a pane that shows again, watched without touching its picture ({@link PaneWatch}); null when none. */
    @Nullable private PaneWatch watch;
    @Nullable private String watchWhy;
    /** panehealth: the watch says so in the log also when all is well (BYD's camera view came and went). */
    private boolean watchTell;
    /** panehealth: "no watch here" was said (once per core). */
    private static volatile boolean noWatchSaid;
    /** panehealth: looks in a row that saw the app in part, its one re-wake this showing, one that didn't help. */
    private int partSeen;
    private boolean partRewoken;
    private boolean partFutile;
    private final Runnable partLook = () -> look("drawn in part a moment ago", true);
    /** panehealth: BYD's camera view was up while this pane was hidden (for the log; the host sets it too). */
    boolean viewWhileHidden;
    /** panenav: roots moved (or tried) off the display from under the pane's app, by root id, with the time. */
    private final java.util.HashMap<Integer, Long> outTried = new java.util.HashMap<>(4);
    /**
     * projpane: the pane's app is a phone projection receiver the owner's experiment let in: its display is the head
     * unit's full size and density (see {@link ProjectionApps}).
     */
    private boolean projection;
    /** projpane-diag: the task of the receiver's screen whose placement was logged (once per screen that comes here). */
    private int placementTask = -1;
    /** projpane: until when (uptime ms) the receiver's screen, opened on the head unit by its own service, comes here. */
    private long screenUntil;
    /** projpane: parked, and kept so while the head unit stands upright ({@link PanesContract#STATE_UPRIGHT_HOLD}). */
    private boolean uprightHold;
    /** paneapps: until when (uptime ms) a task of the app opening on the head unit is this start's ({@link #takeOpened}). */
    private long openedUntil;
    private int openedTakes;
    /** paneapps: the app's tasks on the head unit before the start: never the start's. */
    private final java.util.HashSet<Integer> headUnitBefore = new java.util.HashSet<>(4);
    /** paneapps: until when (uptime ms) the pane takes its app back from where nothing shows it ({@link #takeBack}). */
    private long backUntil;
    /**
     * paneleft: the end or move of this pane's app logged last ({@link #logLeft}: phase, reason and task), so each one
     * is logged once, when it happens. Cleared once the app runs here again.
     */
    private String leftLogged;
    /** paneleft: why the pane's app stayed away when last asked back ({@link #takeBack}), logged once per ask. */
    private String stayLogged;
    /** panestay: until when (uptime ms) the pane's task on the head unit may still be a refused screen. */
    private long refusedWaitUntil;
    /** panestay: refused screens brought back since {@link #refusedSince} (uptime ms), per {@link #REFUSED_PER_MS}. */
    private int refusedTakes;
    /** paneedit: of those, the ones the driver opened ({@link #REFUSED_USER_TAKES}). */
    private int refusedUserTakes;
    private long refusedSince;
    /** paneedit: the last touch sent into this pane (uptime ms; written on a binder thread). */
    private volatile long touchedAt;
    /** paneedit: when the watchdog last saw this pane focused with its keyboard up (uptime ms; host thread). */
    private long imeAt;

    boolean shown;
    long hiddenSince = SystemClock.uptimeMillis();

    private final PaneState state = new PaneState();
    private final PaneState published = new PaneState();
    final Object inputLock = new Object();
    final PaneInput.Stream input = new PaneInput.Stream();

    Pane(int id, PaneSpec spec, int ownerUid, Handler handler, Context shell, PaneHost host) {
        this.id = id;
        this.key = spec.key;
        this.ownerUid = ownerUid;
        this.handler = handler;
        this.shell = shell;
        this.host = host;
        this.displays = shell.getSystemService(DisplayManager.class);
        this.floating = (spec.flags & PanesContract.SPEC_FLOATING) != 0;
        this.backdropArgb = 0xFF000000 | spec.backdropArgb;
        state.paneId = id;
    }

    /** Makes the display and its first output. False (the pane is then FAILED) when Android refuses. */
    boolean create(PaneSpec spec) {
        width = askedWidth = spec.width;
        height = askedHeight = spec.height;
        density = askedDensity = spec.densityDpi;
        generation = 1;
        output = PaneLayers.output(layerName(), generation, width, height);
        VirtualDisplay.Callback cb = new VirtualDisplay.Callback() {
            @Override
            public void onStopped() {
                handler.post(Pane.this::onDisplayStopped);
            }
        };
        String name = "OverDrive pane " + key;
        int[] candidates = Build.VERSION.SDK_INT >= 30 && !untrustedOnly() ? new int[] {FLAGS | FLAG_TRUSTED, FLAGS}
                : new int[] {FLAGS};
        for (int flags : candidates) {
            try {
                vd = displays.createVirtualDisplay(name, width, height, density, output.target(), flags, cb, handler);
            } catch (SecurityException | IllegalArgumentException refused) {
                vd = null;
            }
            if (vd != null) {
                trusted = (flags & FLAG_TRUSTED) != 0;
                break;
            }
        }
        Display d = vd == null ? null : vd.getDisplay();
        int did = d == null ? -1 : d.getDisplayId();
        if (did <= 0) {
            if (vd != null) vd.release();
            vd = null;
            output.release();
            output = null;
            set(PanesContract.PHASE_FAILED, PanesContract.REASON_DISPLAY_LOST);
            return false;
        }
        displayId = did;
        backdrop = PaneLayers.backdrop(name, did, backdropArgb);
        if (trusted && !PaneTasks.imeOnDisplay(did, true)) trusted = false;
        state.displayId = did;
        state.width = width;
        state.height = height;
        state.densityDpi = density;
        state.flags = trusted ? PanesContract.STATE_IME_IN_PANE : 0;
        state.fitKind = PaneFit.KIND_FILL; // panefit: the pane as it is until an app comes
        state.fitMode = fitAware ? PaneFit.MODE_AUTO : PaneFit.MODE_UNSET;
        state.sizePercent = sizeAware ? PaneFit.SIZE_AUTO : PaneFit.SIZE_UNSET; // panesize
        set(PanesContract.PHASE_EMPTY, PanesContract.REASON_NONE);
        logger.info("Pane " + key + " #" + id + ": display " + did + " " + width + "x" + height + "@" + density
                + (trusted ? " trusted" : "") + (backdrop == null ? " (no backdrop)" : ""));
        return true;
    }

    private String layerName() {
        return "OverDrive pane " + key;
    }

    /**
     * paneime: {@code setprop debug.od.panes.untrusted 1} makes new panes untrusted, as on head units whose shell can't
     * make trusted displays (DiLink 5), where a pane app's IME shows on the head unit; for emulators, whose shell can.
     */
    private static boolean untrustedOnly() {
        try {
            Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class, String.class)
                    .invoke(null, "debug.od.panes.untrusted", "");
            return "1".equals(v);
        } catch (Throwable unavailable) {
            return false;
        }
    }

    PaneSurface surface() {
        PaneLayers.Output o = output;
        PaneSurface s = new PaneSurface();
        s.paneId = id;
        if (o == null) return s;
        s.generation = o.generation;
        s.width = o.width;
        s.height = o.height;
        s.control = o.control;
        return s;
    }

    @Nullable
    PaneSurface nextSurface() {
        PaneLayers.Output o = next;
        if (o == null || o == output) return null;
        PaneSurface s = new PaneSurface();
        s.paneId = id;
        s.generation = o.generation;
        s.width = o.width;
        s.height = o.height;
        s.control = o.control;
        return s;
    }

    PaneState state() {
        return state;
    }

    // ── App ──────────────────────────────────────────────────────────────────────────────────────────────────────

    /** Starts {@code a} here, or moves its running task here. */
    void launch(PaneApp a) {
        if (vd == null) return;
        // panecam: BYD's camera view is the head unit's: never started, moved or taken back here
        if (CameraApps.isCameraApp(a.packageName)) {
            refuseCamera(a);
            return;
        }
        // panefit: the owner's fit for this app, before its size is decided (standDown)
        if (PaneFit.choosable(a.fit) && a.packageName != null) {
            fitPkg = a.packageName;
            fitMode = a.fit;
        }
        // panesize: and its Size
        if (PaneFit.sizeChoosable(a.size) && a.packageName != null) {
            sizePkg = a.packageName;
            sizePercent = a.size;
        }
        if ((a.flags & PanesContract.APP_TAKE_BACK) != 0) {
            askBack(a); // paneapps: not a start
            return;
        }
        app = a;
        int seq = newApp();
        state.packageName = a.packageName;
        state.className = a.className;
        // panenav: what runs here before this app: the app it replaces leaves, also when this one can't start. Left,
        // the next look saw it running and named it this pane's app (OverDrive Map in the tile the owner had changed).
        List<PaneTasks.Root> all = PaneTasks.roots();
        List<PaneTasks.Root> before = rootsHere(all);
        // paneapps: its tasks already on the head unit are not what this start opens there (takeOpened)
        if (all != null) {
            for (PaneTasks.Root r : all) {
                if (r.displayId == Display.DEFAULT_DISPLAY && r.holdsPackage(a.packageName)) {
                    for (int t : r.tasks) headUnitBefore.add(t);
                }
            }
        }
        boolean receiver = ProjectionApps.isProjection(a.packageName);
        if (receiver) {
            // carplay: a phone projection app turns an upright screen to landscape as it comes forward, and its picture
            // is made for the whole head unit. projpane: so only as the owner's experiment (the launch's
            // APP_PROJECTION_OK), in a wide tile, while landscape and not from the cluster; refused, the pane says why.
            int[] hu = host.headUnitReal();
            int why = ProjectionApps.paneRefusal(a.flags, askedWidth, hu == null ? 0 : Math.max(hu[0], hu[1]),
                    host.upright(), host.onCluster(PaneTasks.roots(), a.packageName));
            if (why != PanesContract.REASON_NONE) {
                set(PanesContract.PHASE_REFUSED, why);
                logger.info("Pane " + key + ": " + a.packageName + " is a phone projection app; not started in this pane ("
                        + PanesContract.reasonName(why) + ")");
                moveOthersOut(before, a.packageName);
                return;
            }
        }
        // projpane: before the size, which follows it (headUnit)
        projection = receiver;
        screenUntil = 0L;
        ComponentName c = a.className != null ? new ComponentName(a.packageName, a.className)
                : PaneTasks.launcherEntry(shell, a.packageName);
        if (PaneMap.named(a.packageName, a.className)) c = PaneMap.component(); // odmap: OverDrive Map, its own task
        if (c == null) {
            set(PanesContract.PHASE_REFUSED, PanesContract.REASON_NOT_FOUND);
            logger.info("Pane " + key + ": " + a.packageName + " has nothing to start");
            moveOthersOut(before, a.packageName);
            return;
        }
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(c)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        if (!PaneTasks.startAllowed(shell, displayId, intent)) {
            set(PanesContract.PHASE_REFUSED, PanesContract.REASON_DISPLAY_DENIED);
            logger.info("Pane " + key + ": " + c.flattenToShortString() + " not allowed on display " + displayId);
            moveOthersOut(before, a.packageName);
            return;
        }
        startIntent = intent; // panehealth: asked again to bring the app back
        ActivityInfo info = PaneTasks.activityInfo(shell, c);
        state.flags = PaneTasks.resizeable(info) ? state.flags & ~PanesContract.STATE_UNRESIZEABLE
                : state.flags | PanesContract.STATE_UNRESIZEABLE;
        // panezoom: first the size this app gets here (the tile's; the head unit's for one that can't resize), then an
        // output of that size. panefit: its fit's plan.
        standDown(PaneTasks.shape(info) | PaneFit.tuned(a.packageName));
        wake();
        // The app's first frame decides when the launcher reveals the pane. paneapps: on a fresh output where the pane
        // showed one already (see renderAnew)
        if (!renderAnew(PaneLayers.PROBE_LAUNCH)) startProbe(PaneLayers.PROBE_LAUNCH, output);
        promotedTask = -1;
        // The watchdog learns the app's task: the one here before (a replaced app moving out) is not this pane's.
        taskId = -1;
        launchAt = SystemClock.uptimeMillis();
        missingSince = 0L;
        set(PanesContract.PHASE_LAUNCHING, PanesContract.REASON_NONE);
        if (projection && takeScreen(PaneTasks.roots(), "running on the head unit")) {
            // projpane: its screen runs already (CarPlay's entry only closes itself then): it moved here, nothing starts.
            moveOthersOut(before, a.packageName);
            return;
        }
        long t0 = SystemClock.elapsedRealtimeNanos();
        int r = PaneTasks.start(intent, displayId, ownerUid / 100_000);
        logger.info("Pane " + key + ": start " + c.flattenToShortString() + " on display " + displayId + " -> " + r
                + " in " + (SystemClock.elapsedRealtimeNanos() - t0) / 1000 + " us"
                + (projection ? " (phone projection: the head unit's full size " + width + "x" + height + "@" + density
                        + ", scaled into the tile)"
                        : fixedSize ? " (can't resize: runs at the head unit's size " + width + "x" + height + ")" : "")
                + (plan != null && !projection ? " (fit " + PaneFit.modeName(mode()) + ": " + plan + ")" : ""));
        // projpane: CarPlay's service opens its screen with no display once the phone answers: on the head unit
        if (projection && r >= 0) screenUntil = SystemClock.uptimeMillis() + SCREEN_WAIT_MS;
        // paneapps: so may any app's entry (a splash) open its real screen: for a while that one comes here too
        if (!projection && r >= 0 && !PaneTasks.heldBack(r)) openedUntil = SystemClock.uptimeMillis() + OPENED_WAIT_MS;
        moveOthersOut(before, a.packageName);
        if (r < 0) {
            stopProbe(true);
            set(PanesContract.PHASE_REFUSED, PanesContract.REASON_START_FAILED);
        } else if (PaneTasks.heldBack(r)) {
            holdStart(intent, seq);
        }
        // Android focuses the display an app starts on; the head unit keeps focus until the pane is touched.
        host.refocusHeadUnit();
        host.watchSoon();
    }

    /**
     * panecam: BYD's camera app ({@link CameraApps}) is never this pane's. Its view is the head unit's (BYD's own rules
     * open it there: R, the 360 key, a turn signal, the radar), and on DiLink 5 it draws on a hardware plane a pane's
     * display never shows: put in a pane on a Sealion 7 it drew nothing, ended by itself, and was started here again
     * each time the pane showed. Nothing starts or moves here; the pane says why ({@link
     * PanesContract#REASON_CAMERA_VIEW}) and whatever ran here leaves, as for any start refused here.
     */
    private void refuseCamera(PaneApp a) {
        if (state.phase == PanesContract.PHASE_REFUSED && state.reason == PanesContract.REASON_CAMERA_VIEW
                && a.packageName.equals(state.packageName)) {
            publish(); // asked again (a take-back, a launcher's retry): said already
            return;
        }
        List<PaneTasks.Root> before = rootsHere(PaneTasks.roots());
        app = a;
        newApp();
        state.packageName = a.packageName;
        state.className = a.className;
        set(PanesContract.PHASE_REFUSED, PanesContract.REASON_CAMERA_VIEW);
        logger.info("Pane " + key + ": " + a.packageName + " is BYD's camera view; never started in a pane");
        moveOthersOut(before, null); // its own view too, should one be here: nothing of it stays in a pane
    }

    /** panecam: a root whose screen is BYD's camera view ({@link CameraApps}) stays where it is. */
    private static boolean cameraOnTop(PaneTasks.Root r) {
        return r.top != null && CameraApps.isCameraApp(r.top.getPackageName());
    }

    /**
     * panecam: BYD's camera view opened on this display (the pane's app started it here) is never this pane's app: it
     * goes to the head unit, in front, where the car shows it. Tried again {@link #OUT_RETRY_MS} apart.
     */
    private void evictCamera(PaneTasks.Root r, long now) {
        Long tried = outTried.get(r.id);
        if (tried != null && now - tried < OUT_RETRY_MS) return;
        outTried.put(r.id, now);
        boolean moved = PaneTasks.moveRoot(r.id, Display.DEFAULT_DISPLAY);
        logger.info("Pane " + key + ": " + r.top.getPackageName() + " (BYD's camera view) opened here; "
                + (moved ? "moved to the head unit" : "it did not move to the head unit"));
        host.watchSoon();
    }

    /**
     * projpane: the receiver's own video screen ({@link ProjectionApps#isScreen}), in a root of its own on the head
     * unit, comes here: one already running there (the pane then starts nothing), or the one its service opened there
     * for this pane's start (CarPlay's starts it with no display, and Android puts a new task on the head unit). It
     * relaunches here at the same size, as on the cluster. True once moved.
     */
    private boolean takeScreen(@Nullable List<PaneTasks.Root> roots, String why) {
        String pkg = app == null ? null : app.packageName;
        if (roots == null || !ProjectionApps.isProjection(pkg) || vd == null) return false;
        for (PaneTasks.Root r : roots) {
            if (r.displayId != Display.DEFAULT_DISPLAY || r.tasks.length != 1 || r.top == null) continue;
            if (!ProjectionApps.isScreen(pkg, r.top.getPackageName(), r.top.getClassName()) || !r.holdsPackage(pkg)) {
                continue;
            }
            if (!PaneTasks.moveRoot(r.id, displayId)) {
                logger.info("Pane " + key + ": " + pkg + "'s screen (task " + r.topTask() + ", " + why
                        + ") did not move here from the head unit");
                return false;
            }
            taskId = r.topTask();
            screenUntil = 0L;
            logger.info("Pane " + key + ": " + pkg + "'s screen (task " + taskId + ", " + why
                    + ") moved here from the head unit");
            host.refocusHeadUnit();
            host.watchSoon();
            return true;
        }
        return false;
    }

    /** panenav: a new app is put here (a launch, a demote): earlier held starts and move attempts are done with. */
    private int newApp() {
        heldUntil = 0L;
        heldTries = 0;
        heldForShown = null;
        if (heldRetry != null) handler.removeCallbacks(heldRetry); // panehealth
        heldRetry = null;
        startIntent = null;
        healGone();
        heal.forget();
        outTried.clear();
        openedUntil = 0L; // paneapps
        openedTakes = 0;
        headUnitBefore.clear();
        backUntil = 0L;
        leftLogged = null; // paneleft
        forgetSecure(); // panesecure
        return ++launchSeq;
    }

    /**
     * panesecure: a new screen or task shows here: its windows are read a few times ({@link #SECURE_LOOKS_MS}) for a
     * secure one, which Android draws black on this display. The same screen isn't read again. A new app or task
     * drops the old answer at once; another screen of the same app keeps it until its own look.
     */
    private void watchSecure() {
        String pkg = state.packageName;
        if (pkg == null || displayId <= 0) return;
        String k = pkg + "/" + state.className + "#" + taskId;
        if (k.equals(secureKey)) return;
        String was = secureKey;
        secureKey = k;
        if (was == null || !was.startsWith(pkg + "/") || !was.endsWith("#" + taskId)) {
            secureSeen = false;
            mirrorFailedFor = null;
            mirrorOff("a new app or task here", true);
            state.flags &= ~PanesContract.STATE_PROTECTED;
        }
        int gen = ++secureGen;
        for (long at : SECURE_LOOKS_MS) handler.postDelayed(() -> lookSecure(gen), at);
    }

    /** panesecure: one look at the app's windows; the launcher hears only a change. Host thread. */
    private void lookSecure(int gen) {
        if (gen != secureGen || vd == null || displayId <= 0 || state.phase != PanesContract.PHASE_RUNNING) return;
        String pkg = state.packageName;
        if (pkg == null) return;
        String hit = PaneWindows.secureOn(PaneWindows.windowsOf(pkg), displayId);
        if (hit != null && !secureSeen) {
            secureSeen = true;
            logger.info("Pane " + key + ": " + hit + " is a secure window (FLAG_SECURE) on display " + displayId
                    + ", which can't be secure: Android draws it black there");
        } else if (hit == null && secureSeen) {
            secureSeen = false;
            logger.info("Pane " + key + ": " + pkg + " shows no secure window here now");
        }
        updateMirror(hit != null ? "a secure window" : "no secure window");
    }

    /** panesecuremirror: the app and task here, which a failed mirror isn't tried again for. */
    private String appKey() {
        return state.packageName + "#" + taskId;
    }

    /**
     * panesecuremirror: the mirror on or off for the pane as it is now, and the launcher's cover to match
     * ({@link PanesContract#STATE_PROTECTED}: a secure window this pane can't show, so it offers full screen). Host
     * thread.
     */
    private void updateMirror(String why) {
        String pkg = state.packageName;
        String mode = PaneSecureMirror.modeNow();
        boolean failedBefore = PaneSecureMirror.refused() || appKey().equals(mirrorFailedFor);
        boolean want = vd != null && output != null && displayId > 0 && PaneSecureMirror.wanted(mode,
                Build.VERSION.SDK_INT, secureSeen, state.phase == PanesContract.PHASE_RUNNING, projection, parked, away,
                probe != null, failedBefore, output != null && output.copied());
        if (want && mirror.on() && mirror.generation != output.generation) mirrorOff("a new output", true);
        if (want && !mirror.on()) {
            String failed = mirror.start(layerName(), displayId, width, height, output, vd, handler);
            if (failed == null) {
                logger.info("Pane " + key + ": secure mirror on for " + pkg + " (layer stack " + displayId + ", "
                        + width + "x" + height + " -> " + output.width + "x" + output.height + "; " + why
                        + (PaneSecureMirror.MODE_ALWAYS.equals(mode) ? "; " + PaneSecureMirror.PROP + " always" : "") + ")");
                if (PaneSecureMirror.checkNow(mode)) {
                    PaneSecureMirror.check(key, displayId, width, height, handler, logger);
                }
            } else {
                mirrorFailedFor = appKey();
                logger.info("Pane " + key + ": secure mirror failed: " + failed + "; "
                        + (secureSeen ? "offering full screen" : "the pane draws as before"));
            }
        } else if (!want && mirror.on()) {
            mirrorOff(why, true);
        }
        // A probe watching the display holds the mirror back a moment: no cover meanwhile when it can still come.
        boolean mirrorMayCome = probe != null && !failedBefore && !projection && !(output != null && output.copied())
                && !PaneSecureMirror.MODE_OFF.equals(mode) && PaneSecureMirror.supported(Build.VERSION.SDK_INT);
        boolean cover = secureSeen && !mirror.on() && !mirrorMayCome;
        if (cover != ((state.flags & PanesContract.STATE_PROTECTED) != 0)) {
            if (cover) {
                state.flags |= PanesContract.STATE_PROTECTED;
                logger.info("Pane " + key + ": " + pkg + "'s secure window stays black in the pane; the launcher offers"
                        + " full screen");
            } else {
                state.flags &= ~PanesContract.STATE_PROTECTED;
            }
            publish();
        }
    }

    /**
     * panesecuremirror: the mirror goes. {@code restore}: the display renders into its output again; else the caller
     * gives it a surface of its own next (a probe, a new output, none when parking).
     */
    private void mirrorOff(String why, boolean restore) {
        if (!mirror.on()) return;
        mirror.stop(vd, restore && vd != null && output != null && !parked && probe == null ? output.target() : null,
                handler);
        logger.info("Pane " + key + ": secure mirror off (" + why + ")");
    }

    /** panesecure: the answer and any pending looks go (a new app, or the app no longer runs here). */
    private void forgetSecure() {
        secureKey = null;
        secureGen++;
        secureSeen = false;
        mirrorFailedFor = null;
        mirrorOff("the app left", true);
        state.flags &= ~PanesContract.STATE_PROTECTED;
    }

    /**
     * paneapps: an app whose entry (a splash) opens its real screen with no display, from its application or a
     * service, as Fotoo's does: Android puts that screen on the head unit, in a task of its own or with the entry's
     * task taken along, and the pane said the app "opened full screen instead" (log_QD45TYB6: ten starts, each on the
     * head unit within 150 ms, so the app never ran in its pane). For {@link #OPENED_WAIT_MS} after the start, a root of
     * just this app on the head unit that the start opened ({@link PaneTasks#openedForStart}) comes here, as CarPlay's
     * screen does ({@link #takeScreen}), at most {@link #OPENED_TAKES} times; never once Full screen was asked. It
     * relaunches here at the pane's size. True once moved.
     */
    private boolean takeOpened(@Nullable List<PaneTasks.Root> roots) {
        String pkg = app == null ? null : app.packageName;
        if (roots == null || pkg == null || vd == null || projection || openedTakes >= OPENED_TAKES) return false;
        int phase = state.phase;
        if (phase != PanesContract.PHASE_LAUNCHING && phase != PanesContract.PHASE_RUNNING
                && phase != PanesContract.PHASE_MOVED && phase != PanesContract.PHASE_ENDED) {
            return false;
        }
        for (PaneTasks.Root r : roots) {
            int task = r.topTask();
            if (!PaneTasks.openedForStart(r.displayId, r.tasks.length, r.standard(), r.holdsPackage(pkg), task, taskId,
                    headUnitBefore) || cameraOnTop(r)) { // panecam
                continue;
            }
            openedTakes++;
            if (!PaneTasks.moveRoot(r.id, displayId)) {
                logger.info("Pane " + key + ": " + pkg + " opened task " + task + " on the head unit for this pane's start;"
                        + " it did not move here (" + openedTakes + "/" + OPENED_TAKES + ")");
                return false;
            }
            taskId = task;
            missingSince = 0L;
            logger.info("Pane " + key + ": " + pkg + " opened task " + task + " on the head unit for this pane's start;"
                    + " moved here (" + openedTakes + "/" + OPENED_TAKES + ")");
            host.refocusHeadUnit();
            host.watchSoon();
            return true;
        }
        return false;
    }

    /**
     * paneapps: the launcher shows this pane again and asks for its app back ({@link PanesContract#APP_TAKE_BACK}).
     * Only for the app it holds, while that is away; the watchdog then takes it from where nothing shows it
     * ({@link #takeBack}) for {@link #BACK_WAIT_MS}, so a layout hiding a moment after this one showed still lets go.
     */
    private void askBack(PaneApp a) {
        String pkg = state.packageName;
        if (!shown || state.phase != PanesContract.PHASE_MOVED || pkg == null || !pkg.equals(a.packageName)) return;
        backUntil = SystemClock.uptimeMillis() + BACK_WAIT_MS;
        stayLogged = null; // paneleft
        host.watchSoon();
    }

    /**
     * paneapps: this pane's app comes back from where nothing shows it ({@link PaneTasks#takesBack}): the head unit's
     * background, where another pane replacing it had put it (Google Maps, which the drive layout's pane then called
     * "open full screen" for good, log_QD45TYB6), or a pane that is hidden now (the park and drive layouts sharing it:
     * each said "in another pane" until Bring back). Never a phone projection app. True once moved.
     */
    private boolean takeBack(@Nullable List<PaneTasks.Root> roots) {
        String pkg = state.packageName;
        if (roots == null || !shown || state.phase != PanesContract.PHASE_MOVED || projection || pkg == null
                || ProjectionApps.isProjection(pkg) || CameraApps.isCameraApp(pkg)) { // panecam
            backUntil = 0L;
            return false;
        }
        PaneTasks.Root r = where(roots);
        if (r == null || r.displayId == displayId || !r.holdsPackage(pkg) || cameraOnTop(r)) return false;
        boolean onPane = host.isPaneDisplay(r.displayId);
        String stay = PaneTasks.staysAway(r.displayId, r.visible, r.tasks.length, r.standard(), onPane,
                onPane && host.paneShows(r.displayId));
        if (stay != null) {
            // paneleft: the pane shows and asked for its app, which stays where it is: why, once per ask
            if (!stay.equals(stayLogged)) {
                stayLogged = stay;
                logger.info("Pane " + key + ": " + pkg + " stays on display " + r.displayId + " (" + stay + ")");
            }
            return false;
        }
        backUntil = 0L;
        int task = r.topTask();
        if (!moveHere(r, false)) {
            logger.info("Pane " + key + ": " + pkg + " (task " + task + ") did not move back here from display "
                    + r.displayId); // paneleft
            return false;
        }
        logger.info("Pane " + key + ": took task " + task + " (" + state.packageName + ") back from "
                + (onPane ? "a hidden pane" : "the head unit's background"));
        return true;
    }

    /**
     * panenav: Android held this start back ({@link PaneTasks#START_SWITCHES_CANCELED}): HOME was just pressed, or
     * BYD's reverse camera is up. The pane waits on as starting (not "opened elsewhere" while the app's own task waits
     * on the head unit) and asks again once starts are let through, until the app is here or another one is put here.
     * panehealth: ever further apart while it shows ({@link PaneHeal#heldDelayMs}), up to {@link PaneHeal#HELD_TRIES}
     * times (six in five-second steps ran out under a camera view that stayed up half a minute), and at once when BYD's
     * camera view closes ({@link #onViewClosed}).
     */
    private void holdStart(Intent intent, int seq) {
        heldTries++;
        long delay = PaneHeal.heldDelayMs(heldTries);
        heldUntil = SystemClock.uptimeMillis() + delay;
        launchAt = heldUntil; // its start time counts from when Android lets starts through
        // panehealth: covered while held: the frames here are the replaced app's, then the backdrop alone (the launch's
        // probe settled on the old app's last frame, and the pane showed its bare backdrop for the whole hold)
        covered(true);
        publish();
        logger.info("Pane " + key + ": Android held the start back (app switches stopped: HOME or the reverse camera); "
                + "asking again in " + delay + " ms (" + heldTries + "/" + PaneHeal.HELD_TRIES
                + "), covered meanwhile");
        if (heldRetry != null) handler.removeCallbacks(heldRetry);
        Runnable retry = () -> retryHeldStart(intent, seq);
        heldRetry = retry;
        handler.postDelayed(retry, delay);
    }

    private void retryHeldStart(Intent intent, int seq) {
        heldRetry = null;
        if (vd == null || seq != launchSeq || state.phase != PanesContract.PHASE_LAUNCHING) return;
        String pkg = app == null ? null : app.packageName;
        for (PaneTasks.Root here : rootsHere(PaneTasks.roots())) {
            if (here.holdsPackage(pkg)) {
                heldUntil = 0L; // Android ran the held start after all
                watchFirstFrame("Android ran its held start"); // panehealth
                return;
            }
        }
        if (!shown) {
            // Hidden (BYD's camera view over the home, which is what holds the starts back): the app would start out of
            // sight on a busy head unit (OverDrive Map's cold start under the view, car log 2026-12-16). It waits as
            // starting and asks again as soon as the pane shows.
            heldUntil = Long.MAX_VALUE;
            heldForShown = () -> retryHeldStart(intent, seq);
            logger.info("Pane " + key + ": held start of " + pkg + " waits for the pane to show");
            return;
        }
        int r = PaneTasks.start(intent, displayId, ownerUid / 100_000);
        logger.info("Pane " + key + ": held start of " + pkg + " asked again -> " + r);
        if (projection && r >= 0) screenUntil = SystemClock.uptimeMillis() + SCREEN_WAIT_MS; // projpane
        if (r < 0) {
            heldUntil = 0L;
            stopProbe(true);
            set(PanesContract.PHASE_REFUSED, PanesContract.REASON_START_FAILED);
        } else if (PaneTasks.heldBack(r) && PaneHeal.heldAgain(heldTries)) {
            holdStart(intent, seq);
        } else {
            heldUntil = 0L;
            launchAt = SystemClock.uptimeMillis();
            if (PaneTasks.heldBack(r)) {
                // panehealth: still held after every ask: it ends as a start that never came (Open again)
                logger.info("Pane " + key + ": held start of " + pkg + " still held back after " + heldTries
                        + " asks; it ends unless Android runs it");
            } else {
                if (!projection) openedUntil = launchAt + OPENED_WAIT_MS; // paneapps
                watchFirstFrame("its held start went through"); // panehealth
            }
        }
        host.refocusHeadUnit();
        host.watchSoon();
    }

    /**
     * panehealth: a start that went through after a hold: its first frame is looked for, so the pane's picture is its
     * app's and not the backdrop the launch's probe settled on meanwhile (its wait ran out while the start was held).
     */
    private void watchFirstFrame(String why) {
        if (vd == null || probe != null || parked || away || !covered()) return;
        if (!renderAnew(PaneLayers.PROBE_LAUNCH)) startProbe(PaneLayers.PROBE_LAUNCH, output);
        logger.info("Pane " + key + ": waits for the first frame of " + (app == null ? state.packageName
                : app.packageName) + " (" + why + ")");
    }

    /**
     * Full screen on the head unit: the pane menu's Full screen, and (panezoom) the launcher opening this pane's app
     * from the dock, the drawer, a tile or a widget, which used to start it and let Android move it out of the pane by
     * itself. The app comes back to the pane when the pane shows again.
     */
    void promote() {
        List<PaneTasks.Root> roots = PaneTasks.roots();
        PaneTasks.Root r = topRoot(roots);
        if (r == null) {
            logger.info("Pane " + key + ": full screen asked, but nothing runs here");
            return;
        }
        int task = r.topTask();
        // An app that takes the move live (it handles size changes itself, as map apps do to keep their map) reads its
        // Display again while it relayouts on the head unit, within milliseconds: this display has the head unit's size
        // by then. One Android relaunches on the move starts over there and gets it after the move (no relaunch here).
        boolean live = handlesResize(r);
        if (live) headUnitSize();
        if (PaneTasks.moveRoot(r.id, Display.DEFAULT_DISPLAY)) {
            promotedTask = task;
            taskId = task;
            PaneTasks.focusTask(task);
            set(PanesContract.PHASE_PROMOTED, PanesContract.REASON_NONE);
            logger.info("Pane " + key + ": promoted task " + task + (live ? " (moved live)" : ""));
            standIn("its app went full screen");
        } else if (live) {
            standDown(shape); // it stays: the pane's size again
        }
        host.watchSoon();
    }

    /** Whether the root's top activity takes a change of screen size without being relaunched. */
    private boolean handlesResize(PaneTasks.Root r) {
        ActivityInfo info = r.top == null ? null : PaneTasks.activityInfo(shell, r.top);
        return info != null && (info.configChanges & ActivityInfo.CONFIG_SCREEN_SIZE) != 0;
    }

    /**
     * The display takes the head unit's app size and density while its app is still on it, just before the move. Its
     * output keeps the last frame: the frames of the other size are not the output's (and the launcher is leaving).
     */
    private void headUnitSize() {
        int[] hu = headUnit();
        if (hu == null) return;
        if (probe != null) stopProbe(true);
        setDisplaySize(hu[0], hu[1], hu[2]);
    }

    /** Moves {@code task} (or the head unit's front app) into this pane. */
    void demote(int task, String launcherPackage) {
        List<PaneTasks.Root> roots = PaneTasks.roots();
        if (roots == null || vd == null) return;
        PaneTasks.Root r;
        if (task == -2) task = promotedTask;
        if (task > 0) {
            r = PaneTasks.rootOf(roots, task);
        } else {
            r = PaneTasks.front(roots, Display.DEFAULT_DISPLAY, launcherPackage, "com.android.systemui");
        }
        // Only a root holding just that one task moves: another app is never dragged along.
        if (r == null || r.tasks.length != 1 || r.displayId == displayId) return;
        if (cameraOnTop(r)) {
            // panecam: BYD's camera view stays on the head unit; the pane keeps what it had
            logger.info("Pane " + key + ": " + r.top.getPackageName() + " is BYD's camera view; not moved here");
            return;
        }
        boolean receiver = r.top != null && ProjectionApps.isProjection(r.top.getPackageName());
        if (receiver) {
            // carplay: a phone projection app stays where it is (see launch); the pane keeps what it had. projpane: but
            // this pane's own receiver comes back from full screen, while the head unit is landscape.
            boolean own = projection && promotedTask > 0 && r.holds(promotedTask);
            if (!own || host.upright()) {
                logger.info("Pane " + key + ": " + r.top.getPackageName() + " is a phone projection app; not moved here"
                        + (own ? " while the head unit stands upright" : ""));
                return;
            }
        }
        int moving = r.topTask();
        if (moveHere(r, receiver)) logger.info("Pane " + key + ": demoted task " + moving + " (" + state.packageName + ")");
    }

    /**
     * Moves root {@code r} (one task) here as this pane's app, at the size it gets here: a demote, and (paneapps) its
     * own app taken back. True once moved.
     */
    private boolean moveHere(PaneTasks.Root r, boolean receiver) {
        newApp(); // panenav: what was here before goes once it is here (watch)
        projection = receiver; // projpane
        screenUntil = 0L;
        if (r.top != null) {
            // panenav: by the name the launcher knows it by (OverDrive Map's, not OverDrive's)
            state.packageName = PaneMap.packageOf(r.top);
            state.className = r.top.getClassName();
            app = new PaneApp(state.packageName, null);
        }
        return moveIn(r);
    }

    /**
     * Moves root {@code r} here for the app this pane holds, at the size it gets here, and waits for its first frame as
     * a start does. True once moved.
     */
    private boolean moveIn(PaneTasks.Root r) {
        int moving = r.topTask();
        // panezoom: the size it gets here first (see launch). panefit: its fit's plan.
        standDown(shapeOf(r.top));
        wake();
        // paneapps; panehealth: shown once it drew here (Android relaunches it for this display), not on the first
        // frame, which was often the backdrop alone while it did
        if (!renderAnew(PaneLayers.PROBE_MOVE)) startProbe(PaneLayers.PROBE_MOVE, output);
        boolean moved = PaneTasks.moveRoot(r.id, displayId);
        if (moved) {
            taskId = moving;
            promotedTask = -1;
            launchAt = SystemClock.uptimeMillis();
            missingSince = 0L;
            set(PanesContract.PHASE_LAUNCHING, PanesContract.REASON_NONE);
            host.refocusHeadUnit();
        } else {
            stopProbe(true);
        }
        host.watchSoon();
        return moved;
    }

    /**
     * panestay: Android refused a screen of task {@code task} on this pane's display and opened it on the head unit;
     * SystemUI says "App does not support launch on secondary displays." On Android 10 and 11 a virtual display that the
     * system doesn't own takes a screen only from a caller holding INTERNAL_SYSTEM_WINDOW (the pane's own start, made as
     * the shell) or a screen declared allowEmbedded ({@code ActivityStackSupervisor.isCallerAllowedToLaunchOnDisplay}).
     * An app's own action in the pane (a new screen, a player, its settings) is neither, so Android takes the app's
     * whole task to the head unit ({@code ActivityStarter.setTaskFromSourceRecord}, "launchToSide"), or opens a new task
     * there. The pane's own app comes straight back here, with the new screen, at most {@link #REFUSED_TAKES} times a
     * minute; another app opened from it stays on the head unit. Host thread.
     */
    void launchRefused(int task, @Nullable ComponentName top, @Nullable ComponentName base) {
        if (vd == null || task <= 0) return;
        long now = SystemClock.uptimeMillis();
        if (now - refusedSince >= REFUSED_PER_MS) {
            refusedSince = now;
            refusedTakes = 0;
            refusedUserTakes = 0;
        }
        String pkg = state.packageName;
        boolean own = PaneTasks.refusedOwn(task, taskId, pkg, top == null ? null : PaneMap.packageOf(top),
                base == null ? null : PaneMap.packageOf(base));
        String screen = top == null ? "a screen" : top.flattenToShortString();
        // paneedit: a screen the driver opened (editing, searching) has a cap of its own
        String cause = PaneTasks.refusedCause(touchedAt, imeAt, now, USER_ACTION_MS);
        boolean byUser = cause != null;
        // panecam: BYD's camera view opened from the pane's app is where it belongs
        String stay = top != null && CameraApps.isCameraApp(top.getPackageName()) ? "BYD's camera view"
                : PaneTasks.refusedStays(projection, state.phase, pkg != null, own,
                        byUser ? refusedUserTakes : refusedTakes, byUser ? REFUSED_USER_TAKES : REFUSED_TAKES);
        String why = " (not embeddable there" + (byUser ? ", " + cause : ", the app opened it by itself") + ")";
        refusedWaitUntil = 0L;
        if (stay != null) {
            logger.info("Pane " + key + ": Android refused " + screen + " on display " + displayId
                    + why + " and opened task " + task + " on the head unit; it stays (" + stay + ")");
            host.watchSoon();
            return;
        }
        PaneTasks.Root r = PaneTasks.rootOf(PaneTasks.roots(), task);
        if (r == null || r.displayId == displayId) {
            host.watchSoon();
            return;
        }
        if (r.displayId != Display.DEFAULT_DISPLAY || r.tasks.length != 1) {
            logger.info("Pane " + key + ": Android refused " + screen + " on display " + displayId + "; task " + task
                    + " stays on display " + r.displayId + (r.tasks.length != 1 ? " (" + r.tasks.length
                    + " tasks in its root)" : ""));
            host.watchSoon();
            return;
        }
        if (cameraOnTop(r)) {
            // panecam: BYD's camera view is on top of it now: where it belongs
            logger.info("Pane " + key + ": Android refused " + screen + " on display " + displayId + "; task " + task
                    + " stays on the head unit (BYD's camera view)");
            host.watchSoon();
            return;
        }
        int takes = byUser ? ++refusedUserTakes : ++refusedTakes;
        boolean moved = moveIn(r);
        logger.info("Pane " + key + ": Android refused " + screen + " on display " + displayId + why
                + " and opened task " + task + " on the head unit; "
                + (moved ? "brought back here (" + takes + "/" + (byUser ? REFUSED_USER_TAKES : REFUSED_TAKES)
                        + " this minute)" : "it did not move back here"));
    }

    void key(int keyCode) {
        if (keyCode != android.view.KeyEvent.KEYCODE_BACK) return;
        PaneInput.key(displayId, keyCode);
    }

    /** Binder thread. */
    void touch(TouchBatch b) {
        touchedAt = SystemClock.uptimeMillis(); // paneedit
        synchronized (inputLock) {
            input.event(b, displayId, width, height);
        }
    }

    // ── Size ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * The launcher's size for this pane (its tile, at the head unit's density). The display takes its app's plan for
     * it (panefit: {@link #planned}), unless it stands in for the head unit (panezoom: {@link #away}); then it applies
     * when an app comes back. An app that can't resize keeps the head unit's size, which may have changed (a
     * display-size setting).
     */
    void resize(int w, int h, int dpi) {
        if (vd == null || !PanesContract.validSize(w, h, dpi)) return;
        askedWidth = w;
        askedHeight = h;
        askedDensity = dpi;
        if (away) return;
        int[] s = planned();
        resizeDisplay(s[0], s[1], s[2]);
        publish(); // panefit: the plan may differ at the same size
    }

    /**
     * panefit: the owner's fit for {@code pkg}, from the launcher's pane menu. While that app runs here the display
     * takes its new plan at once (the app relayouts once); otherwise it applies when the app comes here.
     */
    void setFit(String pkg, int mode) {
        if (vd == null || pkg == null || !PaneFit.choosable(mode)) return;
        if (pkg.equals(fitPkg) && mode == fitMode) return;
        fitPkg = pkg;
        fitMode = mode;
        if (!pkg.equals(fitApp()) || away || app == null) {
            publish();
            return;
        }
        logger.info("Pane " + key + ": fit " + PaneFit.modeName(mode) + " for " + pkg);
        standDown(shape);
    }

    /**
     * panesize: the owner's Size for {@code pkg}, from the launcher's pane menu or Layouts & panes: the density its fit
     * plans, scaled. While that app runs here the display takes it at once (the app relayouts once); otherwise it
     * applies when the app comes here.
     */
    void setSize(String pkg, int percent) {
        if (vd == null || pkg == null || !PaneFit.sizeChoosable(percent)) return;
        if (pkg.equals(sizePkg) && percent == sizePercent) return;
        sizePkg = pkg;
        sizePercent = percent;
        if (!pkg.equals(fitApp()) || away || app == null) {
            publish();
            return;
        }
        logger.info("Pane " + key + ": size " + PaneFit.sizeName(percent) + " for " + pkg);
        standDown(shape);
    }

    /**
     * panefit: whether the launcher lays this pane's layers out by their fit (contract 2); panesize: and sends the
     * owner's Size per app (contract 3). A change re-plans the app here, so a launcher that went back to an older one
     * gets the pane's size and density again.
     */
    void setAware(boolean fits, boolean sizes) {
        if (fitAware == fits && sizeAware == sizes) return;
        fitAware = fits;
        sizeAware = sizes;
        if (vd != null && !away && app != null) standDown(shape);
    }

    /**
     * panefit: the app this pane's fit is for: the one put here (by the launcher's name for it), else the one on top.
     * Another app it opens on top for a while (a sign-in page, say) shows at its fit.
     */
    @Nullable
    private String fitApp() {
        return app != null && app.packageName != null ? app.packageName : state.packageName;
    }

    /** panefit: the owner's fit for the app here: the launcher's for it, else Auto. */
    private int mode() {
        String pkg = fitApp();
        return pkg != null && pkg.equals(fitPkg) ? fitMode : PaneFit.MODE_AUTO;
    }

    /** panesize: the owner's Size for the app here: the launcher's for it, else Auto (also for an older launcher). */
    private int size() {
        if (!sizeAware) return PaneFit.SIZE_AUTO;
        String pkg = fitApp();
        return pkg != null && pkg.equals(sizePkg) ? sizePercent : PaneFit.SIZE_AUTO;
    }

    /**
     * panefit: this pane's display changed: once it has settled ({@link #TURN_SETTLE_MS} after the last change, so a
     * resize of ours and Android's own turn after it read as one), {@link #checkTurn} sees whether its app turned it.
     */
    void onDisplayChanged() {
        if (vd == null) return;
        handler.removeCallbacks(turnCheck);
        handler.postDelayed(turnCheck, TURN_SETTLE_MS);
    }

    private final Runnable turnCheck = this::checkTurn;

    /**
     * panefit: Android turned this pane's display (rotation 90 or 270): its app asked for the other orientation at run
     * time, as a portrait app on phones does in a landscape window, or a video going landscape in a phone column.
     * Android 10 then shows it turned inside the display, letterboxed in black. With Auto the display takes the shape
     * the app asks for (the phone column, or the pane as it is), at most {@link #MAX_TURNS} times a minute.
     */
    private void checkTurn() {
        if (vd == null || away || projection || !fitAware || app == null) return;
        // its own Display: the shell context's DisplayManager can't make one for a display other than the head unit's
        Display d = vd.getDisplay();
        if (d == null) return;
        int r = d.getRotation();
        int asks = PaneFit.asks(r == android.view.Surface.ROTATION_90 || r == android.view.Surface.ROTATION_270,
                height > width);
        if (asks == 0 || (shape & asks) != 0) return;
        if (mode() != PaneFit.MODE_AUTO) {
            logger.info("Pane " + key + ": " + state.packageName + " turned its display; its fit is "
                    + PaneFit.modeName(mode()) + ", so it stays");
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - turnedAt > TURNS_MS) turns = 0;
        turnedAt = now;
        if (++turns > MAX_TURNS) {
            if (turns == MAX_TURNS + 1) logger.info("Pane " + key + ": " + state.packageName + " keeps turning its display; "
                    + "its fit stays");
            return;
        }
        logger.info("Pane " + key + ": " + state.packageName + " turned its display "
                + (asks == PaneFit.SHAPE_ASKS_PORTRAIT ? "upright" : "landscape") + "; the display follows");
        standDown((shape & ~PaneFit.SHAPE_ASKS) | asks);
    }

    /** panefit: the shape of {@code top}, the activity an app comes here with; 0 when unknown. */
    private int shapeOf(@Nullable ComponentName top) {
        if (top == null) return 0;
        return PaneTasks.shape(PaneTasks.activityInfo(shell, top)) | PaneFit.tuned(PaneMap.packageOf(top));
    }

    /**
     * panefit: the size and density ({@code {w, h, dpi}}) of the display for the app here, and its fit in the state.
     * A phone projection receiver runs at the head unit's real size whatever the fit (projpane). Every other app gets
     * its fit's plan from the launcher's size, the head unit's app area and its {@link #shape}, at the owner's Size
     * for it (panesize: the density scaled, never the size); for a launcher that doesn't lay layers out by their fit,
     * the plan from before panefit (the launcher's size, or the head unit's app size for an app that can't resize).
     */
    private int[] planned() {
        int[] hu = headUnit();
        state.fitMode = fitAware ? mode() : PaneFit.MODE_UNSET;
        if (projection) {
            plan = null;
            fixedSize = hu != null;
            state.fitKind = hu != null ? PaneFit.KIND_SCALED : PaneFit.KIND_FILL;
            state.fitShape = shape | PaneFit.SHAPE_PROJECTION;
            state.sizePercent = sizeAware ? PaneFit.SIZE_AUTO : PaneFit.SIZE_UNSET; // panesize: the head unit's density
            return hu != null ? hu : new int[] {askedWidth, askedHeight, askedDensity};
        }
        int hw = hu == null ? 0 : hu[0];
        int hh = hu == null ? 0 : hu[1];
        int hd = hu == null ? 0 : hu[2];
        // Nothing here yet: the pane as it is, until an app comes with its shape
        PaneFit.Plan p = fitAware && app != null
                ? PaneFit.plan(askedWidth, askedHeight, askedDensity, hw, hh, hd, shape, mode(), size())
                : PaneFit.legacy(askedWidth, askedHeight, askedDensity, hw, hh, hd, app != null ? shape : 0);
        plan = p;
        fixedSize = p.kind == PaneFit.KIND_SCALED;
        state.fitKind = p.kind;
        state.fitShape = shape;
        state.sizePercent = sizeAware ? p.size : PaneFit.SIZE_UNSET; // panesize: Auto for an app that keeps its density
        return new int[] {p.width, p.height, p.densityDpi};
    }

    /**
     * Relayouts the app once at the new size: a new output generation, which the display renders into after the
     * relayout settled. The launcher keeps showing the previous generation until then.
     */
    private void resizeDisplay(int w, int h, int dpi) {
        if (vd == null || !PanesContract.validSize(w, h, dpi)) return;
        if (w == width && h == height && dpi == density && next == null) return;
        synchronized (inputLock) {
            input.cancel();
        }
        PaneLayers.Output target = next != null && next != output && next.width == w && next.height == h ? next
                : PaneLayers.output(layerName(), ++generation, w, h);
        if (next != null && next != output && next != target) retired.add(next);
        next = target;
        // The probe sees the relayout; the new layer gets the first settled frame.
        mirrorOff("a resize", false); // panesecuremirror: back once it settles
        retireProbe(probe);
        probe = new PaneLayers.Probe(PaneLayers.PROBE_RESIZE, w, h, backdropArgb, handler, this);
        try {
            vd.setSurface(probe.surface());
            vd.resize(w, h, dpi);
        } catch (Throwable t) {
            logger.warn("Pane " + key + ": resize failed: " + t);
        }
        width = w;
        height = h;
        density = dpi;
        parked = false;
        state.width = w;
        state.height = h;
        state.densityDpi = dpi;
        state.flags &= ~PanesContract.STATE_PARKED;
        publish();
        PaneSurface s = nextSurface();
        if (s != null) host.sendSurface(this, s);
    }

    /**
     * projpane-diag: this pane's display, tile and fit now, for the placement log of the receiver's screen (task
     * {@code task}); null once that screen no longer runs here: the pane ended, or it went full screen or elsewhere.
     */
    @Nullable
    private ProjectionPlacementLog.Geometry placementNow(int task) {
        if (vd == null || away || !projection || taskId != task || state.phase != PanesContract.PHASE_RUNNING) {
            return null;
        }
        return new ProjectionPlacementLog.Geometry(displayId, width, height, density, askedWidth, askedHeight,
                fixedSize, state.fitMode, state.fitKind, state.flags);
    }

    // ── panezoom: the head unit's size ───────────────────────────────────────────────────────────────────────────

    /** The head unit's app area and density: what an app gets there full screen; null when unreadable. */
    @Nullable
    private int[] headUnit() {
        // projpane: a projection receiver's window is the head unit's full screen, laid out under both bars
        if (projection) return host.headUnitReal();
        try {
            Display d = displays.getDisplay(Display.DEFAULT_DISPLAY);
            if (d == null) return null;
            android.graphics.Point p = new android.graphics.Point();
            d.getSize(p);
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            d.getMetrics(m);
            return PanesContract.validSize(p.x, p.y, m.densityDpi) ? new int[] {p.x, p.y, m.densityDpi} : null;
        } catch (Throwable unreadable) {
            return null;
        }
    }

    /** Resizes the display while it renders nowhere (parked): the next wake makes an output of the new size. */
    private void setDisplaySize(int w, int h, int dpi) {
        if (vd == null || (w == width && h == height && dpi == density)) return;
        try {
            vd.resize(w, h, dpi);
        } catch (Throwable t) {
            logger.warn("Pane " + key + ": resize failed: " + t);
            return;
        }
        width = w;
        height = h;
        density = dpi;
        state.width = w;
        state.height = h;
        state.densityDpi = dpi;
    }

    /**
     * The pane's app went to the head unit: the display, empty now, parks and takes the head unit's app size and
     * density until an app is put back ({@link #away}). Never shown meanwhile: the launcher covers a pane whose app is
     * elsewhere.
     */
    private void standIn(String why) {
        if (vd == null || away) return;
        away = true;
        if (probe != null) stopProbe(false);
        if (next != null && next != output) {
            retired.add(next);
            next = null;
        }
        if (!parked) {
            mirrorOff("standing in for the head unit", false); // panesecuremirror
            parked = true;
            try {
                vd.setSurface(null);
            } catch (Throwable ignored) {
                // It renders on into the last output; nothing shows it.
            }
            state.flags |= PanesContract.STATE_PARKED;
        }
        int[] hu = headUnit();
        if (hu != null) setDisplaySize(hu[0], hu[1], hu[2]);
        publish();
        logger.info("Pane " + key + ": " + why + "; display " + displayId + " stands in for the head unit at " + width
                + "x" + height + "@" + density);
    }

    /**
     * An app of {@code shape} comes into this pane: the display first takes the size the app gets here, its fit's
     * plan ({@link #planned}). One that can resize gets one from the launcher's (the tile's); one that can't (see
     * {@link #fixedSize}) the head unit's app size, so its size never changes between the pane and full screen.
     */
    private void standDown(int shape) {
        if (vd == null) return;
        away = false;
        this.shape = shape;
        int[] s = planned();
        int w = s[0];
        int h = s[1];
        int dpi = s[2];
        if (w == width && h == height && dpi == density) {
            publish(); // back from standing in, or a new fit at the same size
            return;
        }
        if (parked) {
            setDisplaySize(w, h, dpi);
            publish();
        } else {
            resizeDisplay(w, h, dpi);
        }
    }

    /**
     * panezoom: the roots of other apps that were on this display before {@code pkg} was started here (the app it
     * replaces) go to the head unit's background, as they do when the pane is released. Left under it, the old app
     * showed in the tile again as soon as the new one went full screen. panecam: null moves every root.
     */
    private void moveOthersOut(List<PaneTasks.Root> before, @Nullable String pkg) {
        for (PaneTasks.Root r : before) {
            if (r.holdsPackage(pkg)) continue;
            if (r.holdsPackage(ProjectionApps.CARPLAY)) host.handOverCarPlay("replaced in pane " + key); // projpane
            boolean moved = host.toBackground(r); // panenav: also where Android 10's background move is missing
            logger.info("Pane " + key + ": " + nameOf(r)
                    + (moved ? " left for the head unit's background (replaced)" : " stays (no background move here)"));
        }
    }

    private static String nameOf(PaneTasks.Root r) {
        return r.top == null ? "root " + r.id : r.top.getPackageName();
    }

    /**
     * panenav: roots under this pane's app ({@code pkg}) on its display go to the head unit's background: an app it
     * replaced that Android brought back under it (a held start it ran late, a demote over another app). Left there,
     * the tile showed it as this pane's app the moment the app went full screen or ended.
     */
    private void clearUnder(List<PaneTasks.Root> roots, String pkg, long now) {
        for (PaneTasks.Root r : PaneTasks.under(rootsHere(roots), x -> x.holdsPackage(pkg))) {
            Long tried = outTried.get(r.id);
            if (tried != null && now - tried < OUT_RETRY_MS) continue;
            outTried.put(r.id, now);
            if (r.holdsPackage(ProjectionApps.CARPLAY)) host.handOverCarPlay("under " + pkg + " in pane " + key); // projpane
            boolean moved = host.toBackground(r);
            logger.info("Pane " + key + ": " + nameOf(r) + (moved ? " left for the head unit's background (under "
                    + pkg + ")" : " stays under " + pkg + " (no background move here)"));
        }
    }

    private void startProbe(int kind, PaneLayers.Output target) {
        if (vd == null) return;
        mirrorOff("a " + kindName(kind) + " probe", false); // panesecuremirror: back once it settles
        retireProbe(probe);
        // panes: a newer layer the launcher already has (a wake's) stays the one the probe switches to
        if (target == output && next != null && next != output) target = next;
        else if (next != null && next != output && next != target) retired.add(next);
        next = target;
        probe = new PaneLayers.Probe(kind, width, height, backdropArgb, handler, this);
        try {
            vd.setSurface(probe.surface());
        } catch (Throwable t) {
            stopProbe(true);
        }
    }

    /** Ends a probe early; {@code restore} puts the display back on its output. */
    private void stopProbe(boolean restore) {
        PaneLayers.Probe p = probe;
        probe = null;
        if (restore && vd != null && !parked) {
            PaneLayers.Output target = next != null ? next : output;
            adopt(target);
        }
        retireProbe(p);
    }

    /** Closes a probe a little after the display left it: the surface switch lands a frame or so later. */
    private void retireProbe(PaneLayers.Probe p) {
        if (p == null) return;
        p.stop();
        handler.postDelayed(p::release, 250L);
    }

    @Override
    public void onSettled(PaneLayers.Probe p, boolean content) {
        if (p != probe) return;
        probe = null;
        PaneLayers.Output target = next != null ? next : output;
        adopt(target);
        // The display switches surfaces asynchronously: SurfaceFlinger may compose one more frame into the reader.
        handler.postDelayed(p::release, 250L);
        int gen = output.generation;
        // panehealth: the backdrop alone after the longest wait: the pane stays covered until a frame of its app. A
        // resize says nothing of what the app draws: it leaves the cover as it is.
        boolean resize = p.kind == PaneLayers.PROBE_RESIZE;
        boolean blank = !resize && !content && p.bare;
        boolean shows = resize ? p.frames > 0 && !p.bare : !blank; // something of its app is on the display
        // Named once its first frame is there. Older outputs are no longer rendered into; the launcher's own copies keep
        // their last frames until it lets them go.
        output.whenDrawn(handler, () -> {
            if (output == null || output.generation != gen) return;
            state.frameGeneration = gen;
            // panehealth: in the state naming the frame, so it never shows uncovered; a start still held stays covered
            if (blank || shows) covered(blank || startHeld());
            publish();
            host.sendFrame(this, gen);
            retireBefore(gen);
            updateMirror("the display settled"); // panesecuremirror
            // panehealth: covered with nothing looking (or a look waited for this probe, which saw nothing of the
            // app): the shown pane's running app is looked at, and brought back
            String after = lookAfter;
            lookAfter = null;
            if ((blank || (after != null && !shows)) && shown && !away && state.phase == PanesContract.PHASE_RUNNING) {
                check(blank ? "its picture was empty" : after);
            }
        });
        String waited = !p.waited ? "" : p.bare ? ", still its backdrop alone after the longest wait" : ", once it drew";
        String why = p.kind == PaneLayers.PROBE_CHECK && checkWhy != null ? " (" + checkWhy + ")" : "";
        logger.info("Pane " + key + ": settled " + kindName(p.kind) + why + " in " + p.ageMs() + " ms after " + p.frames
                + " frame(s)" + (content ? "" : " (no content yet)") + waited + ", output gen " + gen
                + (blank ? "; covered until " + state.packageName + " draws" : ""));
        if (shows && !startHeld()) healed(); // panehealth
        // panehealth: drawn in part (not a launch: its first frames may be), as when a watch saw it so
        if (shows && p.kind != PaneLayers.PROBE_LAUNCH && PaneLayers.partly(p.rows)) {
            partDrawn(p.rows, p.frames, kindName(p.kind));
        }
    }

    /** panehealth: the pane's start waits for Android to let it through (its picture is no frame of its app yet). */
    private boolean startHeld() {
        return state.phase == PanesContract.PHASE_LAUNCHING && heldUntil > SystemClock.uptimeMillis();
    }

    /**
     * panewake: the display still shows nothing but its backdrop at the probe's deadline: the launcher keeps its cover
     * until the app draws ({@link PaneLayers#verdict}). Revealed, that frame was a black pane. panehealth: and while
     * the pane shows its running app, that app is brought back ({@link #beginHeal}), the probe waiting as long as that
     * takes.
     */
    @Override
    public void onAwaiting(PaneLayers.Probe p) {
        if (p != probe) return;
        covered(true);
        publish();
        if (shown && !away && state.phase == PanesContract.PHASE_RUNNING) {
            beginHeal(p);
            return;
        }
        logger.info("Pane " + key + ": " + state.packageName + " drew nothing in " + p.ageMs() + " ms of a "
                + kindName(p.kind) + " (" + p.frames + " frame(s), the backdrop alone); covered until it draws, "
                + "at most " + PaneLayers.AWAIT_MS / 1000 + " s");
    }

    // ── panehealth: a shown pane that draws nothing of its app gets it back ──────────────────────────────────────

    /** panehealth: the launcher's cover over a pane whose display draws its backdrop alone, on or off (no publish). */
    private void covered(boolean on) {
        state.flags = on ? state.flags | PanesContract.STATE_HEALING : state.flags & ~PanesContract.STATE_HEALING;
    }

    private boolean covered() {
        return (state.flags & PanesContract.STATE_HEALING) != 0;
    }

    /**
     * panehealth: the shown pane's running app draws nothing here (probe {@code p} sees the backdrop alone past its
     * deadline): covered, the probe waits as long as it takes, and the steps of {@link PaneHeal} follow while nothing
     * comes. The app's window state, read once, says why and how long the first wait is.
     */
    private void beginHeal(PaneLayers.Probe p) {
        p.awaitUntil(Long.MAX_VALUE);
        if (heal.active()) return;
        int win = windowState();
        long now = SystemClock.uptimeMillis();
        long at = heal.begin(now, win == PaneWindows.WINDOW_DRAWN, !projection);
        logger.info("Pane " + key + ": " + state.packageName + " shows nothing here (" + p.frames + " frame(s) of the"
                + " backdrop alone in " + p.ageMs() + " ms of a " + kindName(p.kind) + "; " + PaneWindows.stateName(win)
                + "); covered while it is brought back, first step in " + (at - now) + " ms");
        scheduleHeal();
    }

    /** panehealth: the app's window on this display ({@link PaneWindows#stateOn}); one in-process dump. */
    private int windowState() {
        String pkg = PaneMap.processOf(state.packageName);
        return pkg == null ? PaneWindows.WINDOW_UNKNOWN : PaneWindows.stateOn(PaneWindows.windowsOf(pkg), displayId);
    }

    private void scheduleHeal() {
        handler.removeCallbacks(healStep);
        long at = heal.nextAt();
        if (at >= 0L) handler.postAtTime(healStep, at);
    }

    /** panehealth: the next step, while the shown pane still draws nothing of its running app. Host thread. */
    private void healStep() {
        if (vd == null || !heal.active()) return;
        if (!shown || away || state.phase != PanesContract.PHASE_RUNNING) {
            heal.end();
            return;
        }
        long now = SystemClock.uptimeMillis();
        int step = heal.due(now);
        if (step == PaneHeal.NONE) {
            scheduleHeal();
            return;
        }
        int win = windowState();
        String still = state.packageName + " still shows nothing " + (now - heal.since()) / 1000 + " s on ("
                + PaneWindows.stateName(win) + ")";
        switch (step) {
            case PaneHeal.REWAKE:
                rewake(still);
                break;
            case PaneHeal.RESTART:
            case PaneHeal.RELAUNCH:
                startAgain(still, step == PaneHeal.RELAUNCH);
                break;
            default:
                logger.info("Pane " + key + ": " + still + "; nothing more is tried: covered until it draws, and looked"
                        + " at again when the pane shows again");
                break;
        }
        // A probe watches for its first frame throughout (a re-wake's own, else the one that saw nothing)
        if (probe == null && !parked) check("a heal step");
        scheduleHeal();
    }

    /**
     * panehealth: its display off ({@link PaneHeal#REWAKE_OFF_MS}) and on again: Android stops the app (the display's
     * off token), then starts and resumes it into a fresh output, as parking and waking do. No app switch hold stops
     * that, unlike a start; a woken app draws anew.
     */
    private void rewake(String still) {
        logger.info("Pane " + key + ": " + still
                + "; its display turns off and on again, so Android stops and starts it");
        stopWatch();
        if (probe != null) stopProbe(false);
        if (next != null && next != output) {
            retired.add(next);
            next = null;
        }
        mirrorOff("a re-wake", false); // panesecuremirror
        parked = true;
        try {
            vd.setSurface(null);
        } catch (Throwable ignored) {
            // It renders on; the start that follows still brings the app back.
        }
        handler.removeCallbacks(rewakeOn);
        handler.postDelayed(rewakeOn, PaneHeal.REWAKE_OFF_MS);
    }

    private void rewakeOn() {
        // Hidden meanwhile: it stays off, as a parked pane, and wakes when it shows
        if (vd == null || !parked || !shown) return;
        wake();
        PaneLayers.Probe p = probe;
        if (p != null && heal.active()) p.awaitUntil(Long.MAX_VALUE);
    }

    /**
     * panehealth: the app's start again on this display: its task to the front and resumed (an app that waits for an
     * intent gets one), or with {@code relaunch} its task cleared and its entry started anew. A start Android holds
     * back is not asked again here: the next step comes anyway.
     */
    private void startAgain(String still, boolean relaunch) {
        Intent i = startIntent();
        if (i == null) {
            logger.info("Pane " + key + ": " + still + "; nothing to start it with");
            return;
        }
        if (relaunch) i = new Intent(i).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
        int r = PaneTasks.start(i, displayId, ownerUid / 100_000);
        logger.info("Pane " + key + ": " + still + "; " + (relaunch ? "relaunched here (its task cleared, started anew)"
                : "started again here (its task to the front)") + " -> " + r
                + (PaneTasks.heldBack(r) ? " (held back: app switches stopped)" : ""));
        host.refocusHeadUnit();
        host.watchSoon();
    }

    /** panehealth: the intent the pane's app was started with, else its entry's (an app moved here); null when none. */
    @Nullable
    private Intent startIntent() {
        if (startIntent != null) return startIntent;
        String pkg = state.packageName;
        if (pkg == null || CameraApps.isCameraApp(pkg)) return null; // panecam
        ComponentName c = PaneMap.named(pkg, null) ? PaneMap.component() : PaneTasks.launcherEntry(shell, pkg);
        if (c == null) return null;
        return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(c)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
    }

    /**
     * panehealth: a pane that shows again (or stayed shown as BYD's camera view closed): watched without touching its
     * picture ({@link PaneWatch}). A frame of its app within {@link PaneHeal#WATCH_MS} leaves everything as it is; the
     * backdrop alone all through sends it to its look ({@link #check}), which brings the app back. Where no watch can
     * be made, its app's window decides, as invisibly ({@link #byWindow}). {@code tell}: the log says so also when all
     * is well.
     */
    private void look(String why, boolean tell) {
        if (vd == null || !shown || parked || away || state.phase != PanesContract.PHASE_RUNNING) return;
        if (mirror.on() || secureSeen) return; // as check(): a secure window draws through the mirror
        if (probe != null) {
            lookAfter = why; // the probe in flight answers first (a resize's, a launch's)
            return;
        }
        if (watch != null) return;
        checkedAt = SystemClock.uptimeMillis();
        PaneWatch w = PaneWatch.start(layerName(), displayId, width, height, backdropArgb, handler, this::onWatched);
        if (w == null) {
            if (!noWatchSaid) {
                noWatchSaid = true;
                logger.info("Panes: no watching display here (" + PaneWatch.unavailable() + "); a pane that shows again"
                        + " is judged by its app's window");
            }
            byWindow(why, tell);
            return;
        }
        watch = w;
        watchWhy = why;
        watchTell = tell;
    }

    /** panehealth: the watch's answer ({@link PaneHeal}{@code .WATCH_*}). Host thread. */
    private void onWatched(PaneWatch w, int verdict) {
        if (w != watch) return;
        watch = null;
        String why = watchWhy;
        if (vd == null || !shown || parked || away || state.phase != PanesContract.PHASE_RUNNING) return;
        long ms = w.ageMs();
        if (verdict == PaneHeal.WATCH_PICTURE) {
            partSeen = 0;
            if (PaneLayers.partly(w.rows >> 8)) {
                // black rows at one edge may be the app's own (a video, a dark screen): only said
                logger.info("Pane " + key + ": " + state.packageName + " draws black rows "
                        + PaneLayers.rowsName(w.rows) + " (" + why + "); left as drawn");
            }
            if (covered()) {
                // its picture came meanwhile, into the layer the launcher has: the cover goes, nothing else
                logger.info("Pane " + key + ": " + state.packageName + " draws (" + why + "): its picture in " + ms
                        + " ms; the cover goes");
                healed();
                covered(false);
                publish();
            } else if (watchTell) {
                logger.info("Pane " + key + ": " + state.packageName + " draws (" + why + "): its picture in " + ms
                        + " ms after " + w.frames + " frame(s), nothing to do");
            }
            return;
        }
        if (verdict == PaneHeal.WATCH_PARTIAL) {
            if (covered()) {
                healed(); // its app's picture all the same: the cover goes, as for a whole one
                covered(false);
                publish();
            }
            partDrawn(w.rows, w.frames, why);
            return;
        }
        if (verdict == PaneHeal.WATCH_BARE) {
            logger.info("Pane " + key + ": " + state.packageName + " draws nothing (" + why + "): " + w.frames
                    + " frame(s) of the backdrop alone in " + ms + " ms; it is looked at");
            // the backdrop alone all through: covered at once, not only once the look's own deadline passes (and only
            // with a probe looking, which uncovers it on the app's first frame)
            if (check(why) || probe != null) {
                covered(true);
                publish();
            }
            return;
        }
        byWindow(why + "; no frame watched in " + ms + " ms", true);
    }

    /**
     * panehealth: a watch or a probe saw the app in part only: watched again, then re-woken once (never OverDrive Map
     * or a phone's screen), then left as drawn. Never covered: a map drawn in part still shows the road.
     */
    private void partDrawn(int rows, int frames, @Nullable String why) {
        if (vd == null || !shown || parked || away || state.phase != PanesContract.PHASE_RUNNING) return;
        if (mirror.on() || secureSeen) return; // as look(): a secure window's part may be left out of the frames
        boolean may = !projection && !PaneMap.named(state.packageName, null) && !partFutile;
        int step = PaneHeal.partStep(++partSeen, partRewoken, may);
        if (step == PaneHeal.NONE && partRewoken) partFutile = true;
        logger.info("Pane " + key + ": " + state.packageName + " draws in part (" + why + "): rows "
                + PaneLayers.rowsName(rows) + " in " + frames + " frame(s); " + (step == PaneHeal.PART_LOOK
                ? "watched again in " + PaneHeal.PART_AGAIN_MS + " ms" : step == PaneHeal.REWAKE ? "re-woken once"
                : "left as drawn"));
        if (step == PaneHeal.PART_LOOK) {
            handler.removeCallbacks(partLook);
            handler.postDelayed(partLook, PaneHeal.PART_AGAIN_MS);
        } else if (step == PaneHeal.REWAKE) {
            partRewoken = true;
            rewake(state.packageName + " still draws in part");
        }
    }

    /**
     * panehealth: a showing pane judged by its app's window alone (no watch here, or it saw no frame): one whose
     * window isn't shown, or a pane still covered, is looked at; a shown window is trusted.
     */
    private void byWindow(String why, boolean tell) {
        int win = windowState();
        if (covered() || win == PaneWindows.WINDOW_NONE || win == PaneWindows.WINDOW_HIDDEN) {
            logger.info("Pane " + key + ": " + state.packageName + " (" + why + "): " + PaneWindows.stateName(win)
                    + "; it is looked at");
            check(why);
        } else if (tell) {
            logger.info("Pane " + key + ": " + state.packageName + " (" + why + "): " + PaneWindows.stateName(win)
                    + "; trusted, nothing to do");
        }
    }

    private void stopWatch() {
        PaneWatch w = watch;
        watch = null;
        if (w != null) w.stop();
    }

    /**
     * panehealth: a look at what the shown pane draws now ({@link PaneLayers#PROBE_CHECK}): its app's picture settles
     * at once into a fresh output (the launcher keeps the old one up until then); the backdrop alone brings the app
     * back ({@link #beginHeal}). Not over a secure window's mirror, which a probe would black out a moment. Only where
     * something is wrong already (a watch saw the backdrop alone, a probe settled empty, a heal step): a healthy pane
     * is only watched ({@link #look}). True when a look began.
     */
    private boolean check(String why) {
        if (vd == null || !shown || parked || away || state.phase != PanesContract.PHASE_RUNNING) return false;
        if (probe != null) {
            lookAfter = why; // the probe in flight answers first (a resize's, a launch's)
            return false;
        }
        if (mirror.on() || secureSeen) return false;
        if (!renderAnew(PaneLayers.PROBE_CHECK)) return false;
        checkedAt = SystemClock.uptimeMillis();
        checkWhy = why;
        return true;
    }

    /**
     * panehealth: a frame of the app came: an episode that ran ends and says what brought it back. The cover goes with
     * the state that names that frame ({@link #onSettled}), so the launcher never shows the empty one meanwhile.
     */
    private void healed() {
        long now = SystemClock.uptimeMillis();
        int step = heal.step();
        long ran = heal.drew(now);
        handler.removeCallbacks(healStep);
        if (ran >= 0L) {
            logger.info("Pane " + key + ": " + state.packageName + " draws again " + ran + " ms after it showed"
                    + " nothing (" + (step == PaneHeal.NONE ? "by itself" : "after its " + PaneHeal.name(step)) + ")");
        }
    }

    /** panehealth: the pane's app changed or left it: no episode, no cover of ours (the launcher's says why). */
    private void healGone() {
        stopWatch();
        lookAfter = null;
        heal.end();
        handler.removeCallbacks(healStep);
        handler.removeCallbacks(rewakeOn);
        covered(false);
        checkOnShow = false;
        partShowingEnds();
        partFutile = false;
    }

    /** panehealth: the showing a pane drawn in part was watched in ends (hidden, or its app gone). */
    private void partShowingEnds() {
        handler.removeCallbacks(partLook);
        partSeen = 0;
        partRewoken = false;
    }

    /**
     * panehealth: BYD's camera view (R, the 360 view) closed after {@code viewMs}: a held start asks at once, and a
     * shown pane looks at what it draws (one that stayed shown under a view the home stayed up under, too).
     */
    void onViewClosed(long viewMs) {
        if (vd == null || !shown) return;
        Runnable retry = heldRetry;
        if (retry != null) {
            handler.removeCallbacks(retry);
            handler.post(retry);
            logger.info("Pane " + key + ": BYD's camera view closed; its held start asks again now");
        }
        long now = SystemClock.uptimeMillis();
        PaneLayers.Probe p = probe;
        if (heal.active() && heal.step() == PaneHeal.GIVE_UP && p != null && p.awaiting()) {
            // what the view held back may come now: the steps once more
            heal.end();
            beginHeal(p);
        } else if (state.phase == PanesContract.PHASE_RUNNING && PaneHeal.checkAgain(checkedAt, now)) {
            look("BYD's camera view closed after " + viewMs / 1000 + " s", true);
        } else if (state.phase == PanesContract.PHASE_MOVED && backUntil == 0L) {
            // paneapps: its app asked back as the pane showed may have stayed in front a moment longer: once more
            backUntil = now + BACK_WAIT_MS;
            stayLogged = null;
            host.watchSoon();
        }
    }

    private void adopt(PaneLayers.Output target) {
        if (target == null || vd == null) return;
        try {
            vd.setSurface(target.target());
        } catch (Throwable t) {
            logger.warn("Pane " + key + ": setSurface failed: " + t);
        }
        if (target != output) {
            retired.add(output);
            output = target;
        }
        next = null;
        host.tellDrawing(); // panecopy
    }

    /** The launcher shows generation {@code gen} now: older outputs can go. */
    void retireBefore(int gen) {
        for (int i = retired.size() - 1; i >= 0; i--) {
            PaneLayers.Output o = retired.get(i);
            if (o.generation < gen) {
                retired.remove(i);
                o.release();
            }
        }
    }

    private static String kindName(int kind) {
        switch (kind) {
            case PaneLayers.PROBE_LAUNCH: return "launch";
            case PaneLayers.PROBE_RESIZE: return "resize";
            case PaneLayers.PROBE_MOVE: return "move";
            case PaneLayers.PROBE_CHECK: return "check";
            default: return "wake";
        }
    }

    // ── Visibility, parking, fidelity ────────────────────────────────────────────────────────────────────────────

    void setShown(boolean s) {
        if (s == shown) return;
        shown = s;
        tellMap(); // odmap: before a wake, so the map hears it shows as its display comes back
        long now = SystemClock.uptimeMillis();
        if (!s) {
            hiddenSince = now;
            viewWhileHidden = host.cameraViewUp(); // panehealth: for the log
            backUntil = 0L; // paneapps: a hidden pane takes nothing back
            synchronized (inputLock) {
                input.cancel();
            }
            pauseHeal();
            return;
        }
        long hidden = now - hiddenSince;
        boolean wasParked = parked;
        wake();
        if (!wasParked && PaneLayers.stuckOnceCovered(Build.VERSION.SDK_INT)) {
            renderAnew(probe != null ? probe.kind : PaneLayers.PROBE_CHECK);
        }
        Runnable held = heldForShown;
        if (held != null) {
            // The start that waited for the pane to show asks now (Android may still hold it a moment: it waits again).
            heldForShown = null;
            heldUntil = now + PaneHeal.HELD_MS;
            handler.post(held);
        }
        // Showing a promoted pane brings its app home from full screen.
        if (state.phase == PanesContract.PHASE_PROMOTED && promotedTask > 0) demote(-2, null);
        // panehealth: back after a while away (BYD's camera view, another app): a look at what it draws, unless a
        // wake's probe looks already. A woken app that draws nothing is brought back from there, as is one whose probe
        // still waits from while the pane was hidden.
        PaneLayers.Probe p = probe;
        if (p != null && p.awaiting() && !away && state.phase == PanesContract.PHASE_RUNNING) {
            beginHeal(p);
        } else if (!wasParked && PaneHeal.checkOnShow(hidden, checkOnShow || covered())) {
            boolean view = viewWhileHidden || host.cameraViewUp();
            look("shown again after " + hidden / 1000 + " s hidden" + (view ? ", BYD's camera view up meanwhile" : ""),
                    view);
        }
        checkOnShow = false;
    }

    /**
     * panehealth: the pane hides: an episode waits for the next showing, which looks again. A probe waiting for its
     * app as long as that takes waits as before while hidden ({@link PaneLayers#AWAIT_MS}), so the pane can still park.
     */
    private void pauseHeal() {
        stopWatch();
        partShowingEnds();
        handler.removeCallbacks(healStep);
        if (heal.active()) {
            logger.info("Pane " + key + ": hidden while " + state.packageName + " was brought back (last step: "
                    + PaneHeal.name(heal.step()) + "); it is looked at again when it shows");
            heal.end();
            checkOnShow = true;
        }
        PaneLayers.Probe p = probe;
        if (p != null && p.awaitsLong()) {
            p.awaitUntil(SystemClock.uptimeMillis() + PaneLayers.AWAIT_MS);
            checkOnShow = true;
        }
    }

    /** Hidden too long for the current fidelity: the display stops rendering and the app stops. */
    void park() {
        if (parked || vd == null || probe != null) return;
        mirrorOff("parked", false); // panesecuremirror
        parked = true;
        try {
            vd.setSurface(null);
        } catch (Throwable ignored) {
            // Stays on.
        }
        state.flags |= PanesContract.STATE_PARKED;
        publish();
        logger.info("Pane " + key + ": parked (hidden " + (SystemClock.uptimeMillis() - hiddenSince) + " ms)");
    }

    /**
     * Back from parking: the app resumes, and the display renders into a fresh output generation once it drew, as a
     * resize makes. panes: switching the woken display back to the output it rendered into before parking left the
     * launcher's picture frozen about half the time on the emulator (the display composed again, its app drew, but
     * that layer never got another frame until a resize gave the display a new one). The launcher covers the pane
     * ("returning") from the parked state until the new generation's first frame, so no stale frame shows. panewake: a
     * first frame that shows its app: one of the display's backdrop alone is named only after the longest wait
     * ({@link PaneLayers#verdict}), so a pane its app is slow to draw again stays covered instead of black.
     */
    private void wake() {
        // panezoom: standing in for the head unit, the display renders nothing until an app comes back (standDown).
        if (!parked || away) return;
        if (projection && host.upright()) {
            // projpane: its screen would turn the head unit to landscape as it resumed: it stays parked until landscape.
            if (!uprightHold) logger.info("Pane " + key + ": stays parked while the head unit stands upright");
            uprightHold = true;
            state.flags |= PanesContract.STATE_UPRIGHT_HOLD;
            publish();
            return;
        }
        if (uprightHold) {
            uprightHold = false;
            state.flags &= ~PanesContract.STATE_UPRIGHT_HOLD;
        }
        parked = false;
        state.flags &= ~PanesContract.STATE_PARKED;
        startProbe(PaneLayers.PROBE_WAKE, PaneLayers.output(layerName(), ++generation, width, height));
        publish();
        PaneSurface s = nextSurface();
        if (s != null) host.sendSurface(this, s);
    }

    /**
     * paneapps: an app put here (a start, a move) renders into a fresh output once it drew, as a wake does, where the
     * launcher already showed this pane's output and no newer one is on its way. Probed on the output it rendered into
     * and switched back to it, the launcher's layer could stay on the frame from before: on the emulator the tile kept
     * the backdrop while a splash test app shaped like Fotoo ran there after its move (2 of 3 runs, 2026-12-06), as
     * panes kept a stale frame after a wake. False (nothing done) when parked, without a shown output, or with one
     * pending.
     */
    private boolean renderAnew(int kind) {
        if (vd == null || parked || state.frameGeneration <= 0 || (next != null && next != output)) return false;
        startProbe(kind, PaneLayers.output(layerName(), ++generation, width, height));
        publish();
        PaneSurface s = nextSurface();
        if (s != null) host.sendSurface(this, s);
        return true;
    }

    boolean parked() {
        return parked;
    }

    // ── odmap: OverDrive Map hears whether its pane shows ───────────────────────────────────────────────────────

    /** What OverDrive Map here last heard (null: nothing yet, or the pane runs something else), and as which task. */
    @Nullable private Boolean mapTold;
    private int mapToldTask = -1;

    /**
     * OverDrive Map running here hears whether its pane shows (it draws nothing while hidden, keeping its last frame),
     * on every change and whenever it starts anew. Host thread.
     */
    private void tellMap() {
        if (vd == null || displayId <= 0 || state.phase != PanesContract.PHASE_RUNNING
                || !PanesContract.APP_OVERDRIVE_MAP.equals(state.packageName)) {
            mapTold = null;
            return;
        }
        if (!PaneMap.mustTell(mapTold, mapToldTask, shown, taskId)) return;
        if (!host.tellMap(displayId, shown)) return;
        mapTold = shown;
        mapToldTask = taskId;
        logger.info("Pane " + key + ": told OverDrive Map it " + (shown ? "shows"
                : "is hidden (it stops drawing; not parked, so its last frame is there when it shows)"));
    }

    /** OverDrive Map runs here and knows its pane is hidden: it draws nothing, so it never parks ({@link PaneMap}). */
    boolean mapQuiet() {
        return !shown && Boolean.FALSE.equals(mapTold) && state.phase == PanesContract.PHASE_RUNNING
                && PanesContract.APP_OVERDRIVE_MAP.equals(state.packageName);
    }

    void setBackdrop(int argb) {
        backdropArgb = 0xFF000000 | argb;
        PaneLayers.recolour(backdrop, backdropArgb);
    }

    // ── Watchdog (host thread) ───────────────────────────────────────────────────────────────────────────────────

    /** One look at the task list: what runs here now, and where this pane's app went if it left. */
    void watch(@Nullable List<PaneTasks.Root> roots, int focusedDisplay, int imeHeight, long now) {
        if (vd == null) return;
        int flags = state.flags & ~(PanesContract.STATE_FOCUSED);
        boolean focused = focusedDisplay == displayId;
        if (focused) flags |= PanesContract.STATE_FOCUSED;
        int imeWas = state.imeHeight;
        state.imeHeight = focused && !trusted && imeHeight > 0 ? imeHeight : 0;
        String ime = PaneTasks.imeChange(imeWas, state.imeHeight); // paneime: the car check's line
        if (ime != null) logger.info("Pane " + key + ": " + ime);
        if (focused && imeHeight > 0) imeAt = now; // paneedit: the driver types into this pane's app
        state.flags = flags;
        if (roots == null) {
            publish();
            return;
        }
        // projpane: the receiver's service opened its screen on the head unit for this pane's start: it comes here.
        // While its launcher entry still shows here the pane already reads as running, so only the start's window counts.
        if (projection && now < screenUntil && takeScreen(roots, "opened for this pane's start")) {
            publish();
            return;
        }
        // paneapps: so does the real screen any app's entry opened there for this pane's start
        if (now < openedUntil && takeOpened(roots)) {
            publish();
            return;
        }
        // paneapps: shown again and asked for its app back: it comes from where nothing shows it
        if (now < backUntil && takeBack(roots)) {
            publish();
            return;
        }
        // projpane: held parked while upright, it wakes once the head unit is landscape again
        if (uprightHold && shown && !host.upright()) wake();
        PaneTasks.Root top = topRoot(roots);
        if (top != null && cameraOnTop(top)) {
            evictCamera(top, now);
            publish();
            return;
        }
        if (top != null && away) {
            // panezoom: something runs on a display standing in for the head unit. The pane's own app back by itself
            // gets the pane's size again; anything else (a task the app opened here) goes to the head unit's
            // background, as on release, so the app that left keeps reading the head unit's size.
            String pkg = top.top == null ? null : PaneMap.packageOf(top.top);
            boolean own = top.holdsPackage(state.packageName);
            if (!own && host.toBackground(top)) { // panenav: also where Android 10's background move is missing
                logger.info("Pane " + key + ": " + pkg + " left for the head unit's background (its app is away)");
                publish();
                return;
            }
            standDown(shapeOf(top.top));
            if (shown) wake();
        }
        if (top != null && app != null) clearUnder(roots, app.packageName, now); // panenav
        // projpane: its screen shows here: the start's wait for it is over
        if (top != null && projection && top.top != null && ProjectionApps.isScreen(app == null ? null : app.packageName,
                top.top.getPackageName(), top.top.getClassName())) {
            screenUntil = 0L;
            // projpane-diag: where the receiver put the phone's picture, into our log (once per screen that comes here)
            int t = top.topTask();
            if (t != placementTask) {
                placementTask = t;
                ProjectionPlacementLog.schedule(handler, key, app == null ? null : app.packageName,
                        top.top.getClassName(), () -> placementNow(t), shell);
            }
        }
        if (top != null) {
            boolean arrived = state.phase != PanesContract.PHASE_RUNNING;
            taskId = top.topTask();
            missingSince = 0L;
            if (top.top != null) {
                state.packageName = PaneMap.packageOf(top.top); // odmap: the pane map is OverDrive Map, not OverDrive
                state.className = top.top.getClassName();
            }
            state.taskId = taskId;
            state.phase = PanesContract.PHASE_RUNNING;
            state.reason = PanesContract.REASON_NONE;
            leftLogged = null; // paneleft: a later end or move is logged again
            watchSecure(); // panesecure
            publish();
            // panehealth: the app came (a start Android ran late) while the pane is covered: its first frame is waited
            // for as a launch's is, from now
            if (arrived && shown && covered() && !heal.active()) {
                if (probe == null) watchFirstFrame("its app came here");
                else if (probe.awaiting()) probe.awaitUntil(now + PaneLayers.AWAIT_MS);
            }
            return;
        }
        // Nothing runs here.
        int phase = state.phase;
        if (phase == PanesContract.PHASE_EMPTY || phase == PanesContract.PHASE_REFUSED
                || phase == PanesContract.PHASE_FAILED) {
            publish();
            return;
        }
        if (missingSince == 0L) missingSince = now;
        if (phase == PanesContract.PHASE_LAUNCHING && now < heldUntil) {
            // panenav: Android holds its start back: it waits here, even while its own task sits on the head unit.
            publish();
            return;
        }
        if (projection && now < screenUntil) {
            // projpane: the receiver's launcher entry closed itself; its screen is still to open (on the head unit, from
            // where it comes here): the pane is still starting, not ended.
            state.phase = PanesContract.PHASE_LAUNCHING;
            state.reason = PanesContract.REASON_NONE;
            publish();
            return;
        }
        PaneTasks.Root elsewhere = where(roots);
        // panestay: it went to the head unit a moment ago: Android's notice that it refused a screen here may follow
        // (launchRefused); until then it isn't gone full screen.
        if (elsewhere != null && elsewhere.displayId == Display.DEFAULT_DISPLAY && now < refusedWaitUntil
                && (phase == PanesContract.PHASE_RUNNING || phase == PanesContract.PHASE_LAUNCHING)) {
            return;
        }
        // panezoom: its app runs on the head unit now, however it got there (the dock or another start moves a running
        // task out of the pane): the display stands in for the head unit.
        if (elsewhere != null && elsewhere.displayId == Display.DEFAULT_DISPLAY) {
            standIn("its app opened on the head unit");
        }
        if (phase == PanesContract.PHASE_PROMOTED) {
            if (elsewhere != null && elsewhere.displayId == Display.DEFAULT_DISPLAY) {
                publish();
                return;
            }
            if (now - missingSince < LOOK_GRACE_MS) return;
        }
        if (phase == PanesContract.PHASE_LAUNCHING && now - launchAt < LAUNCH_TIMEOUT_MS && elsewhere == null) {
            publish();
            return;
        }
        if (elsewhere != null || phase == PanesContract.PHASE_LAUNCHING || now - missingSince >= 250L) healGone();
        if (elsewhere != null) {
            state.taskId = elsewhere.topTask();
            state.phase = PanesContract.PHASE_MOVED;
            boolean onPane = host.isPaneDisplay(elsewhere.displayId);
            state.reason = onPane ? PanesContract.REASON_OTHER_PANE
                    : now - launchAt < LAUNCH_TIMEOUT_MS ? PanesContract.REASON_OPENED_ELSEWHERE
                    : PanesContract.REASON_FULL_SCREEN;
            logLeft(PaneTasks.whereName(elsewhere.displayId, elsewhere.visible, onPane,
                    onPane && host.paneShows(elsewhere.displayId)), state.taskId, now);
        } else if (phase == PanesContract.PHASE_LAUNCHING) {
            state.phase = PanesContract.PHASE_ENDED;
            state.reason = PanesContract.REASON_TIMEOUT;
            stopProbe(true);
            logLeft(null, -1, now);
        } else if (now - missingSince >= 250L) {
            state.phase = PanesContract.PHASE_ENDED;
            state.reason = PaneTasks.processAlive(shell, PaneMap.processOf(state.packageName)) ? PanesContract.REASON_FINISHED
                    : PanesContract.REASON_CRASHED;
            state.taskId = -1;
            taskId = -1;
            logLeft(null, -1, now);
        }
        publish();
    }

    /**
     * paneleft: this pane's app left it ({@code where} names the display it runs on now) or ended there (null), logged
     * once when it happens, with whether the pane showed: an app closing or going to the background by itself, which only
     * showed as a pane state before.
     */
    private void logLeft(@Nullable String where, int task, long now) {
        String what = state.phase + "/" + state.reason + "/" + task;
        if (what.equals(leftLogged)) return;
        leftLogged = what;
        String seen = shown ? "while it showed"
                : "while hidden " + (now - hiddenSince) / 1000 + " s" + (parked ? " (parked)" : "");
        String reason = PanesContract.reasonName(state.reason);
        logger.info("Pane " + key + ": " + state.packageName + (where != null
                ? " left for " + where + " as task " + task + " (" + reason + ") " + seen
                : " ended (" + reason + (state.reason == PanesContract.REASON_FINISHED ? ": its process runs on"
                        : state.reason == PanesContract.REASON_CRASHED ? ": its process is gone" : "") + ") " + seen));
    }

    /**
     * panezoom: Android moved task {@code task} to the head unit (a start from anywhere: BYD's own bar, a notification,
     * another app). The pane's app: the display stands in now, while the app still relayouts there; the watchdog
     * would see it up to a second later. A move that came back at once is corrected by the next look.
     */
    void taskOnHeadUnit(int task) {
        if (vd == null || away || task <= 0 || task != taskId) return;
        if (state.phase != PanesContract.PHASE_RUNNING && state.phase != PanesContract.PHASE_LAUNCHING) return;
        // projpane: a receiver's screen opening for this pane's start can take its entry's task to the head unit with it
        // (Android put both in one task there, 2026-12-06); the next look brings it here (takeScreen), no stand-in.
        if (projection && SystemClock.uptimeMillis() < screenUntil) {
            host.watchSoon();
            return;
        }
        // paneapps: as may any app's entry opening its real screen there for this pane's start (takeOpened)
        if (!projection && SystemClock.uptimeMillis() < openedUntil && openedTakes < OPENED_TAKES) {
            host.watchSoon();
            return;
        }
        long now = SystemClock.uptimeMillis();
        refusedWaitUntil = now + REFUSED_WAIT_MS; // panestay
        // paneedit: the log says whether the driver's tap or typing just came before (an edit opening a new screen)
        String cause = PaneTasks.refusedCause(touchedAt, imeAt, now, USER_ACTION_MS);
        standIn("its app opened on the head unit" + (cause != null ? " " + cause : " with no tap in the pane"));
        host.watchSoon();
    }

    /** The front root on this pane's display, or null. */
    @Nullable
    private PaneTasks.Root topRoot(@Nullable List<PaneTasks.Root> roots) {
        if (roots == null) return null;
        for (PaneTasks.Root r : roots) if (r.displayId == displayId && r.tasks.length > 0) return r;
        return null;
    }

    /** Where this pane's app (its last task, else its package) runs on another display, or null. */
    @Nullable
    private PaneTasks.Root where(List<PaneTasks.Root> roots) {
        if (taskId > 0) {
            PaneTasks.Root r = PaneTasks.rootOf(roots, taskId);
            if (r != null && r.displayId != displayId) return r;
        }
        String pkg = state.packageName;
        if (pkg == null) return null;
        for (PaneTasks.Root r : roots) {
            if (r.displayId != displayId && r.top != null && pkg.equals(PaneMap.packageOf(r.top))) return r;
        }
        return null;
    }

    private void set(int phase, int reason) {
        state.phase = phase;
        state.reason = reason;
        if (phase != PanesContract.PHASE_RUNNING) forgetSecure(); // panesecure
        // panehealth: refused, failed, full screen or empty: the launcher's own cover says so
        if (phase != PanesContract.PHASE_RUNNING && phase != PanesContract.PHASE_LAUNCHING) healGone();
        if (phase != PanesContract.PHASE_RUNNING && phase != PanesContract.PHASE_PROMOTED
                && phase != PanesContract.PHASE_LAUNCHING) {
            state.taskId = -1;
        }
        publish();
    }

    /** Sends the state when it changed. */
    void publish() {
        tellMap(); // odmap: a map that started here (anew) hears whether it shows
        if (!state.differs(published) && published.seq != 0) return;
        state.seq = published.seq + 1;
        published.copyFrom(state);
        host.sendState(this, published.copy());
    }

    // ── Teardown ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** After the launcher died: its SurfaceView took this output with it, so the display gets a fresh one. */
    void renewOutput() {
        if (vd == null) return;
        mirrorOff("a fresh output", false); // panesecuremirror: its layer went with the old output
        PaneLayers.Output fresh = PaneLayers.output(layerName(), ++generation, width, height);
        if (next != null && next != output) retired.add(next); // panes: a wake's or a resize's layer not adopted yet
        if (probe != null) {
            next = fresh;
        } else if (!parked) {
            try {
                vd.setSurface(fresh.target());
            } catch (Throwable ignored) {
                // Retried on the next resize.
            }
        }
        retired.add(output);
        output = fresh;
        retireBefore(generation);
        if (probe == null && !parked && state.frameGeneration > 0) state.frameGeneration = fresh.generation;
        // panehealth: that frame is the first SurfaceFlinger composes into it: the next showing looks at what it is
        checkOnShow = true;
        publish();
        updateMirror("a fresh output"); // panesecuremirror
    }

    /**
     * panecopy: the screen stopped on this output, which the display rendered straight into, and it was taken away: the
     * pane goes on in a fresh one, copied now, as after a wake. A parked display gets its fresh one when it wakes.
     */
    void renewStraight() {
        if (vd == null || output == null || parked || away || (output.copied() && (next == null || next.copied()))) return;
        startProbe(probe != null ? probe.kind : PaneLayers.PROBE_CHECK,
                PaneLayers.output(layerName(), ++generation, width, height));
        publish();
        PaneSurface s = nextSurface();
        if (s != null) host.sendSurface(this, s);
    }

    /**
     * Releases the display; the app keeps running on the head unit (in the background) or is closed. Every root on the
     * display goes, not just the pane's app: what is left when the display goes, Android moves in front of the home.
     */
    void release(int mode, @Nullable String launcherPackage, int launcherTask) {
        synchronized (inputLock) {
            input.cancel();
        }
        try {
            List<PaneTasks.Root> roots = PaneTasks.roots();
            List<PaneTasks.Root> here = rootsHere(roots);
            if (!here.isEmpty()) {
                int task = here.get(0).topTask();
                boolean close = mode == PanesContract.RELEASE_CLOSE_APP;
                if (close) {
                    for (PaneTasks.Root r : here) for (int t : r.tasks) PaneTasks.removeTask(t);
                }
                // Behind the head unit's front task, so the launcher stays in front and resumed. Moved to the front,
                // the app covers the home; moving the launcher back over it at once races its stop, and Android 10
                // then stops the launcher in front: a black screen with only the bar.
                // projpane: CarPlay's screen closes itself (and tells the iPhone) rather than wait unseen behind
                for (PaneTasks.Root r : here) {
                    if (!close && r.holdsPackage(ProjectionApps.CARPLAY)) host.handOverCarPlay("pane " + key + " released");
                }
                for (PaneTasks.Root r : here) PaneTasks.moveRootToBack(r.id);
                List<PaneTasks.Root> left = close ? java.util.Collections.emptyList() : rootsHere(PaneTasks.roots());
                if (!left.isEmpty()) {
                    // No background move on this Android: to the front, then the launcher back on top if it was there.
                    PaneTasks.Root front = PaneTasks.rawFront(roots, Display.DEFAULT_DISPLAY);
                    boolean launcherInFront = front != null && front.top != null && launcherPackage != null
                            && launcherPackage.equals(front.top.getPackageName());
                    boolean moved = false;
                    for (PaneTasks.Root r : left) moved |= PaneTasks.moveRoot(r.id, Display.DEFAULT_DISPLAY);
                    if (moved && launcherTask > 0 && launcherInFront) PaneTasks.toFront(launcherTask);
                }
                logger.info("Pane " + key + ": released, " + nameOf(here.get(0)) + " (task " + task + ")" + (close ? " closed"
                        : left.isEmpty() ? " to the head unit's background" : " to the head unit (front move)")
                        + (here.size() > 1 ? " with " + (here.size() - 1) + " more root(s)" : ""));
            }
        } catch (Throwable t) {
            logger.warn("Pane " + key + ": release could not move its app: " + t);
        } finally {
            // The display goes either way; Android moves whatever is still on it to the head unit.
            destroy();
        }
    }

    /** Every root with tasks on this pane's display, top first. */
    private List<PaneTasks.Root> rootsHere(@Nullable List<PaneTasks.Root> roots) {
        java.util.ArrayList<PaneTasks.Root> out = new java.util.ArrayList<>(2);
        if (roots == null || displayId < 0) return out;
        for (PaneTasks.Root r : roots) if (r.displayId == displayId && r.tasks.length > 0) out.add(r);
        return out;
    }

    void destroy() {
        handler.removeCallbacks(turnCheck); // panefit
        stopWatch(); // panehealth
        handler.removeCallbacks(healStep);
        handler.removeCallbacks(rewakeOn);
        if (heldRetry != null) handler.removeCallbacks(heldRetry);
        heldRetry = null;
        if (mirror.on()) mirror.stop(null, null, handler); // panesecuremirror: the display goes with the pane
        if (probe != null) {
            probe.release();
            probe = null;
        }
        if (vd != null) {
            try {
                vd.release();
            } catch (Throwable ignored) {
                // Gone.
            }
            vd = null;
        }
        PaneLayers.releaseBackdrop(backdrop);
        backdrop = null;
        if (output != null) output.release();
        output = null;
        if (next != null) next.release();
        next = null;
        for (PaneLayers.Output o : retired) o.release();
        retired.clear();
        displayId = -1;
    }

    private void onDisplayStopped() {
        if (vd == null) return;
        logger.warn("Pane " + key + ": display stopped by Android");
        if (mirror.on()) mirror.stop(null, null, handler); // panesecuremirror
        vd = null;
        displayId = -1;
        set(PanesContract.PHASE_FAILED, PanesContract.REASON_DISPLAY_LOST);
    }

    boolean alive() {
        return vd != null;
    }

    /** panecopy: the output this pane's app draws straight into now, also hidden until it parks; null when it does not. */
    @Nullable
    PaneLayers.Output drawsStraight() {
        boolean draws = vd != null && output != null && !output.copied() && !parked && !away && probe == null
                && (state.phase == PanesContract.PHASE_RUNNING || state.phase == PanesContract.PHASE_LAUNCHING);
        return draws ? output : null;
    }

    String describe() {
        return key + "#" + id + " d" + displayId + " " + width + "x" + height + "@" + density + " gen " + generation
                + (width != askedWidth || height != askedHeight ? " (tile " + askedWidth + "x" + askedHeight + ")" : "")
                + (plan != null ? " fit " + PaneFit.modeName(mode()) + "/" + PaneFit.kindName(plan.kind) : "")
                + (plan != null && plan.size != PaneFit.SIZE_AUTO ? " size " + PaneFit.sizeName(plan.size) : "")
                + (away ? " standing in" : "") + (fixedSize ? " fixed-size" : "") + (projection ? " projection" : "")
                + (uprightHold ? " upright-hold" : "")
                + (parked ? " parked" : "") + (output != null && output.copied() ? " copied (" + output.copiedFrames() + " frames)" : "")
                + (mirror.on() ? " secure-mirror" : "") + (shown ? " shown" : " hidden")
                + (heal.active() ? " healing (" + PaneHeal.name(heal.step()) + ")" : covered() ? " covered" : "")
                + (watch != null ? " watched" : "") + " "
                + state;
    }
}
