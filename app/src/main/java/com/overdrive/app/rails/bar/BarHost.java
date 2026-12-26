package com.overdrive.app.rails.bar;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.foreground.ForegroundTracker;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.rails.host.RailsExtensions;
import com.overdrive.rails.ProjectionApps;
import com.overdrive.rails.bar.BarApps;
import com.overdrive.rails.bar.BarContract;
import com.overdrive.rails.bar.BarRepair;
import com.overdrive.rails.bar.BarSpec;
import com.overdrive.rails.bar.BarState;
import com.overdrive.rails.bar.IBarCallback;
import com.overdrive.rails.bar.IRailsBar;

import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Core's system bar, in the camera daemon (shell UID): rails extension {@link BarContract#EXTENSION}.
 *
 * <p>Core owns the privileged half: the bar's windows at the bottom of display 0 ({@link BarWindows}), BYD's bar
 * ({@link BydBar}: journal, hide, restore, repair, the dead-man's switch), key injection, app launches, the task
 * watcher, and keeping the launcher alive ({@link BarLauncherLink}). The launcher renders every pixel into the
 * surfaces core hands it and handles the touches core forwards.
 *
 * <p>BYD's navigation bar, hidden, is still laid out above the band, and Android 10 slides it in there for a moment on
 * an upward edge swipe or with the shade pulled down. So once our bar is steadily up over a window that shows the
 * navigation bar, BYD's bar is parked instead: shown, laid out inside the band, under our opaque bar ({@link BydBar}).
 * The policy still hides it while our bar is away (auto-hidden) or coming back, and for an app that hides the
 * navigation bar itself (it keeps the hidden geometry, in which its content ends at our bar).
 *
 * <p>The escape hatch, deliberately kept: in those three cases BYD's bar is hidden, not parked, and an upward swipe from
 * the bottom edge (or the shade pulled down) still slides it in for a moment, as Android 10 does for any immersive app.
 * Over a fullscreen app that is the way back to a navigation bar even if ours failed to reveal; for an app that hides
 * the navigation bar itself it is that app's own choice; and the 0.7 s after our bar returns is too short to matter.
 * Everywhere else (the home, and every app that shows the navigation bar) BYD's bar is parked, and our bar's window,
 * the band's full height and width, covers its whole frame.
 *
 * <p>BYD's own screens: while BYD's camera view is up, or the car is in R, the bar holds for it whatever the auto-hide
 * setting ({@link BarNativeScreens}): the climate panel closes, and BYD's own bar is left exactly as it is: every write
 * to display 0 (overscan, policy_control) waits and the latest goes once, a moment after the screen has closed
 * ({@link BarBydDefer}), because a reconfigured display 0 relaunches BYD's camera view, and BYD then never closes it by
 * itself. Only a restore with our bar gone goes earlier, a minute out of R at most, so BYD's bar always comes back.
 * lv2-reverseshown: so a parked BYD bar stays shown in the band, over the camera view's bottom (it lays out under the
 * navigation bar), and our bar stays drawn over it exactly as ever ("shown"; in R it takes no taps), covering no more
 * of the view (lv2-reverseseam: the band reaches up to the view, all of BYD's bar under it, and the launcher draws our
 * bar at BYD's bar's height along its bottom, its own ground above); where nothing of BYD's shows there (the view
 * hides the navigation bar itself) ours slides away as over a full-screen app, its band window left empty and passing
 * every touch ("away"); and while the launcher can't draw ours, the band window stays painted plain over BYD's bar
 * ("cover", {@link BarNativeScreens.Cover}). Back after the screen, BYD's bar still parked as before it, nothing is
 * written at all.
 *
 * <p>Never leaves the car without a bar. BYD's bar goes only after our bar's first frame is on screen, and comes back
 * when the bar is turned off, when core stops cleanly, when the launcher dies or stops answering for
 * {@link #HANG_MS} ms, when the launcher is disabled or removed, at core start when the journal says a bar was up and
 * no launcher drew within {@link #GRACE_MS} ms, and through the dead-man's switch when core itself dies.
 *
 * <p>The top band over BYD's status bar ({@link BarContract#SURFACE_TOP}) is {@link BarTop}'s: a window of the status
 * bar's own frame, which changes nothing for apps or the display, so it runs where this bottom bar doesn't (Android 11
 * to 13) and has a self-check of its own. A launcher that dies or stops answering for {@link #HANG_MS} ms takes it
 * down at once, and BYD's status bar is simply visible again.
 *
 * <p>Threads: "OverDriveBar" runs the state machine (every field below without a note); "OverDriveBarUi" owns the
 * windows and forwards input straight to the launcher, one way; "OverDriveBarLink" takes the launcher's keep-alive;
 * a worker starts apps. Binder threads only check callers and post.
 */
public final class BarHost {
    static final String TAG = "OverDriveBar";
    private static final DaemonLogger log = DaemonLogger.getInstance(TAG);

    private static final long PING_MS = 2_000L;
    static final long HANG_MS = 6_000L;
    static final long GRACE_MS = 20_000L;
    /** BYD's bar is back before ours goes: no frame without a bar. */
    private static final long REMOVE_AFTER_RESTORE_MS = 300L;
    private static final long FIRST_FRAME_TIMEOUT_MS = 8_000L;
    private static final long VERIFY_MS = 60_000L;
    private static final long REPAIR_WAIT_MS = 4_000L;
    /** After the foreground changes, how long its fullscreen flag may still be the previous app's. */
    private static final long FULLSCREEN_STALE_MS = 1_200L;
    /**
     * After a new app comes to the front, when the window manager's policy is read for a window that hides the status
     * bar by its own flag (the visibility never says): soon, again once it has surely drawn, and once more for an app
     * that starts slowly. A visibility that arrives reads it again a moment later.
     */
    private static final long[] WINDOW_CHECKS_MS = {400L, 1_500L, 4_000L};
    private static final long WINDOW_CHECK_AFTER_VISIBILITY_MS = 300L;
    private static final long WINDOW_READ_TIMEOUT_MS = 1_000L;
    /** While the app in front is fullscreen by its window's flag: how often to look whether it still is. */
    private static final long WINDOW_POLL_MS = 3_000L;
    private static final long HIDE_SETTLE_MS = 250L;
    /** Our bar steady for this long (its slide back in done) before BYD's bar is parked under it. */
    private static final long PARK_SETTLE_MS = 700L;
    /** How long a park waits to see the window in front show the navigation bar once the policy no longer hides it. */
    private static final long PARK_CONFIRM_MS = 600L;
    /**
     * dock-native: while BYD's own screen holds the bar away, how often the car is looked at again (the gear, and the
     * release once the settle is over); debug builds also look this often for the scripted gear while the bar is up.
     */
    private static final long NATIVE_TICK_MS = 1_000L;
    /** dock-native: while only a window holds the bar away (its task not in front), how often that window is read again. */
    private static final long NATIVE_WINDOW_POLL_MS = 2_000L;
    /** dock-native: after the task list came back unreadable, when the window manager's top window is read instead. */
    private static final long NATIVE_WINDOW_FIRST_MS = 400L;
    /** dock-native: how long into R the app in front is looked at, to log a reverse view no list knows. */
    private static final long REVERSE_LOOK_MS = 3_000L;
    /**
     * lv2-reverseseam: over BYD's screen, the window manager's frames of BYD's bar and the camera view are read at once,
     * and once more: this long after with the view in front (its window settling), else when it comes to the front
     * after R. Two reads a hold, no more.
     */
    private static final long EDGE_AGAIN_MS = 1_200L;
    private static final int EDGE_READS = 2;
    /** A named window's dump is about 4 KB. */
    private static final int EDGE_DUMP_MAX = 64 * 1024;

    private static BarHost instance;

    /** Starts the bar host with the daemon (after the rails). Returns at once and never throws. */
    public static synchronized void start() {
        if (instance != null) return;
        try {
            Context c = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (c == null) {
                log.warn("Bar host not started: no context");
                return;
            }
            BarHost h = new BarHost(c);
            h.begin();
            instance = h;
        } catch (Throwable t) {
            log.warn("Bar host unavailable: " + t);
        }
    }

    /**
     * lv2-optin: the launcher package was added, removed, turned on or off (core's bundle hears it, as events or from
     * its own requests; the daemon can't register a receiver of its own). Its bar comes down when it is off, and the
     * keep-alive, which waits rather than polls while the launcher is off, tries again. Any thread; returns at once.
     */
    public static void onLauncherPackageChanged() {
        BarHost h = instance;
        if (h == null || h.ended || h.state == null) return;
        h.state.post(() -> h.launcherPackageChanged(false, "launcher package changed"));
    }

    /**
     * lv2-boothome: core's bundle started or ended holding our bar while it puts the launcher back as the home after a
     * restart ({@link com.overdrive.app.rails.bundle.LauncherBundle#barHold}). Any thread; returns at once.
     */
    public static void onHomeHoldChanged() {
        BarHost h = instance;
        if (h == null || h.ended || h.state == null) return;
        h.state.post(h::homeHoldChanged);
    }

    /** Named holds other features put on our bar ({@link #setHold}): name to reason. */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> HOLDS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Holds our bar down while {@code reason} is set, as the bundle's HOME restore does: BYD's bar comes back, ours
     * waits, and it comes up again once no hold is left. {@code reason} is logged; null lifts the hold {@code name}.
     * Any thread; returns at once.
     */
    public static void setHold(@NonNull String name, @Nullable String reason) {
        String before = reason == null ? HOLDS.remove(name) : HOLDS.put(name, reason);
        if (!Objects.equals(before, reason)) onHomeHoldChanged();
    }

    /** Named holds on the top band ({@link #setTopHold}): name to reason. */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> TOP_HOLDS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Holds the top band off while {@code reason} is set, as {@link #setHold} holds our bar (which never touches the
     * band): BYD's status bar shows alone, and the band comes back once no hold is left. Null lifts the hold
     * {@code name}. Any thread; returns at once.
     */
    public static void setTopHold(@NonNull String name, @Nullable String reason) {
        String before = reason == null ? TOP_HOLDS.remove(name) : TOP_HOLDS.put(name, reason);
        if (Objects.equals(before, reason)) return;
        BarHost h = instance;
        if (h == null || h.ended || h.state == null) return;
        h.state.post(h::topHoldChanged);
    }

    /** The features holding BYD's own bar hidden ({@link #holdBydBarHidden}). */
    private static final BydHideHolds HIDE_HOLDS = new BydHideHolds();

    /**
     * Keeps BYD's own bar hidden while {@code owner} holds it, the opposite of {@link #setHold}: when our bar goes away
     * meanwhile (the launcher died, hangs, detached or was replaced, or another feature's hold takes ours down), BYD's
     * bar stays hidden with no band instead of coming back, and our bar coming back puts its band in force again.
     * Releasing the last hold brings BYD's bar back if ours is still away (after BYD's camera view, like every write to
     * BYD's bar). It never outlives our bar for good (turned off, the launcher or OverDrive removed), core stopping or
     * power off ({@link BydHideHolds}). Only where core's bar runs. Any thread; returns at once.
     */
    public static void holdBydBarHidden(@NonNull String owner, boolean hold) {
        if (!HIDE_HOLDS.set(owner, hold)) return;
        BarHost h = instance;
        if (h == null || h.ended || h.state == null) return;
        h.state.post(h::hideHoldChanged);
    }

    /** Whether a feature holds BYD's bar hidden now. */
    static boolean bydHideHeld() {
        return HIDE_HOLDS.any();
    }

    /** Why our bar waits now: the bundle's HOME restore first, then any other hold; null when nothing holds it. */
    @Nullable
    static String currentHold() {
        String home = com.overdrive.app.rails.bundle.LauncherBundle.barHold();
        if (home != null) return home;
        for (String r : HOLDS.values()) return r;
        return null;
    }

    /**
     * dock-native: the gear changed (the daemon's gear edges, GearMonitor's five-a-second poll): R holds the bar away
     * from BYD's camera view ({@link BarNativeScreens}). Any thread; returns at once.
     */
    public static void onGearChanged(int gear) {
        BarHost h = instance;
        if (h == null || h.ended || h.state == null) return;
        h.state.post(() -> h.gearChanged(gear));
    }

    /** Stops it at daemon shutdown: BYD's bar back, our windows gone. Bounded (a few seconds at most). */
    public static synchronized void stop(String why) {
        BarHost h = instance;
        instance = null;
        if (h == null) return;
        try {
            h.end(why);
        } catch (Throwable t) {
            log.warn("Bar host stop failed: " + t);
        }
    }

    private final Context context;
    private final HandlerThread stateThread = new HandlerThread("OverDriveBar");
    private final HandlerThread uiThread = com.overdrive.app.daemon.DaemonThreads.handlerThread("OverDriveBarUi",
            com.overdrive.app.daemon.DaemonThreads.Work.ON_SCREEN);
    private final ExecutorService work = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OverDriveBarWork");
        t.setDaemon(true);
        return t;
    });
    private Handler state;
    private Handler ui;
    private volatile boolean ended;

    private final BarJournal journal = new BarJournal();
    private final BarDeadman deadman = new BarDeadman();
    private final BarStub stub = new BarStub();
    private BydBar byd;
    private BarTasks tasks;
    /** The Screen off key: BYD's backlight off, and the watch that brings it back. */
    private BarScreenOff screenOff;
    private BarLauncherLink link;
    /** Window thread only. */
    private BarWindows windows;
    private Display display;
    private BroadcastReceiver packages;
    private DisplayManager.DisplayListener displayListener;
    /** Android's system server, watched for a restart under us (a soft reboot); then this host stays down. */
    private IBinder systemBinder;
    private IBinder.DeathRecipient systemDeath;
    private boolean systemDied;

    // ── State thread ─────────────────────────────────────────────────────────────────────────────────────────────
    private int phase = BarContract.PHASE_OFF;
    private int platform = BarContract.PLATFORM_OK;
    private final BarSpec spec = new BarSpec();
    private IBarCallback renderer;
    private IBinder rendererBinder;
    private IBinder.DeathRecipient rendererDeath;
    /** The renderer's uid: the main app it binds to runs in the same user. */
    private int rendererUid;
    private boolean autoHidden;
    private boolean revealed;
    /**
     * lv2-reverseshown: told to slide away, the launcher's bar is still sliding (it says so when done, through
     * setRevealed false): the band window keeps its frame till then, whatever the plain paint does.
     */
    private boolean slidingOut;
    private boolean expanded;
    /** portrait: what the open sheet was last shown over, so it follows the screen turning ({@link #layoutSheet}). */
    private final BarSheetFrame sheetFrame = new BarSheetFrame();
    private int sysUiVisibility;
    /** The foreground app when the last system UI visibility arrived: whose fullscreen flag {@code apps} holds. */
    @Nullable private String fullscreenFor;
    /** The last visibility's fullscreen flag: the app in front hides the status bar from a view. */
    private boolean sysUiFull;
    /**
     * The app in front whose own window hides the status bar (FLAG_FULLSCREEN, a fullscreen theme), from the window
     * manager's policy; null when it doesn't or that wasn't read yet. Only read while auto-hide is on.
     */
    @Nullable private String windowFullFor;
    /** The next of {@link #WINDOW_CHECKS_MS} after the app in front changed. */
    private int windowCheckRound;
    private long foregroundAt;
    private boolean hidePending;
    /** BYD's navigation bar is parked under our band (wanted; {@link BydBar#parked} has what is in force). */
    private boolean parked;
    /** A park is waiting for the window in front to show the navigation bar. */
    private boolean parkConfirming;
    /** The app in front that hides the navigation bar itself: it keeps the hidden geometry while it stays in front. */
    @Nullable private String navHiddenFor;
    /** Per-app bottom margins (the main app's Settings → Appearance), as offsets from the band. */
    private final BarMargins margins = new BarMargins();
    /** The bottom margin last put in force for the app in front (-1: none yet). */
    private int appliedMargin = -1;
    /** carplay: the band of the bar window last laid out ({@link #bandFor}); 0 for the edge strip or none yet. */
    private int windowBand;
    private final BarApps apps = new BarApps();
    private BarApps sentApps;
    private long pingToken;
    private long lastPongAt;
    @Nullable private String reason;
    private long phaseSince = SystemClock.elapsedRealtime();
    private final Rect originalOverscan = new Rect();
    private int dispW;
    private int dispH;
    private int dpi;
    /**
     * projbands: the framework's status_bar_height and navigation_bar_height at {@link #stripsDpi} (display 0's density
     * when read), BYD's receivers' own strips; -1 before the first read.
     */
    private int statusStripPx = -1;
    private int navStripPx = -1;
    private int stripsDpi = -1;
    /** lv2-portrait2: display 0's rotation as last read (Surface.ROTATION_*): the band's overscan follows it. */
    private int rotation;
    /**
     * lv2-portrait2: the origin the bar's windows were last placed from (the display less its overscan as the screen
     * stood), to lay them out again when a BYD bar write moves it.
     */
    private int windowLeft;
    private int windowTop;
    private long lastHealAt;

    // ── dock-native: BYD's own screens (BarNativeScreens) ───────────────────────────────────────────────────────
    /** Whether BYD's camera view (or R) holds the bar away, whatever the auto-hide setting. */
    private final BarNativeScreens.Hold nativeHold = new BarNativeScreens.Hold();
    /** The last gear change the daemon heard (GearMonitor's edges); -1 before the first. */
    private int lastGearChange = -1;
    /**
     * The app owning display 0's top full-screen window as the window manager's policy last had it, read while the app
     * in front now was in front (reset at each change); null when unread or none.
     */
    @Nullable private String topWindowPkg;
    private long topWindowReadAt;
    /** The app in front's system UI visibility was logged in this hold (once, to show what BYD's screen asks for). */
    private boolean nativeVisibilityLogged;
    /** This hold's start was logged (the bar was up then), so its end is too. */
    private boolean nativeHoldLogged;
    /** The car was in R at the last look; and R went by with an unlisted app in front (logged once per R). */
    private boolean wasReverse;
    private boolean reverseFrontLogged;
    /** Debug builds: the scripted gear (scratch file lv2_bar_gear), read at most about once a second. */
    private int debugGear = -1;
    private long debugGearReadAt;
    /**
     * BYD's bar writes (display 0's overscan, policy_control) wait while that hold is on, and the latest goes once it
     * ends ({@link BarBydDefer}): a reconfigured display 0 relaunches BYD's camera view, which then never closes by
     * itself. The bar's own windows still step aside at once.
     */
    private final BarBydDefer bydDefer = new BarBydDefer();
    /** The listed package that held the bar away in this hold (for the log); null while only R has. */
    @Nullable private String holdPkg;
    /** The car was in R by a fresh reading at the last look (a waiting BYD write is never forced then). */
    private boolean reverseFresh;

    // ── lv2-reverse: a plain cover over BYD's bar while BYD's screen holds ours away ─────────────────────────────
    /**
     * BYD's navigation bar stays parked under the band through the hold (its writes wait), so it would show over the
     * camera view's bottom once ours slid away: the band window stays and paints a plain cover instead
     * ({@link BarNativeScreens.Cover}).
     */
    private final BarNativeScreens.Cover cover = new BarNativeScreens.Cover();
    /** What the band window was last told: it paints the cover; it swallows touches; it takes touches at all. */
    private boolean coverOn;
    private boolean coverSwallows;
    private boolean barTouchable = true;

    // ── lv2-reverseshown: our bar shown over BYD's screen, the plain cover only as the fallback ──────────────────
    /** What our bar does over BYD's screen ({@link BarNativeScreens#mode}), as last decided ({@link #decideMode}). */
    private int nativeMode = BarNativeScreens.MODE_NONE;
    /** This hold's modes (bits {@code 1 << mode}) and the taps it held off, for the line at its end. */
    private int nativeModesSeen;
    private int heldInHold;
    /** Taps held off on our bar shown over BYD's screen since core started ({@link BarState#heldTaps}). */
    private int heldTaps;
    /**
     * Our bar went (the launcher died, hangs or left, the bar was turned off) while BYD's screen holds BYD's bar shown
     * in our band: the band window stays, plain, with nothing of the launcher's in it, until BYD's bar is back (its
     * restore waits for the view to close), so BYD's bar never shows over the camera view. Why, for the log.
     */
    private boolean coverOnly;
    @Nullable private String coverOnlyWhy;

    // ── lv2-reverseseam: our band meets BYD's camera view, nothing of BYD's bar between ──────────────────────────
    /**
     * In this hold, where the window manager last had the top of BYD's bar's frame and the bottom of the camera view's
     * visible frame (display px; -1 unread), and how many of the hold's reads ({@link #EDGE_AGAIN_MS}) were made.
     */
    private int edgeBydTop = -1;
    private int edgeViewBottom = -1;
    private int edgeReads;
    /** The hold's second read waits for the view that came to the front after its first. */
    private boolean edgeViewQueued;
    /** Debug builds: the scratch file lv2_bar_fit says "old" (lv2-reversefit's band over BYD's screen, to compare). */
    private boolean debugFitOld;
    private long debugFitReadAt;

    // ── BYD's bar held hidden for a feature (holdBydBarHidden) ──────────────────────────────────────────────────
    /** Our bar is away and BYD's is held hidden instead of restored: no band, no park. */
    private boolean hiddenForHold;
    /**
     * Meanwhile, with no launcher drawing ours, the app in front ({@link ForegroundTracker}): the bar's own task
     * watcher only runs with a renderer, and BYD's camera view still holds BYD's bar writes back.
     */
    @Nullable private ForegroundTracker.Listener frontWatch;

    // ── The top band (BarTop) ────────────────────────────────────────────────────────────────────────────────────
    private BarTop barTop;
    /** Window thread only: Android 11+'s fullscreen sensor for the band. */
    private TopSensor topSensor;
    /** The band's surface generation, as the window thread last created it. */
    private volatile int topGeneration;
    /** The visibility's fullscreen flag, as the band hears it (its own window on Android 10, the sensor on 11+). */
    private boolean topVisFull;
    /** The launcher stopped answering: the band's window went; it comes back once it answers. */
    private boolean topHung;
    /** The band wanted the launcher kept running at its last change ({@link #updateLink}). */
    private boolean topLinkWanted;
    /** Debug builds: debug.od.top.cover 1, the band's plain cover without a launcher (core-only emulator checks). */
    private boolean topCover;
    private static final long TOP_COVER_POLL_MS = 2_000L;
    /** The band's debug cover: a colour no status bar has, so a screenshot shows exactly where the band lies. */
    private static final int TOP_COVER_COLOR = 0xFF00897B;

    /** Read by the window thread to forward input with no hop. */
    private volatile IBarCallback inputTarget;

    private final Object publishedLock = new Object();
    private final BarState published = new BarState();

    private BarHost(Context context) {
        this.context = context;
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────────────────────────────────────────

    private void begin() {
        stateThread.start();
        uiThread.start();
        state = new Handler(stateThread.getLooper());
        ui = new Handler(uiThread.getLooper());
        link = new BarLauncherLink(log, new BarLauncherLink.Listener() {
            @Override
            public void onLauncher(boolean held, String why) {
                state.post(() -> {
                    if (!held && spec.enabled && renderer == null) {
                        reason = why;
                        publishAndSend();
                    }
                });
            }

            @Override
            public void onLauncherDied() {
                state.post(() -> onLauncherProcessDied());
            }
        }, this::launcherEnabled);
        link.start();
        state.post(this::init);
    }

    private void init() {
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        if (display == null) {
            platform = BarContract.PLATFORM_NO_WINDOW;
            log.warn("Bar host: no default display");
            return;
        }
        readDisplay();
        platform = Build.VERSION.SDK_INT >= 30 || !BarSystem.hasOverscan()
                ? BarContract.PLATFORM_UNSUPPORTED : BarContract.PLATFORM_OK;
        journal.load();
        spec.enabled = journal.spec.enabled;
        spec.hideByd = journal.spec.hideByd;
        spec.bandPx = journal.spec.bandPx;
        spec.autoHide = journal.spec.autoHide;
        spec.edgePx = journal.spec.edgePx;
        byd = new BydBar(journal, deadman, log);
        tasks = new BarTasks(state, this::onTasksChanged, this::onTasksEarly, log);
        screenOff = new BarScreenOff(context, state, tasks, log);
        ui.post(() -> windows = new BarWindows(context, sink));
        // The top band has its own support, whatever this platform says of the bottom bar.
        barTop = new BarTop(topPlatform);
        barTop.setHeld(!TOP_HOLDS.isEmpty()); // a hold put on before the host was up
        barTop.onScreen(screenOn());
        if (com.overdrive.app.BuildConfig.DEBUG) state.postDelayed(topCoverPoll, TOP_COVER_POLL_MS);

        // lv2-optin: BYD's bar is measured (a window dump) once a launcher brings ours up, not at every start.
        if (journal.held) {
            // A start during BYD's camera view (core restarted in R, say): BYD's bar is left alone until it has closed.
            readTasks();
            evaluateNativeHold("start");
            if (platform != BarContract.PLATFORM_OK || !spec.enabled || !launcherEnabled()) {
                restoreByd(spec.enabled && platform == BarContract.PLATFORM_OK ? "start: the launcher is off"
                        : "start: the bar is off");
            } else {
                // A bar was up when core last stopped. Keep BYD's bar hidden while the launcher comes back, but not
                // for longer than the grace period.
                deadman.arm(journal);
                state.postDelayed(graceExpired, GRACE_MS);
                log.info("Bar host: BYD's bar was hidden at the last stop; waiting " + (GRACE_MS / 1000)
                        + " s for the launcher");
            }
        }
        watchPackages();
        watchDisplay(dm);
        watchSystem();
        RotateSupport.get().addListener(rotateChanged);
        long rotateMs = RotateSupport.get().msUntilForgotten();
        if (rotateMs > 0L) state.postDelayed(rotateForget, rotateMs + 1_000L);
        RailsExtensions.register(BarContract.EXTENSION, stub);
        if (spec.enabled && platform == BarContract.PLATFORM_OK) {
            setPhase(BarContract.PHASE_WAITING, "start");
            link.hold();
        }
        publish();
        log.info("Bar host up: platform " + platform + ", " + spec + (journal.held ? ", journal held" : ""));
        if (HIDE_HOLDS.any()) hideHoldChanged();
    }

    private void end(String why) {
        if (ended) return;
        ended = true;
        RailsExtensions.unregister(BarContract.EXTENSION, stub);
        RotateSupport.get().removeListener(rotateChanged);
        CountDownLatch done = new CountDownLatch(1);
        Handler s = state;
        if (s != null) {
            s.post(() -> {
                try {
                    if (screenOff != null) screenOff.stop("core stopping");
                    s.removeCallbacksAndMessages(null);
                    IBarCallback r = renderer;
                    if (r != null) {
                        try {
                            r.onDetached(BarContract.DETACHED_STOPPED);
                        } catch (RemoteException | RuntimeException ignored) {
                            // Gone.
                        }
                    }
                    clearRenderer();
                    stopFrontWatch();
                    if (byd != null) byd.restore("core stopping (" + why + ")", display);
                    deadman.disarm();
                    unwatch();
                } catch (Throwable t) {
                    log.warn("Bar host stop: " + t);
                } finally {
                    done.countDown();
                }
            });
            try {
                done.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        CountDownLatch gone = new CountDownLatch(1);
        if (ui != null) {
            ui.post(() -> {
                try {
                    if (topSensor != null) topSensor.remove();
                    if (windows != null) windows.removeAll();
                } finally {
                    gone.countDown();
                }
            });
            try {
                gone.await(1, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        if (link != null) link.quit();
        work.shutdownNow();
        stateThread.quitSafely();
        uiThread.quitSafely();
        log.info("Bar host stopped (" + why + ")");
    }

    // ── The renderer ─────────────────────────────────────────────────────────────────────────────────────────────

    private void onAttach(IBarCallback cb, BarSpec s, int uid) {
        if (ended || systemDied) return;
        IBinder b = cb.asBinder();
        if (renderer != null && rendererBinder != b) {
            IBarCallback old = renderer;
            clearRenderer();
            if (phase != BarContract.PHASE_OFF) {
                bringDown("renderer replaced");
                setPhase(BarContract.PHASE_WAITING, "renderer replaced");
            }
            try {
                old.onDetached(BarContract.DETACHED_REPLACED);
            } catch (RemoteException | RuntimeException ignored) {
                // Gone.
            }
        }
        if (renderer == null) {
            IBinder.DeathRecipient d = () -> state.post(() -> onRendererDied(b));
            try {
                b.linkToDeath(d, 0);
            } catch (RemoteException dead) {
                return;
            }
            detectByd(); // lv2-optin: first needed now
            renderer = cb;
            rendererBinder = b;
            rendererDeath = d;
            rendererUid = uid;
            inputTarget = cb;
            lastPongAt = SystemClock.uptimeMillis();
            state.removeCallbacks(ping);
            state.postDelayed(ping, PING_MS);
            scheduleTopHang();
            tasks.start();
            updateFrontWatch();
            log.info("Bar renderer attached: uid " + uid + ", " + s);
            topHung = false;
            if (barTop != null) barTop.onRenderer(true);
        }
        sentApps = null;
        onTasksChanged();
        applySpec(s);
        publishAndSend();
    }

    private void onDetach(IBinder b) {
        if (rendererBinder != b) return;
        clearRenderer();
        if (phase != BarContract.PHASE_OFF) bringDown("renderer detached");
        setPhase(spec.enabled && platform == BarContract.PLATFORM_OK ? BarContract.PHASE_WAITING
                : BarContract.PHASE_OFF, "detached");
        publishAndSend();
    }

    private void onRendererDied(IBinder b) {
        if (rendererBinder != b) return;
        clearRenderer();
        if (phase != BarContract.PHASE_OFF) bringDown("launcher died");
        setPhase(spec.enabled && platform == BarContract.PLATFORM_OK ? BarContract.PHASE_WAITING
                : BarContract.PHASE_OFF, "launcher died");
        publish();
    }

    /** The keep-alive saw the launcher's process die (it may have died before attaching). */
    private void onLauncherProcessDied() {
        if (renderer != null && rendererBinder != null && !rendererBinder.isBinderAlive()) onRendererDied(rendererBinder);
    }

    private void clearRenderer() {
        IBinder b = rendererBinder;
        IBinder.DeathRecipient d = rendererDeath;
        if (b != null && d != null) {
            try {
                b.unlinkToDeath(d, 0);
            } catch (RuntimeException ignored) {
                // Already dead.
            }
        }
        renderer = null;
        rendererBinder = null;
        rendererDeath = null;
        inputTarget = null;
        // fewer-layers: the next renderer takes every band layer for translucent
        if (ui != null) ui.post(() -> {
            if (windows != null) windows.resetLayers();
        });
        state.removeCallbacks(ping);
        state.removeCallbacks(topHang);
        topHung = false;
        if (tasks != null && !topCover) tasks.stop();
        // The top band's window goes with its renderer: BYD's status bar shows. So does a sheet nobody draws any more
        // (full screen and focusable, it would hold the whole screen).
        if (barTop != null) barTop.onRendererGone();
        closeSheet("renderer gone");
    }

    /**
     * Closes the sheet if it is open (no renderer to draw or close it, or no bar left to host it). With no launcher to
     * draw it (gone, or not answering) it takes no touch from this moment and goes at once: full screen and focusable,
     * it would swallow the touches on the app under it until hidden. State thread.
     */
    private void closeSheet(String why) {
        if (!expanded) return;
        expanded = false;
        boolean gone = renderer == null || topHung;
        log.info("Bar: sheet closed (" + why + ")" + (gone ? "; removed, taking no touch" : ""));
        ui.post(() -> {
            if (windows != null) BarClose.close(windows, BarContract.SURFACE_SHEET, gone);
        });
    }

    private final Runnable ping = new Runnable() {
        @Override
        public void run() {
            IBarCallback r = renderer;
            if (r == null || ended) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastPongAt > HANG_MS && (phase == BarContract.PHASE_UP || phase == BarContract.PHASE_STARTING)) {
                suspend("launcher not answering for " + ((now - lastPongAt) / 1000) + " s");
            }
            try {
                r.onPing(++pingToken);
            } catch (RemoteException | RuntimeException dead) {
                // Its death notice follows.
            }
            state.postDelayed(this, PING_MS);
        }
    };

    /**
     * The top band's own hang check, exactly {@link #HANG_MS} after the last answer: its window goes at once, whatever
     * the bottom bar's phase (the ping's two-second steps would leave it up to two seconds longer).
     */
    private final Runnable topHang = () -> {
        if (renderer == null || ended || topHung) return;
        long since = SystemClock.uptimeMillis() - lastPongAt;
        if (since < HANG_MS) {
            state.postDelayed(this.topHang, HANG_MS - since);
            return;
        }
        topHung = true;
        log.warn("Bar top: the launcher hasn't answered for " + (since / 1000) + " s; the band goes, BYD's bar shows");
        if (barTop != null) barTop.onRendererGone();
        // A sheet the band opened goes with it (the bottom bar's own suspend takes down the one it hosts).
        if (phase != BarContract.PHASE_UP) closeSheet("the launcher is not answering");
        publishAndSend();
    };

    private void scheduleTopHang() {
        state.removeCallbacks(topHang);
        state.postDelayed(topHang, HANG_MS);
    }

    private void onPong(IBinder b) {
        if (rendererBinder != b) return;
        lastPongAt = SystemClock.uptimeMillis();
        scheduleTopHang();
        if (topHung) {
            topHung = false;
            log.info("Bar top: the launcher answers again; the band comes back");
            if (barTop != null) barTop.onRenderer(true);
        }
        if (phase == BarContract.PHASE_SUSPENDED && spec.enabled) {
            if (holdForHome()) return; // lv2-boothome
            log.info("Bar renderer answers again; bringing the bar back");
            bringUp();
        }
    }

    private void suspend(String why) {
        log.warn("Bar suspended: " + why);
        bringDown(why);
        setPhase(BarContract.PHASE_SUSPENDED, why);
        publishAndSend();
    }

    // ── Spec and phases ──────────────────────────────────────────────────────────────────────────────────────────

    private void applySpec(BarSpec s) {
        // The top band's toggle is its own, whatever happens to the bottom bar below.
        spec.topBar = s.topBar;
        if (barTop != null) barTop.setSpec(s.topBar);
        boolean bandChanged = s.bandPx != spec.bandPx || s.compactBand != spec.compactBand;
        boolean modeChanged = s.hideByd != spec.hideByd;
        boolean autoChanged = s.autoHide != spec.autoHide;
        spec.compactBand = s.compactBand;
        spec.enabled = s.enabled;
        spec.hideByd = s.hideByd;
        spec.bandPx = Math.max(0, Math.min(s.bandPx, dispH / 3));
        spec.autoHide = s.autoHide;
        spec.edgePx = Math.max(0, Math.min(s.edgePx, spec.bandPx));
        spec.homeShowsNavigation = s.homeShowsNavigation;
        spec.version = s.version;
        journal.saveSpec(spec);

        if (!spec.enabled || platform != BarContract.PLATFORM_OK || spec.bandPx <= 0) {
            if (phase != BarContract.PHASE_OFF && phase != BarContract.PHASE_WAITING) {
                bringDown(spec.enabled ? "not supported here" : "turned off");
            } else if (journal.held) {
                restoreByd(spec.enabled ? "not supported here" : "turned off");
            }
            updateLink();
            state.removeCallbacks(graceExpired);
            setPhase(spec.enabled && platform != BarContract.PLATFORM_OK ? BarContract.PHASE_FAILED
                    : BarContract.PHASE_OFF, spec.enabled ? "unsupported" : "off");
            return;
        }
        updateLink();
        if (renderer == null) {
            if (phase != BarContract.PHASE_WAITING) setPhase(BarContract.PHASE_WAITING, "no renderer");
            return;
        }
        switch (phase) {
            case BarContract.PHASE_OFF:
            case BarContract.PHASE_WAITING:
            case BarContract.PHASE_FAILED:
                if (holdForHome()) break; // lv2-boothome
                bringUp();
                break;
            case BarContract.PHASE_STARTING:
                if (bandChanged) layoutBar();
                break;
            case BarContract.PHASE_UP:
                if (bandChanged || modeChanged) {
                    layoutBar();
                    applyByd(bandChanged ? "band changed" : "mode changed");
                }
                if (autoChanged || bandChanged) updateAutoHide();
                updatePark();
                break;
            default:
                break;
        }
    }

    /**
     * Keeps the launcher running while either bar wants it: the bottom bar on and supported here, or the top band on and
     * not failed its self-check. Idempotent.
     */
    private void updateLink() {
        if (link == null) return;
        boolean bottom = spec.enabled && platform == BarContract.PLATFORM_OK && spec.bandPx > 0;
        boolean top = barTop != null && barTop.wantsLauncher();
        if (bottom || top) link.hold(); else link.release();
    }

    /**
     * lv2-boothome: after a restart, while core puts the launcher back as the home, our bar waits (BYD's bar stays): it
     * is never brought up over BYD's home while the launcher is wanted there. So it does while another feature holds it
     * ({@link #setHold}). True when it holds (the phase is WAITING).
     */
    private boolean holdForHome() {
        String hold = currentHold();
        if (hold == null) return false;
        if (phase != BarContract.PHASE_WAITING) setPhase(BarContract.PHASE_WAITING, hold);
        if (!Objects.equals(reason, hold)) {
            reason = hold;
            log.info("Bar waits: " + hold);
            publishAndSend();
        }
        return true;
    }

    /** A top band hold changed ({@link #setTopHold}). State thread. */
    private void topHoldChanged() {
        if (ended || barTop == null) return;
        barTop.setHeld(!TOP_HOLDS.isEmpty());
    }

    /** lv2-boothome: a hold changed: our bar down while one holds, up again once none does. State thread. */
    private void homeHoldChanged() {
        if (ended || byd == null) return;
        String hold = currentHold();
        if (hold != null) {
            if (phase == BarContract.PHASE_UP || phase == BarContract.PHASE_STARTING) {
                bringDown(hold);
                setPhase(BarContract.PHASE_WAITING, hold);
                log.info("Bar waits: " + hold);
                publishAndSend();
            } else if (phase == BarContract.PHASE_WAITING && !Objects.equals(reason, hold)) {
                reason = hold;
                publishAndSend();
            }
            return;
        }
        if (phase != BarContract.PHASE_WAITING || renderer == null || !spec.enabled
                || platform != BarContract.PLATFORM_OK || spec.bandPx <= 0 || systemDied) {
            return;
        }
        log.info("Bar: nothing holds it any more; bringing the bar up");
        bringUp();
    }

    private void bringUp() {
        if (systemDied) return;
        // (BYD's bar held hidden for a feature stays hidden until our first frame puts the band in force.)
        hiddenForHold = false;
        updateFrontWatch();
        detectByd();
        readDisplay();
        refreshMargins();
        captureOriginalOverscan();
        autoHidden = false;
        revealed = false;
        slidingOut = false;
        expanded = false;
        setPhase(BarContract.PHASE_STARTING, "starting");
        firstFrameRetried = false;
        showFreshBar();
        publishAndSend();
    }

    /**
     * Shows the bar window with a new surface. A window kept from before (a removal still pending, or a renderer that
     * died) would hold a surface the new renderer never hears of, so it goes first: every bring-up starts clean.
     */
    private void showFreshBar() {
        ui.removeCallbacks(removeWindows);
        windowBand = bandFor(apps.foreground);
        // lv2-reverseshown: coming up over BYD's screen with BYD's bar in our band (its writes waiting), the window
        // paints plain from the start, over all of BYD's bar, until the launcher's first frame is on it; and a window
        // left as the plain cover is kept, with a new surface for this launcher, so BYD's bar never shows between.
        boolean held = nativeHold.held();
        long now = SystemClock.uptimeMillis();
        cover.byd(byd != null && byd.shownInBand(), now);
        boolean plain = held && byd != null && cover.bydShows(now);
        // (lv2-cambar: BYD's bar whole at the screen's bottom as it stands, though it turned with the view up)
        if (plain) windowBand = BarNativeScreens.shownBand(0, bottomBand(true), windowBand, bandTurned());
        boolean keep = coverOnly;
        coverOnly = false;
        coverOnlyWhy = null;
        Rect frame = barFrame(windowBand);
        Point origin = windowOrigin();
        int parentLeft = origin.x;
        int parentTop = origin.y;
        // (A new window otherwise: no cover; updateCover puts it on where BYD's screen holds the bar.)
        coverOn = plain;
        boolean swallow = plain && reverseFresh;
        coverSwallows = swallow;
        boolean touchable = !held || swallow;
        barTouchable = touchable;
        ui.post(() -> {
            try {
                windows.setCover(BarContract.SURFACE_BAR, plain, swallow);
                if (keep && windows.isShown(BarContract.SURFACE_BAR)) {
                    windows.setSurfaceShown(BarContract.SURFACE_BAR, true);
                } else {
                    windows.removeBottom();
                }
                windows.show(BarContract.SURFACE_BAR, frame, parentLeft, parentTop, touchable);
            } catch (Throwable t) {
                state.post(() -> onWindowFailed(t));
            }
        });
        if (plain || keep) decideMode(now); // (cover until its first frame: logged)
        state.removeCallbacks(firstFrameTimeout);
        state.postDelayed(firstFrameTimeout, FIRST_FRAME_TIMEOUT_MS);
    }

    private boolean firstFrameRetried;

    private void onWindowFailed(Throwable t) {
        log.warn("Bar window refused: " + BarSystem.describe(t));
        platform = BarContract.PLATFORM_NO_WINDOW;
        bringDown("window refused");
        setPhase(BarContract.PHASE_FAILED, "window refused: " + BarSystem.describe(t));
        publishAndSend();
    }

    private final Runnable firstFrameTimeout = new Runnable() {
        @Override
        public void run() {
            if (phase != BarContract.PHASE_STARTING) return;
            if (!firstFrameRetried) {
                // Once more with a new surface; then give up and leave BYD's bar.
                firstFrameRetried = true;
                log.warn("Bar: no first frame in " + (FIRST_FRAME_TIMEOUT_MS / 1000) + " s; trying a new surface");
                showFreshBar();
                return;
            }
            log.warn("Bar: still no first frame; BYD's bar stays");
            bringDown("no first frame");
            setPhase(BarContract.PHASE_FAILED, "no first frame");
            publishAndSend();
        }
    };

    private final Runnable graceExpired = new Runnable() {
        @Override
        public void run() {
            if (phase != BarContract.PHASE_UP && phase != BarContract.PHASE_STARTING && journal.held) {
                log.warn("Bar: no launcher within " + (GRACE_MS / 1000) + " s of start; restoring BYD's bar");
                restoreByd("no launcher after start");
                publishAndSend();
            }
        }
    };

    private void onDrawn(int surface, int generation) {
        if (surface == BarContract.SURFACE_TOP) {
            // (A frame for an older surface of a window since gone says nothing of this one.)
            if (barTop != null && generation == topGeneration) barTop.onFirstFrame();
            return;
        }
        if (surface != BarContract.SURFACE_BAR) return;
        if (phase != BarContract.PHASE_STARTING) return;
        state.removeCallbacks(firstFrameTimeout);
        state.removeCallbacks(graceExpired);
        boolean ok = applyByd("bar up");
        // carplay: the app in front may have changed (to or from a projection app) while the bar came up
        // (lv2-reverseshown: over BYD's screen layoutBar keeps the band over BYD's bar)
        if (windowBand > 0 && bandFor(apps.foreground) != windowBand) layoutBar();
        setPhase(BarContract.PHASE_UP, !ok ? "up; BYD's bar not hidden: " + byd.lastError
                : bydDefer.waiting() ? "up; BYD's bar waits for its camera view" : "up");
        evaluateNativeHold("bar up"); // dock-native: came up over BYD's camera view, or in R: away again at once
        updateAutoHide();
        updatePark();
        publishAndSend();
        state.removeCallbacks(verify);
        state.postDelayed(verify, VERIFY_MS);
    }

    /**
     * BYD's bar hidden or parked, and the band reserved (none while auto-hidden); for {@code why} (the log). While BYD's
     * camera view holds the bar away it waits instead ({@link BarBydDefer}): true then, BYD's bar left as it is.
     */
    private boolean applyByd(String why) {
        if (systemDied) return false;
        if (bydWaits(BarBydDefer.APPLY, why)) return true;
        return applyBydNow();
    }

    /** {@link #applyByd} now, whatever holds the bar away. */
    private boolean applyBydNow() {
        // Held hidden with ours away: no band and no park. While a feature holds it, it is hidden even in cover mode.
        boolean away = hiddenForHold;
        int band = autoHidden || away ? 0 : marginFor(apps.foreground);
        appliedMargin = band;
        BarSpec s = spec;
        if (HIDE_HOLDS.any() && !s.hideByd) {
            s = spec.copy();
            s.hideByd = true;
        }
        boolean ok = byd.apply(s, band, parked && !autoHidden && !away, display);
        if (parked && !byd.parked) {
            // Not parkable after all (the band changed, the write failed): hidden it is.
            parked = false;
            parkConfirming = false;
            state.removeCallbacks(parkUnconfirmed);
        }
        // lv2-portrait2: the band went from a side of a turned screen to its bottom (a write that waited for BYD's camera
        // view, say): the windows are placed from the display less its overscan, so they move with it
        if (windowOriginMoved()) layoutBar();
        return ok;
    }

    /**
     * BYD's bar back as it was before ours (the journal's originals); waits like {@link #applyByd}. While a feature
     * holds it hidden and ours is only away ({@link #keepBydHidden}), hidden it stays, with no band.
     */
    private void restoreByd(String why) {
        if (keepBydHidden()) {
            hideBydForHold(why);
            return;
        }
        hiddenForHold = false;
        updateFrontWatch();
        if (bydWaits(BarBydDefer.RESTORE, why)) return;
        byd.restore(why, display);
    }

    /** Our bar is away while a feature holds BYD's bar hidden: hidden it stays, with no band. */
    private void hideBydForHold(String why) {
        if (!hiddenForHold) log.info("Bar: BYD's bar stays hidden for " + HIDE_HOLDS.describe() + " (" + why + ")");
        hiddenForHold = true;
        detectByd();
        applyByd(why);
        updateFrontWatch();
    }

    /**
     * A feature holds BYD's bar hidden and ours is only away: the bar on and supported, the launcher installed and on,
     * OverDrive still installed. A few package manager calls; only on BYD bar restores.
     */
    private boolean keepBydHidden() {
        if (!HIDE_HOLDS.any() || systemDied || byd == null || display == null) return false;
        return HIDE_HOLDS.keepsHidden(spec.enabled && spec.bandPx > 0, platform == BarContract.PLATFORM_OK,
                launcherEnabled(), installed(com.overdrive.rails.RailsContract.CORE_PACKAGE));
    }

    /** A feature started or stopped holding BYD's bar hidden ({@link #holdBydBarHidden}). State thread. */
    private void hideHoldChanged() {
        if (ended || byd == null || systemDied) return;
        String owners = HIDE_HOLDS.describe();
        log.info(owners != null ? "Bar: BYD's bar held hidden for " + owners : "Bar: BYD's bar no longer held hidden");
        if (phase == BarContract.PHASE_UP) {
            // Ours covers it already; applied again so an auto-hidden bar hides it in cover mode too (and back after).
            applyByd(owners != null ? "hide hold" : "hide hold released");
            updatePark();
            publishAndSend();
            return;
        }
        if (phase == BarContract.PHASE_STARTING) return; // its first frame puts the band in force
        if (keepBydHidden()) {
            hideBydForHold("hide hold");
        } else if (hiddenForHold) {
            restoreByd(owners != null ? "hide hold not kept" : "hide hold released");
        }
        publish();
    }

    /** Watches the app in front while BYD's bar is held hidden with no renderer; stops otherwise. State thread. */
    private void updateFrontWatch() {
        boolean want = hiddenForHold && renderer == null && !ended;
        if (want == (frontWatch != null)) return;
        if (!want) {
            stopFrontWatch();
            return;
        }
        Handler s = state;
        ForegroundTracker.Listener l = (pkg, icon, preinstalled) -> s.post(() -> onFrontWithoutRenderer(pkg));
        frontWatch = l;
        ForegroundTracker.addListener(l);
    }

    private void stopFrontWatch() {
        ForegroundTracker.Listener l = frontWatch;
        frontWatch = null;
        if (l != null) ForegroundTracker.removeListener(l);
    }

    /** The app in front changed with no renderer, BYD's bar held hidden: BYD's camera view may have come or gone. */
    private void onFrontWithoutRenderer(@Nullable String pkg) {
        if (frontWatch == null || renderer != null || ended || Objects.equals(apps.foreground, pkg)) return;
        apps.foreground = pkg;
        topWindowPkg = null;
        evaluateNativeHold("front");
    }

    /**
     * Whether a BYD bar write waits now, BYD's camera view (or R) holding the bar away; it is then the one that goes
     * when the hold ends (the latest wins), and its reason is said once per hold.
     */
    private boolean bydWaits(int kind, String why) {
        int d = bydDefer.defer(kind, why, SystemClock.uptimeMillis());
        if (d == BarBydDefer.GO) return false;
        if (d == BarBydDefer.WAIT_NEW) {
            log.info("Bar: BYD's bar left as it is while " + (holdPkg != null ? holdPkg + " is up" : "the car is in R")
                    + " (deferred: " + why + ")");
        }
        return true;
    }

    /**
     * The BYD bar write that waited, once its hold ended (or, out of R, a restore after
     * {@link BarBydDefer#RESTORE_CAP_MS}, any write after the {@link BarBydDefer#BOUND_MS} sanity bound): posted after
     * the look that saw it, so a write that look made itself (the bar back after BYD's screen) went instead.
     */
    private final Runnable bydFlush = () -> {
        if (ended || systemDied || byd == null) return;
        int kind = bydDefer.take();
        if (kind == BarBydDefer.NONE) return;
        String why = bydDefer.takenWhy();
        long waited = (SystemClock.uptimeMillis() - bydDefer.takenFirstAt()) / 1000L;
        boolean restore = kind == BarBydDefer.RESTORE || phase != BarContract.PHASE_UP;
        int by = bydDefer.takenBy();
        String view = holdPkg != null ? holdPkg : "BYD's camera view";
        String when = (by == BarBydDefer.BY_RESTORE_CAP
                        ? " anyway, " + view + " still up " + (BarBydDefer.RESTORE_CAP_MS / 1000L) + " s after ours went"
                        : by == BarBydDefer.BY_BOUND
                        ? " anyway, " + view + " still up after " + (BarBydDefer.BOUND_MS / 60_000L)
                                + " min (sanity bound)"
                        : " after BYD's camera view")
                + " (" + bydDefer.takenCount() + " change" + (bydDefer.takenCount() == 1 ? "" : "s") + " deferred over "
                + waited + " s; latest: " + why + ")";
        byd.wroteLast = false;
        if (restore && keepBydHidden()) {
            // Held hidden for a feature: hidden it stays (with ours away, no band).
            hiddenForHold = phase != BarContract.PHASE_UP;
            applyBydNow();
            updateFrontWatch();
        } else if (restore) {
            // (An apply that waited for a bar that is down since: BYD's bar back instead.)
            hiddenForHold = false;
            updateFrontWatch();
            if (journal.held) byd.restore(why, display);
        } else {
            applyBydNow();
            updatePark();
        }
        // (lv2-reverseshown: said after the write, so a car log tells one that found nothing to change: ours shown over
        // BYD's screen leaves BYD's bar as it was)
        String line = "Bar: BYD's bar " + (!byd.wroteLast ? "needed no write" : restore ? "restored" : "applied")
                + when;
        if (by == BarBydDefer.BY_BOUND) log.warn(line); else log.info(line);
        publishAndSend();
        // lv2-reverseshown: BYD's bar back (or hidden for a feature): the plain cover left for it goes
        if (coverOnly && !byd.shownInBand()) dropCoverOnly("BYD's bar is back");
        updateAutoHide(); // lv2-reverse: BYD's bar may have moved (lv2-reverseshown: and what ours does with it)
    };

    /**
     * Brings our bar down: BYD's bar back first, then our windows a moment later, so there is never a frame without a
     * bar (while BYD's camera view holds the bar away, BYD's bar comes back once it has closed, or a minute out of R
     * after ours went; ours is away then).
     */
    private void bringDown(String why) {
        reason = why;
        state.removeCallbacks(firstFrameTimeout);
        state.removeCallbacks(verify);
        cover.cancel();
        state.removeCallbacks(coverCheck);
        boolean windowUp = phase == BarContract.PHASE_UP || phase == BarContract.PHASE_STARTING;
        restoreByd(why);
        autoHidden = false;
        cancelPark();
        navHiddenFor = null;
        cancelPendingHide();
        state.removeCallbacks(autoHideRecheck);
        revealed = false;
        slidingOut = false;
        expanded = false;
        ui.removeCallbacks(removeWindows);
        // lv2-reverseshown: over BYD's screen, BYD's bar shown in our band while its restore waits for the view: the
        // band window stays as the plain cover over it until it is back, so it never shows over the camera view
        if (windowUp && keepCoverOnly(why)) return;
        // lv2-reverse: never a cover over BYD's bar coming back
        if (coverOn) {
            coverOn = false;
            coverSwallows = false;
            ui.post(() -> {
                if (windows != null) windows.setCover(BarContract.SURFACE_BAR, false, false);
            });
        }
        ui.postDelayed(removeWindows, REMOVE_AFTER_RESTORE_MS);
    }

    private final Runnable removeWindows = () -> {
        if (windows != null) windows.removeBottom();
    };

    /**
     * lv2-reverseshown: our bar is going while BYD's screen holds BYD's bar shown in our band, its restore waiting for
     * the view to close: the band window stays where it is, its surface gone (nothing of the launcher's left in it) and
     * painted plain, until BYD's bar is back ({@link #bydFlush}) or a launcher brings ours up again in it
     * ({@link #showFreshBar}). In R it stops the taps; out of R they reach BYD's bar under it, as with ours gone. True
     * when it stays. State thread.
     */
    private boolean keepCoverOnly(String why) {
        long now = SystemClock.uptimeMillis();
        if (!nativeHold.held() || byd == null || systemDied || ended || !bydDefer.waiting()) return false;
        cover.byd(byd.shownInBand(), now);
        if (!cover.bydShows(now)) return false;
        coverOnly = true;
        coverOnlyWhy = why;
        coverOn = true;
        boolean swallow = BarNativeScreens.swallows(BarNativeScreens.MODE_COVER, reverseFresh);
        coverSwallows = swallow;
        barTouchable = swallow;
        ui.post(() -> {
            try {
                if (windows == null) return;
                windows.remove(BarContract.SURFACE_SHEET);
                windows.setSurfaceShown(BarContract.SURFACE_BAR, false);
                windows.setCover(BarContract.SURFACE_BAR, true, swallow);
                windows.setTouchable(BarContract.SURFACE_BAR, swallow);
            } catch (Throwable t) {
                log.warn("Bar: plain cover not kept: " + BarSystem.describe(t));
            }
        });
        decideMode(now);
        updateCover();
        return true;
    }

    /** lv2-reverseshown: the band window left as the plain cover goes, a moment after BYD's bar is back. */
    private void dropCoverOnly(String why) {
        if (!coverOnly) return;
        coverOnly = false;
        coverOnlyWhy = null;
        coverOn = false;
        coverSwallows = false;
        state.removeCallbacks(coverCheck);
        log.info("Bar: plain cover over BYD's bar gone (" + why + ")");
        decideMode(SystemClock.uptimeMillis());
        ui.removeCallbacks(removeWindows);
        ui.postDelayed(removeWindows, REMOVE_AFTER_RESTORE_MS);
    }

    private void layoutBar() {
        readDisplay();
        // lv2-reverse: the band's frame stays while it paints the cover over BYD's bar, at the band BYD's bar is laid
        // out for (the camera view in front would get another)
        // lv2-reverseshown: never the edge strip while BYD's screen holds the bar: away, the band window is transparent
        // and passes every touch, so it costs the view nothing, and ours comes back over BYD's bar with no resize
        boolean edge = autoHidden && !revealed && !coverOn && !nativeHold.held();
        boolean covering = !edge && autoHidden && coverOn && byd != null && byd.bandInForce > 0;
        // lv2-reverseshown: shown over BYD's screen (or its cover until our first frame), the band window keeps the
        // band it has (the app in front's, from the edge strip), and at least the one BYD's bar is laid out for
        boolean over = !edge && !covering && byd != null && (nativeMode == BarNativeScreens.MODE_SHOWN
                || nativeMode == BarNativeScreens.MODE_COVER);
        int before = windowBand;
        if (edge) {
            windowBand = 0;
        } else if (covering) {
            windowBand = bottomBand(true); // (lv2-cambar: as the screen stands; the band in force while not turned)
        } else if (over && fitsBleeding()) {
            // lv2-reverseband: from where BYD's view ends to the band's bottom, BYD's bar under it whole, the window
            // manager's frames taken where read; our bar laid out to fill it, no strip of bare ground above it
            // (lv2-cambar: the band at the bottom as the screen stands, BYD's bar's alone once it turned with the view up)
            int bottom = bottomBand(cover.bydShows(SystemClock.uptimeMillis()));
            // slimband: BYD's bar is all there is at the bottom, whatever band our home had: that alone from the start
            int shown = BarNativeScreens.shownBand(windowBand, bottom, bandFor(apps.foreground),
                    bandTurned() || slimBand());
            windowBand = BarNativeScreens.viewBand(shown, bandBottom(), edgeBydTop, edgeViewBottom, bydNavPx());
        } else if (over) {
            // lv2-reversefit (a launcher older than VERSION_BAR_FIT): shown, BYD's bar's own height
            windowBand = BarNativeScreens.overBand(nativeMode, windowBand,
                    bottomBand(cover.bydShows(SystemClock.uptimeMillis())), bandFor(apps.foreground), bydNavPx(),
                    spec.compactBand);
        } else {
            windowBand = bandFor(apps.foreground);
        }
        if (over && windowBand != before && windowBand == bydNavPx() && nativeMode == BarNativeScreens.MODE_SHOWN) {
            log.info("Bar: over BYD's screen our band is BYD's bar's own " + windowBand + " px (was " + before
                    + "), so ours covers none of the picture");
        } else if (!edge && !over && windowBand != before && windowBand > 0 && receiverStrip(apps.foreground) > 0) {
            int strip = receiverStrip(apps.foreground);
            log.info("Bar: over " + apps.foreground + " our band is " + windowBand + " px (was " + before + "), its "
                    + "bottom strip " + strip + " px" + (windowBand > strip ? ", under BYD's own bar that stays shown"
                    : ", so ours fills it and covers none of the picture"));
        }
        Rect frame = edge ? edgeFrame() : barFrame(windowBand);
        Point origin = windowOrigin();
        int parentLeft = origin.x;
        int parentTop = origin.y;
        // dock-native: over BYD's own screen the edge strip left takes no touches (a tap there is that screen's);
        // lv2-reverse: in R the band window takes them, so none reaches the view or BYD's bar under it;
        // lv2-reverseshown: out of R, shown over BYD's screen, they are our bar's
        boolean touchable = bandTouchable(nativeMode, coverSwallows);
        barTouchable = touchable;
        ui.post(() -> {
            try {
                if (windows.isShown(BarContract.SURFACE_BAR)) {
                    windows.show(BarContract.SURFACE_BAR, frame, parentLeft, parentTop, touchable);
                }
            } catch (Throwable t) {
                log.warn("Bar relayout failed: " + BarSystem.describe(t));
            }
        });
        // portrait: an open sheet goes with it (a turn, or a BYD bar write that moved the origin), after the band, so
        // the launcher has the band's keys where they are now when its panel lays out
        layoutSheet(origin);
    }

    /**
     * lv2-reverseseam: the launcher fits its bar into any band ({@link BarContract#VERSION_BAR_FIT}), so over BYD's
     * screen the band runs from where BYD's view ends ({@link BarNativeScreens#viewBand}); an older launcher keeps
     * lv2-reversefit's band, and so does a debug build told so (the scratch file lv2_bar_fit says "old").
     */
    private boolean fitsBleeding() {
        return spec.version >= BarContract.VERSION_BAR_FIT && !debugFitOld();
    }

    /**
     * Debug builds only: the scratch file {@code lv2_bar_fit} says "old": over BYD's screen the band is
     * lv2-reversefit's (BYD's bar's own height), to compare both on one build. False in a release build; read about
     * once a second.
     */
    private boolean debugFitOld() {
        if (!com.overdrive.app.BuildConfig.DEBUG) return false;
        long now = SystemClock.uptimeMillis();
        if (debugFitReadAt != 0L && now - debugFitReadAt < NATIVE_TICK_MS - 100L) return debugFitOld;
        debugFitReadAt = now;
        boolean old = false;
        try {
            java.io.File f = new java.io.File(com.overdrive.app.util.ScratchRoot.path("lv2_bar_fit"));
            old = f.isFile() && "old".equalsIgnoreCase(new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim());
        } catch (Throwable unreadable) {
            old = false;
        }
        if (old != debugFitOld) {
            log.info("Bar: debug fit " + (old ? "old: BYD's bar's height over BYD's screen"
                    : "as the launcher draws it") + " (scratch file lv2_bar_fit)");
        }
        debugFitOld = old;
        return old;
    }

    /**
     * lv2-reverseseam: the window manager's frames at the bottom of display 0 while our bar is shown (or the cover is
     * up) over BYD's screen: where BYD's bar's frame begins and where the camera view's visible frame ends, so our band
     * meets the view exactly ({@link BarNativeScreens#meetBand}). Two named window dumps, in process (a few ms each),
     * at most {@link #EDGE_READS} times a hold. State thread.
     */
    private void readEdge() {
        if (ended || systemDied || byd == null || !nativeHold.held() || edgeReads >= EDGE_READS) return;
        if (nativeMode != BarNativeScreens.MODE_SHOWN && nativeMode != BarNativeScreens.MODE_COVER) return;
        if (!fitsBleeding()) return;
        edgeReads++;
        String pkg = holdPkg != null ? holdPkg : BarNativeScreens.listed(apps.foreground) ? apps.foreground : null;
        String nav = BarSystem.dump("window", new String[] {BarNativeScreens.NAVIGATION_BAR}, EDGE_DUMP_MAX,
                WINDOW_READ_TIMEOUT_MS);
        String view = pkg != null ? BarSystem.dump("window", new String[] {pkg}, EDGE_DUMP_MAX, WINDOW_READ_TIMEOUT_MS)
                : null;
        int top = BarNativeScreens.bydBarTop(nav);
        int bottom = BarNativeScreens.viewBottom(view, pkg);
        // (A view in front is looked at once more as it settles; one still to come is read when it does,
        // evaluateNativeHold.)
        if (edgeReads < EDGE_READS && pkg != null) state.postDelayed(edgeRead, EDGE_AGAIN_MS);
        if (top == edgeBydTop && bottom == edgeViewBottom) return;
        edgeBydTop = top;
        edgeViewBottom = bottom;
        int was = windowBand;
        layoutBar();
        log.info("Bar: over BYD's screen BYD's bar " + (top >= 0 ? "starts at y=" + top : "unread") + ", "
                + (pkg == null ? "no view in front" : bottom >= 0 ? pkg + "'s view ends at y=" + bottom
                : pkg + "'s view unread") + ": our band " + windowBand + " px from y=" + (bandBottom() - windowBand)
                + (windowBand != was ? " (was " + was + ")" : ""));
    }

    private final Runnable edgeRead = this::readEdge;

    /**
     * lv2-cambar: the screen turned with BYD's screen up, its writes waiting, so our overscan stays on the edge that was
     * the bottom: what lies at the bottom now (BYD's bar alone, a band ours still keeps, or nothing) decides what our bar
     * does there and how tall its band is ({@link #layoutBar}), and BYD's bar and the view are read again where they lie
     * now. Nothing written to display 0. State thread.
     */
    private void turnedInHold() {
        updateAutoHide();
        boolean over = nativeMode == BarNativeScreens.MODE_SHOWN || nativeMode == BarNativeScreens.MODE_COVER;
        log.info("Bar: turned with BYD's screen up: at the bottom " + (cover.bydShows(SystemClock.uptimeMillis())
                ? "BYD's bar (" + bydNavPx() + " px)" : "no BYD bar") + " and " + reservedAtBottom()
                + " px of our band; ours " + BarNativeScreens.modeName(nativeMode)
                + (over ? ", " + windowBand + " px" : ""));
        if (over) {
            state.removeCallbacks(edgeRead);
            state.post(edgeRead);
        }
    }

    /** lv2-reverseseam: a new hold (or its end): what the last one read says nothing of this one. */
    private void forgetEdge() {
        state.removeCallbacks(edgeRead);
        edgeBydTop = -1;
        edgeViewBottom = -1;
        edgeReads = 0;
        edgeViewQueued = false;
    }

    /**
     * The bottom margin apps get while {@code pkg} is in front: the band, plus that app's offset from the main app's
     * settings (or the default offset). Our own home always gets the band: it sizes itself by it. slimband: BYD's own
     * bar's height instead, the home's too ({@link BarBand}).
     */
    private int marginFor(@Nullable String pkg) {
        boolean slim = slimBand();
        if (pkg == null || isLauncher(pkg)) return slim ? bydNavPx() : spec.bandPx;
        // projbands: a receiver whose strips are known made the phone's picture for its window being the whole display
        // (overscan shortens even a window laid out under every bar, lifting its strip above ours): nothing is kept
        // from it, only BYD's bar of exactly its strip's height lying in that strip under ours (receiverMargin)
        int strip = receiverStrip(pkg);
        if (strip > 0) return ProjectionApps.receiverMargin(strip, bydNavPx(), bydInStrip(pkg));
        // carplay: a projection app ignores margins (its window lays out under every bar): BYD's bar's strip, as ours is
        if (slim && !ProjectionApps.isProjection(pkg)) return BarBand.margin(bydNavPx(), margins.offsetFor(pkg), dispH);
        int band = bandFor(pkg);
        if (band != spec.bandPx) return band;
        return Math.max(0, Math.min(spec.bandPx + margins.offsetFor(pkg), dispH > 0 ? dispH / 3 : spec.bandPx));
    }

    /** projbands: {@link #stripFor} for a launcher that draws a compact bar (our band is then that strip); else 0. */
    private int receiverStrip(@Nullable String pkg) {
        return spec.compactBand ? stripFor(pkg) : 0;
    }

    /**
     * projbands: BYD's navigation bar lies in a known receiver's bottom strip under our band
     * ({@link ProjectionApps#receiverMargin}): parked there (hide mode), or shown there (cover mode). Not while it is
     * hidden, before it parks, nor for an app that hides it itself.
     */
    private boolean bydInStrip(@NonNull String pkg) {
        return !pkg.equals(navHiddenFor) && (!spec.hideByd || parked);
    }

    /**
     * The band BYD's bar would park under while {@code pkg} is in front: its margin. projbands: over a known receiver,
     * its strip where BYD's bar is exactly that tall (its margin is nothing until then), else none
     * ({@link ProjectionApps#receiverParkBand}).
     */
    private int parkBand(@Nullable String pkg) {
        int strip = receiverStrip(pkg);
        if (strip > 0) return ProjectionApps.receiverParkBand(strip, bydNavPx());
        return marginFor(pkg);
    }

    /**
     * carplay: our band while {@code pkg} is in front. A phone projection app draws its picture down to the top of BYD's
     * bar and leaves only that strip free, whatever the insets say, so over one our band is BYD's bar's own height: it
     * covers that strip and none of the picture. Only for a launcher that draws a compact bar, over BYD's navigation
     * bar of a known height; the spec's band everywhere else. projbands: over BYD's receivers whose strips are known,
     * exactly their bottom strip ({@link #stripFor}), whatever BYD's own bar measures. slimband: BYD's bar's height
     * over every other app too ({@link BarBand}), the spec's band over our home.
     */
    private int bandFor(@Nullable String pkg) {
        if (!spec.compactBand) return spec.bandPx;
        int strip = ProjectionApps.receiverBand(stripFor(pkg), bydShownPx(), spec.bandPx);
        int band = ProjectionApps.bandFor(pkg, spec.bandPx, bydNavPx(), strip);
        if (band != spec.bandPx || ProjectionApps.isProjection(pkg)) return band;
        return BarBand.over(slimBand(), pkg == null || isLauncher(pkg), bydNavPx(), spec.bandPx);
    }

    /** slimband: nothing is kept from apps beyond BYD's own bar, and our bar over them is as tall ({@link BarBand}). */
    private boolean slimBand() {
        return BarBand.slim(spec.version, spec.compactBand, bydNavPx(), spec.bandPx);
    }

    /**
     * projbands: how tall BYD's own bar stands at the bottom whatever ours does: its navigation bar in cover mode
     * (Hide BYD's bar off), any other bottom window always; 0 where our policy hides it or parks it under ours.
     */
    private int bydShownPx() {
        BydBar b = byd;
        if (b == null || b.heightPx <= 0) return 0;
        if (b.kind == BarContract.BYD_OTHER) return b.heightPx;
        return b.kind == BarContract.BYD_NAVIGATION_BAR && !spec.hideByd ? b.heightPx : 0;
    }

    /**
     * projbands: the bottom strip a receiver whose strips are known ({@link ProjectionApps#knownBands}) leaves free
     * under its picture while {@code pkg} is in front: the framework's navigation_bar_height at display 0's density,
     * which it laid out with. 0 for any other app, when unreadable, and when taller than our band for a launcher that
     * fits its bar into no taller band (before {@link BarContract#VERSION_BAR_FIT}).
     */
    private int stripFor(@Nullable String pkg) {
        if (!ProjectionApps.knownBands(pkg)) return 0;
        readStrips();
        int strip = navStripPx;
        return strip > spec.bandPx && spec.version < BarContract.VERSION_BAR_FIT ? 0 : Math.max(0, strip);
    }

    /** projbands: the receivers' two strips, read again only when display 0's density changed. State thread. */
    private void readStrips() {
        if (stripsDpi == dpi && navStripPx >= 0) return;
        stripsDpi = dpi;
        statusStripPx = ProjectionApps.frameworkPx(ProjectionApps.STATUS_BAR_HEIGHT, dpi);
        navStripPx = ProjectionApps.frameworkPx(ProjectionApps.NAVIGATION_BAR_HEIGHT, dpi);
        log.info("Bar: BYD's receivers' strips at " + dpi + " dpi: " + statusStripPx + " px at the top, " + navStripPx
                + " px at the bottom (the framework's status_bar_height and navigation_bar_height)");
    }

    /** BYD's navigation bar's own height as measured, in px; 0 when it isn't a navigation bar of a known height. */
    private int bydNavPx() {
        BydBar b = byd;
        return b != null && b.kind == BarContract.BYD_NAVIGATION_BAR ? b.heightPx : 0;
    }

    /**
     * lv2-cambar: our overscan along the screen's bottom as it stands ({@link BarOverscan#bandAtBottom}), from what was
     * last written: the band's own part, none once a turn has put it on a side. 0 with nothing of ours in force.
     */
    private int reservedAtBottom() {
        if (!journal.held || !journal.overscanTouched) return 0;
        return BarOverscan.bandAtBottom(journal.overscanApplied, journal.overscanOriginal, rotation);
    }

    /** lv2-cambar: the band at the screen's bottom as it stands over BYD's screen ({@link BarNativeScreens#bottomBand}). */
    private int bottomBand(boolean bydInBand) {
        return BarNativeScreens.bottomBand(reservedAtBottom(), bydInBand, bydNavPx());
    }

    /** lv2-cambar: the screen has turned since the band in force was written (its write waiting for BYD's screen). */
    private boolean bandTurned() {
        return byd != null && byd.bandRotation >= 0 && byd.bandRotation != rotation;
    }

    /** Re-reads the margins setting; returns whether it changed. Cheap (one settings call). */
    private boolean refreshMargins() {
        try {
            return margins.set(BarSystem.globalGet(BarMargins.SETTING));
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /**
     * The band: full display width, spec's height, above the original bottom overscan (lv2-portrait2: the screen's
     * bottom as it stands, which is a side of the panel on a turned screen).
     */
    private Rect barFrame(int band) {
        Rect o = BarOverscan.turned(originalOverscan, rotation);
        int bottom = bandBottom();
        return new Rect(o.left, bottom - band, dispW - o.right, bottom);
    }

    /** The band's bottom edge in display px: the screen's bottom as it stands, above the original overscan. */
    private int bandBottom() {
        return dispH - BarOverscan.turned(originalOverscan, rotation).bottom;
    }

    private Rect edgeFrame() {
        Rect o = BarOverscan.turned(originalOverscan, rotation);
        int bottom = dispH - o.bottom;
        int edge = Math.max(8, spec.edgePx);
        return new Rect(o.left, bottom - edge, dispW - o.right, bottom);
    }

    /**
     * lv2-portrait2: where the window manager places the bar's windows from: the display less its overscan as the
     * screen stands now. That is the original overscan's left and top while the band lies along the screen's bottom;
     * on a screen just turned the band still lies along a side until it has been moved, and the windows must not
     * follow it there. Remembered for {@link #windowOriginMoved}.
     */
    private Point windowOrigin() {
        Point o = originNow();
        windowLeft = o.x;
        windowTop = o.y;
        return o;
    }

    private Point originNow() {
        Rect now = new Rect();
        try {
            BarSystem.overscanOf(display, now);
        } catch (Throwable t) {
            now.set(originalOverscan);
        }
        Rect o = BarOverscan.turned(now, BarOverscan.rotationOf(display));
        return new Point(o.left, o.top);
    }

    /** lv2-portrait2: a BYD bar write moved the origin the bar's windows were placed from (the screen had turned). */
    private boolean windowOriginMoved() {
        if (display == null || (phase != BarContract.PHASE_UP && phase != BarContract.PHASE_STARTING)) return false;
        Point now = originNow();
        return now.x != windowLeft || now.y != windowTop;
    }

    private void captureOriginalOverscan() {
        if (journal.held) {
            originalOverscan.set(journal.overscanOriginal);
            return;
        }
        try {
            BarSystem.overscanOf(display, originalOverscan);
        } catch (Throwable t) {
            originalOverscan.setEmpty();
        }
    }

    private void readDisplay() {
        if (display == null) return;
        Point p = new Point();
        display.getRealSize(p);
        dispW = p.x;
        dispH = p.y;
        DisplayMetrics m = new DisplayMetrics();
        display.getRealMetrics(m);
        dpi = m.densityDpi;
        rotation = BarOverscan.rotationOf(display);
    }

    // ── Auto-hide ────────────────────────────────────────────────────────────────────────────────────────────────

    private void updateAutoHide() {
        updateAutoHideNow();
        updateCover(); // lv2-reverse
        edgeIfAway(); // lv2-reverseshown
    }

    /**
     * lv2-reverseshown: the band window kept its frame through BYD's screen (it never shrinks to the edge strip while
     * that holds the bar); still slid away once it has gone (over a full-screen app), it goes back to the edge strip,
     * so nothing transparent of ours lies over the app's bottom taking its touches.
     */
    private void edgeIfAway() {
        if (phase == BarContract.PHASE_UP && autoHidden && !revealed && !slidingOut && !coverOn && !nativeHold.held()
                && windowBand > 0) {
            layoutBar();
        }
    }

    private void updateAutoHideNow() {
        state.removeCallbacks(autoHideRecheck);
        if (phase != BarContract.PHASE_UP) {
            cancelPendingHide();
            return;
        }
        if (nativeHold.held()) {
            // dock-native: BYD's own screen (the camera view, R), whatever the setting, the home included. (BYD's own
            // bar stays as it is meanwhile: applyByd waits for the hold to end.)
            cancelPendingHide();
            if (decideMode(SystemClock.uptimeMillis()) == BarNativeScreens.MODE_SHOWN) {
                // lv2-reverseshown: BYD's bar shows in our band: ours stays drawn over it, exactly as ever, covering no
                // more of the view; back at once where it had stepped aside (the view shows the navigation bar again)
                if (autoHidden) setAutoHidden(false, "shown over BYD's screen");
                return;
            }
            // Nothing of BYD's in our band (the view hides the navigation bar itself): away at once.
            if (!autoHidden) {
                setAutoHidden(true, "steps aside for BYD's screen: "
                        + BarNativeScreens.describe(nativeHold.reasons(), apps.foreground, topWindowPkg));
            } else if (revealed) {
                // Revealed over a full-screen app: it slides away (the launcher then shrinks it to the edge strip).
                revealed = false;
                publishAndSend();
            }
            return;
        }
        // The climate panel doesn't count: it opens over a fullscreen app with the bar revealed, so the app keeps the
        // whole screen and never relayouts behind the panel. projbands: nor over BYD's receivers whose strips are
        // known while our band is that strip: the phone's picture never grows into it, so hiding ours would only
        // leave it empty.
        boolean eligible = spec.autoHide == BarContract.AUTOHIDE_FULLSCREEN && !apps.foregroundHome
                && !isLauncher(apps.foreground) && receiverStrip(apps.foreground) <= 0;
        boolean want;
        long now = SystemClock.uptimeMillis();
        if (!eligible) {
            want = false;
        } else if (!Objects.equals(fullscreenFor, apps.foreground)
                && now - foregroundAt < FULLSCREEN_STALE_MS) {
            // The flag is still the previous app's (the home's, say): hold the bar as it is until this app's own
            // visibility arrives, or long enough has passed that it would have (it did not change).
            want = autoHidden;
            state.postDelayed(autoHideRecheck, foregroundAt + FULLSCREEN_STALE_MS - now);
        } else {
            want = apps.fullscreen;
        }
        if (want && !autoHidden) {
            // A short settle, so an app that flashes fullscreen while it starts doesn't move every app twice.
            if (!hidePending) {
                hidePending = true;
                state.postDelayed(autoHideCommit, HIDE_SETTLE_MS);
            }
            return;
        }
        cancelPendingHide();
        if (want == autoHidden) return;
        setAutoHidden(want, want ? "auto-hide on" : "auto-hide off");
    }

    private void cancelPendingHide() {
        hidePending = false;
        state.removeCallbacks(autoHideCommit);
    }

    private final Runnable autoHideRecheck = () -> {
        // Long enough in front: its fullscreen flag, unchanged, is its own. No visibility came, so its window's flag
        // is read now too (an app that hides the status bar with its window may change no visibility at all).
        fullscreenFor = apps.foreground;
        checkWindowFullscreen();
        updateAutoHide();
    };

    /** Whether the app in front draws full screen: by the visibility's flag, or by its own window's. */
    private boolean fullscreenNow() {
        return sysUiFull || (windowFullFor != null && windowFullFor.equals(apps.foreground));
    }

    private final Runnable windowCheck = this::checkWindowFullscreen;

    private void scheduleWindowCheck(long delayMs) {
        state.removeCallbacks(windowCheck);
        state.postDelayed(windowCheck, delayMs);
    }

    /**
     * Reads from the window manager's policy whether the app in front hides the status bar with its own window
     * (FLAG_FULLSCREEN, a fullscreen theme): video players, games and cameras often do, and the visibility, which only
     * carries a view's flags, never says. Only for auto-hide: nothing is read while it is off, at the home, under the
     * climate panel, or when the visibility already says fullscreen. About 10 ms, on this thread.
     */
    private void checkWindowFullscreen() {
        String fg = apps.foreground;
        if (phase != BarContract.PHASE_UP || renderer == null || spec.autoHide != BarContract.AUTOHIDE_FULLSCREEN
                || fg == null || apps.foregroundHome || isLauncher(fg) || expanded || sysUiFull) {
            return;
        }
        BarSystem.TopWindow top = BarSystem.topWindow(display != null ? display.getDisplayId() : 0,
                WINDOW_READ_TIMEOUT_MS);
        if (top == null) return;
        noteTopWindow(top.pkg); // dock-native: read anyway, so BYD's screen's window counts too
        String full = top.fullscreen && fg.equals(top.pkg) ? fg : null;
        // Not yet: the app may still be starting (its window not the top one yet). Read again later, a few times.
        if (full == null && Objects.equals(fg, apps.foreground) && windowCheckRound + 1 < WINDOW_CHECKS_MS.length
                && SystemClock.uptimeMillis() - foregroundAt < WINDOW_CHECKS_MS[WINDOW_CHECKS_MS.length - 1]) {
            windowCheckRound++;
            long due = foregroundAt + WINDOW_CHECKS_MS[windowCheckRound] - SystemClock.uptimeMillis();
            scheduleWindowCheck(Math.max(WINDOW_CHECK_AFTER_VISIBILITY_MS, due));
        }
        // Fullscreen by its window: nothing tells when that flag goes, so look again now and then while it lasts (an
        // app that leaves fullscreen and stays in front gets the bar back within that time).
        if (full != null) scheduleWindowCheck(WINDOW_POLL_MS);
        if (Objects.equals(full, windowFullFor)) return;
        windowFullFor = full;
        boolean now = fullscreenNow();
        if (now == apps.fullscreen) return;
        log.info("Bar: " + fg + (now ? " went fullscreen (its window hides the status bar)"
                : " left fullscreen (its window shows the status bar)"));
        apps.fullscreen = now;
        fullscreenFor = fg;
        sendApps();
        updateAutoHide();
        if (!parked) updatePark();
    }

    private final Runnable autoHideCommit = () -> {
        if (!hidePending) return;
        hidePending = false;
        if (phase == BarContract.PHASE_UP && !autoHidden) setAutoHidden(true, "auto-hide on");
    };

    private void setAutoHidden(boolean want, String why) {
        log.info("Bar: auto-hide " + (want ? "on" : "off") + " (" + apps.foreground + ")");
        autoHidden = want;
        revealed = false;
        slidingOut = want;
        if (!want && parkKept()) {
            // lv2-reverse: back after BYD's screen (lv2-reverseshown: or shown over it again), BYD's bar still parked
            // under the band as before it (every write waited): parked it stays, so nothing is written and the app in
            // front doesn't lay out again; the plain paint keeps it out of sight while ours slides back in.
            parked = true;
            parkConfirming = false;
            state.removeCallbacks(parkNow);
            state.removeCallbacks(parkUnconfirmed);
            log.info("Bar: BYD's bar still parked under ours " + (bydDefer.held() ? "over" : "after")
                    + " BYD's screen; nothing to write");
        } else {
            // Our bar slides away: the policy hides BYD's bar for the app's whole screen, and keeps it hidden while
            // ours comes back; it is parked again once ours is steady.
            cancelPark();
        }
        // Apps get the whole screen (or the band back) once: one relayout of the app per change, never per frame.
        applyByd(why);
        // lv2-reverseshown: back over BYD's bar within the hold: the plain paint is on before the window grows over it
        if (!want && bydDefer.held()) updateCover();
        if (!want) layoutBar();
        // lv2-reverse: the cover goes on under our bar before the launcher slides it away
        updateCover();
        // Hiding: the launcher slides the bar away, then calls setRevealed(false) and the window shrinks to the edge.
        publishAndSend();
        if (!want) updatePark();
    }

    /**
     * lv2-reverse: our bar comes back over BYD's bar still parked as it was before BYD's screen (the hold kept every
     * write waiting), for the band the app in front gets, and parking still wants it there. lv2-reverseshown: or it is
     * back over it within the hold (shown over BYD's screen again), where nothing has been written since: parked it is.
     */
    private boolean parkKept() {
        if (byd == null || !byd.parked) return false;
        if (bydDefer.held()) return true;
        // (projbands: a known receiver's park band, its strip: its margin is nothing while it isn't parked)
        return byd.bandInForce == parkBand(apps.foreground)
                && (sysUiVisibility & View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) == 0 && parkWanted();
    }

    // ── lv2-reverse: the cover over BYD's bar ────────────────────────────────────────────────────────────────────

    /**
     * Puts the plain paint over BYD's bar on or off ({@link BarNativeScreens.Cover}), and the band window's touches
     * with it ({@link BarNativeScreens#swallows}, {@link BarNativeScreens#touchable}): while BYD's screen holds the
     * bar, our bar shown over it takes them out of R and the window stops them in R; away, the empty band window takes
     * none (they are that screen's); the cover alone stops them in R and lets them through to BYD's bar under it out
     * of R. The paint keeps the band's frame. State thread.
     */
    private void updateCover() {
        if (ui == null) return;
        long now = SystemClock.uptimeMillis();
        boolean held = nativeHold.held();
        int mode = decideMode(now);
        boolean window = bandWindow();
        boolean want = window && cover.wanted(held, now);
        state.removeCallbacks(coverCheck);
        long next = want ? cover.nextChange(now) : -1L;
        if (next > now) state.postDelayed(coverCheck, next - now);
        boolean frame = want != coverOn;
        if (frame && want) {
            log.info("Bar: band painted plain under the bar (BYD's bar in it " + (!held ? "while ours comes back"
                    : "while " + (holdPkg != null ? holdPkg + " is up" : "the car is in R")) + ", its writes waiting)");
        } else if (frame) {
            log.info("Bar: band's plain paint off (" + (!window ? "the bar is down"
                    : !held ? "our bar is back"
                    : (sysUiVisibility & View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) != 0
                    ? apps.foreground + " hides the navigation bar" : "BYD's bar no longer under the band") + ")");
        }
        boolean windowWasEdge = windowBand == 0;
        coverOn = want;
        boolean swallow = BarNativeScreens.swallows(coverOnly ? BarNativeScreens.MODE_COVER : mode, reverseFresh);
        boolean touchable = bandTouchable(mode, swallow);
        if (frame || swallow != coverSwallows || touchable != barTouchable) {
            coverSwallows = swallow;
            barTouchable = touchable;
            ui.post(() -> {
                try {
                    if (windows == null) return;
                    windows.setCover(BarContract.SURFACE_BAR, want, swallow);
                    windows.setTouchable(BarContract.SURFACE_BAR, touchable);
                } catch (Throwable t) {
                    log.warn("Bar: cover or touch flag not changed: " + BarSystem.describe(t));
                }
            });
        }
        // Stepped aside: the band's frame for the cover, the edge strip without it. A cover going on over a window
        // still the band's waits for the launcher's slide-out (onRevealed lays it out), so nothing moves mid-slide;
        // lv2-reverseshown: so does one going off while ours slides away (shown, then the view went full screen).
        if (frame && autoHidden && !revealed && !slidingOut && (!want || windowWasEdge)) layoutBar();
    }

    /** lv2-reverseshown: BYD's bar slid out of the band, or the linger ended: what ours does may change with it. */
    private final Runnable coverCheck = this::updateAutoHide;

    /** lv2-reverseshown: the band window is there: our bar up or coming up, or left as the plain cover. */
    private boolean bandWindow() {
        return coverOnly || ((phase == BarContract.PHASE_UP || phase == BarContract.PHASE_STARTING) && renderer != null
                && !systemDied);
    }

    /** lv2-reverseshown: whether the band window takes touches; one left as the plain cover only ever to stop them. */
    private boolean bandTouchable(int mode, boolean swallows) {
        return coverOnly ? swallows : BarNativeScreens.touchable(mode, swallows);
    }

    /**
     * lv2-reverseshown: what our bar does over BYD's screen now ({@link BarNativeScreens#mode}): shown where BYD's bar
     * shows in our band (its writes waiting), the plain cover there while the launcher can't draw ours, else away; none
     * without a hold or a band window. A change is logged with why; leaving shown closes an open sheet (it belonged to
     * our bar over the view). State thread.
     */
    private int decideMode(long now) {
        cover.byd(byd != null && byd.shownInBand(), now);
        boolean draws = phase == BarContract.PHASE_UP && renderer != null && !systemDied && !coverOnly;
        // lv2-cambar: a band our overscan still keeps at the screen's bottom, BYD's bar hidden: ours stays shown in it
        boolean reserved = BarNativeScreens.reserved(reservedAtBottom(), spec.bandPx);
        int mode = bandWindow() ? BarNativeScreens.mode(nativeHold.held(), cover.bydShows(now), reserved, draws)
                : BarNativeScreens.MODE_NONE;
        if (mode == nativeMode) return mode;
        int was = nativeMode;
        nativeMode = mode;
        if (mode != BarNativeScreens.MODE_NONE) {
            nativeModesSeen |= 1 << mode;
            log.info("Bar: BYD's screen: " + BarNativeScreens.modeName(mode) + " (" + modeWhy(mode) + ")");
            if (mode != BarNativeScreens.MODE_SHOWN) {
                closeSheetForNative(mode == BarNativeScreens.MODE_AWAY ? "our bar steps aside" : "our bar is gone");
            }
        }
        publishAndSend(); // (the launcher brings ours back over BYD's bar at once, no slide: BarState.nativeMode)
        // lv2-reversefit: into shown the band window takes BYD's bar's height (BarNativeScreens.overBand), and the cover
        // that follows shown covers BYD's bar whole again: our own window only, nothing written to display 0. Out of the
        // hold afterHold lays it out for the app in front; away, the empty window keeps its frame (no move mid-slide).
        if (windowBand > 0 && phase == BarContract.PHASE_UP && (mode == BarNativeScreens.MODE_SHOWN
                || (was == BarNativeScreens.MODE_SHOWN && mode == BarNativeScreens.MODE_COVER))) {
            layoutBar();
        }
        // lv2-reverseseam: where BYD's bar and the view lie, read once now and once more in a moment (posted: never
        // in the middle of a decision)
        if ((mode == BarNativeScreens.MODE_SHOWN || mode == BarNativeScreens.MODE_COVER) && edgeReads == 0) {
            state.removeCallbacks(edgeRead);
            state.post(edgeRead);
        }
        return mode;
    }

    /** lv2-reverseshown: why the mode is what it is, for its line. */
    private String modeWhy(int mode) {
        switch (mode) {
            case BarNativeScreens.MODE_SHOWN:
                return (cover.bydShows(SystemClock.uptimeMillis())
                        ? "BYD's bar is in our band, its writes waiting: ours stays drawn over it"
                        : "BYD's bar is hidden but our band is still kept at the bottom (" + reservedAtBottom()
                                + " px), its writes waiting: ours stays drawn in it")
                        + (reverseFresh ? "; taps held off in R" : "");
            case BarNativeScreens.MODE_COVER:
                return "BYD's bar is in our band and the launcher can't draw ours: a plain cover over it ("
                        + (coverOnly ? coverOnlyWhy : "its first frame is still to come") + ")";
            default:
                return "our bar steps aside: " + (byd != null && byd.shownInBand()
                        && (sysUiVisibility & View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) != 0
                        ? apps.foreground + " hides the navigation bar itself"
                        : byd == null || byd.bandInForce <= 0 ? "no band in force"
                        : bandTurned() ? "BYD's bar is hidden and the band is along a side since the screen turned"
                        : "BYD's bar is hidden, not in our band");
        }
    }

    /** dock-native: the bar's full-screen sheet (the climate panel) closes over BYD's screen: it would cover it. */
    private void closeSheetForNative(String why) {
        if (!expanded) return;
        expanded = false;
        ui.post(() -> windows.hide(BarContract.SURFACE_SHEET));
        log.info("Bar: climate panel closed for BYD's screen (" + why + ")");
        publishAndSend();
    }

    /**
     * lv2-reverseshown: a tap that started on the band window was held off (R, our bar shown over BYD's screen or the
     * plain cover up). Counted for the launcher ({@link BarState#heldTaps}), which says why nothing happened; logged
     * once per hold, and counted for the line at its end.
     */
    private void onTapHeld(int id) {
        if (id != BarContract.SURFACE_BAR || ended) return;
        heldInHold++;
        if (heldInHold == 1) {
            log.info("Bar: BYD's screen: a tap held off in R (" + BarNativeScreens.modeName(nativeMode) + ")");
        }
        if (nativeMode != BarNativeScreens.MODE_SHOWN) return; // (nothing of ours drawn to say it)
        heldTaps++;
        publishAndSend();
    }

    // ── dock-native: BYD's own screens ───────────────────────────────────────────────────────────────────────────

    private void gearChanged(int gear) {
        lastGearChange = gear;
        if (evaluateNativeHold("gear " + com.overdrive.app.monitor.GearMonitor.gearToString(gear))) updateAutoHide();
    }

    /**
     * Looks again at what holds the bar away from BYD's own screens ({@link BarNativeScreens}): R, the app in front on
     * display 0, the owner of its top window. True when the hold began or ended, its own part done (the log, the
     * climate panel closed, the bar's touches); the caller then updates the auto-hide, which slides the bar away (at
     * once, whatever the setting) or back. Any reason that comes back during the settle keeps it away without a gap.
     */
    private boolean evaluateNativeHold(String why) {
        long now = SystemClock.uptimeMillis();
        boolean freshBefore = reverseFresh;
        boolean reverse = reverseNow();
        noteReverse(reverse);
        int reasons = BarNativeScreens.reasons(reverse, apps.foreground, topWindowPkg);
        long since = nativeHold.since();
        boolean changed = nativeHold.update(reasons, now);
        scheduleNativeTick(now);
        boolean held = nativeHold.held();
        if (barTop != null) barTop.onNativeScreen(held);
        if (held && (reasons & BarNativeScreens.FRONT) != 0) {
            holdPkg = apps.foreground;
        } else if (held && (reasons & BarNativeScreens.WINDOW) != 0) {
            holdPkg = topWindowPkg;
        }
        // BYD's bar writes wait while this holds; the latest goes once it has ended (out of R also a restore after
        // its cap, any write after the sanity bound), posted so that a write the caller makes for the same look (the
        // bar back) goes instead.
        if (bydDefer.update(held, reverseFresh, now)) {
            state.removeCallbacks(bydFlush);
            state.post(bydFlush);
        }
        if (!held) holdPkg = null;
        // lv2-reverseseam: BYD's screen came to the front after the hold's first read (R came first): its window is
        // read as the hold's second, once it has had a moment to lay out
        if (held && holdPkg != null && edgeReads == 1 && edgeViewBottom < 0 && !edgeViewQueued) {
            edgeViewQueued = true;
            state.removeCallbacks(edgeRead);
            state.postDelayed(edgeRead, EDGE_AGAIN_MS);
        }
        // (Logged only with our bar up or coming up, the first time it is during a hold: the host runs while the bar
        // is off too, and hears every R.)
        boolean shown = phase == BarContract.PHASE_UP || phase == BarContract.PHASE_STARTING;
        if (held && shown && !nativeHoldLogged && reasons != 0) {
            nativeHoldLogged = true;
            nativeModesSeen = 0;
            heldInHold = 0;
            // (lv2-reverseshown: what our bar does over it follows, "Bar: BYD's screen: shown|away|cover (why)")
            log.info("Bar: BYD's screen up: " + BarNativeScreens.describe(reasons, apps.foreground, topWindowPkg)
                    + " (" + why + ")");
        }
        if (!changed) {
            // lv2-reverse: R began or ended by a fresh reading within the hold: taps stop only in R
            if (reverseFresh != freshBefore) {
                if (held && (nativeMode == BarNativeScreens.MODE_SHOWN || nativeMode == BarNativeScreens.MODE_COVER)) {
                    log.info("Bar: BYD's screen: " + (reverseFresh ? "taps held off (R)"
                            : nativeMode == BarNativeScreens.MODE_SHOWN ? "our bar takes taps again (out of R)"
                            : "taps go through to BYD's bar (out of R)"));
                }
                // lv2-reverseshown: the climate panel stays closed in R (one opened out of R over the view goes now)
                if (held && reverseFresh) closeSheetForNative("R");
                updateCover();
            }
            return false;
        }
        forgetEdge(); // lv2-reverseseam: each hold reads BYD's bar and the view afresh
        if (held) {
            nativeVisibilityLogged = false;
            // The panel is full screen over every app: it would cover the camera view.
            closeSheetForNative("its screen came up");
        } else if (nativeHoldLogged) {
            nativeHoldLogged = false;
            log.info("Bar: back after BYD's screen (" + ((now - since) / 1000L) + " s; "
                    + BarNativeScreens.modesSeen(nativeModesSeen, heldInHold) + ")");
        }
        // lv2-reverse: once it ends, the cover over BYD's bar stays a moment under ours sliding back in.
        if (held) cover.cancel(); else cover.holdEnded(now);
        // lv2-reverseshown: shown over BYD's screen all along, ours is where it was: what waited follows the front app
        if (!held) afterHold();
        // The edge strip left behind takes no touches while BYD's screen is up (see updateCover, which the caller's
        // updateAutoHide runs); the window keeps its frame (the launcher's slide goes on) and takes them again after.
        return true;
    }

    /**
     * lv2-reverseshown: the hold just ended with our bar shown over BYD's screen (the away case comes back through
     * {@link #setAutoHidden}): BYD's bar is as it was before it, parked it stays, and the band window and the margins
     * follow the app in front now, nothing written where nothing changed. Runs before the write that waited
     * ({@link #bydFlush}, posted), which then finds nothing to change. State thread.
     */
    private void afterHold() {
        decideMode(SystemClock.uptimeMillis());
        if (phase != BarContract.PHASE_UP || autoHidden || byd == null || systemDied) return;
        if (!parked && parkKept()) {
            parked = true;
            parkConfirming = false;
            state.removeCallbacks(parkNow);
            state.removeCallbacks(parkUnconfirmed);
            log.info("Bar: BYD's bar still parked under ours after BYD's screen; nothing to write");
        }
        // The window kept the band over BYD's bar; BYD's bar is laid out for the app in front: ours follows, no write.
        if (windowBand > 0 && windowBand != bandFor(apps.foreground) && byd.bandInForce == marginFor(apps.foreground)) {
            layoutBar();
        }
        followFront();
        // A visibility that came during the hold: the app in front may hide the navigation bar itself.
        if (parked && !BarNativeScreens.listed(apps.foreground)) onParkedVisibility(sysUiVisibility); else updatePark();
    }

    /** Whether the car is in R for the bar (a debug build's scripted gear first). */
    private boolean reverseNow() {
        int fresh;
        try {
            fresh = com.overdrive.app.monitor.GearMonitor.getInstance().getCurrentGearIfFresh();
        } catch (Throwable t) {
            fresh = -1;
        }
        boolean accOff;
        try {
            accOff = com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative()
                    && !com.overdrive.app.monitor.AccMonitor.isAccOn();
        } catch (Throwable t) {
            accOff = false;
        }
        int debug = debugGear();
        reverseFresh = BarNativeScreens.freshReverse(debug, fresh);
        return BarNativeScreens.reverse(debug, fresh, lastGearChange, accOff);
    }

    /** R began or ended: a few seconds in, the app in front is logged when it is no listed camera screen. */
    private void noteReverse(boolean reverse) {
        if (reverse == wasReverse) return;
        wasReverse = reverse;
        state.removeCallbacks(reverseLook);
        if (!reverse) return;
        reverseFrontLogged = false;
        state.postDelayed(reverseLook, REVERSE_LOOK_MS);
    }

    private final Runnable reverseLook = () -> {
        if (!wasReverse || reverseFrontLogged || phase != BarContract.PHASE_UP) return;
        if (BarNativeScreens.listed(apps.foreground) || BarNativeScreens.listed(topWindowPkg)) return;
        reverseFrontLogged = true;
        // The bar is away for R anyway; this tells which app shows a reverse view no list knows (or that none came).
        log.info("Bar: " + (REVERSE_LOOK_MS / 1000L) + " s into R, " + apps.foreground
                + " is in front (not a listed camera screen)");
    };

    /** While held: again every second, or when the settle is over; debug builds also while the bar is up. */
    private void scheduleNativeTick(long now) {
        state.removeCallbacks(nativeTick);
        if (ended || systemDied) return;
        long delay;
        if (nativeHold.held()) {
            long release = nativeHold.releaseAt();
            delay = release >= 0 ? Math.max(1L, Math.min(NATIVE_TICK_MS, release - now)) : NATIVE_TICK_MS;
        } else if (com.overdrive.app.BuildConfig.DEBUG && phase == BarContract.PHASE_UP) {
            delay = NATIVE_TICK_MS;
        } else {
            return;
        }
        state.postDelayed(nativeTick, delay);
    }

    private final Runnable nativeTick = () -> {
        if (ended || systemDied) return;
        // A BYD bar write waits and no launcher is attached (the task listener stops with it): nothing else would tell
        // the hold that BYD's camera view left the front.
        if (renderer == null && bydDefer.waiting()) readTasks();
        // Only a window holds the bar away (no listed app's task in front): is that window still on top?
        if ((nativeHold.reasons() & BarNativeScreens.WINDOW) != 0 && !BarNativeScreens.listed(apps.foreground)
                && SystemClock.uptimeMillis() - topWindowReadAt >= NATIVE_WINDOW_POLL_MS) {
            readTopWindowNow();
        }
        if (evaluateNativeHold("look")) updateAutoHide();
    };

    private final Runnable nativeWindowCheck = this::readTopWindowNow;

    /**
     * The window manager's top window of display 0, read for the hold (about 10 ms); unreadable counts as none. With the
     * bar up, or while a BYD bar write waits for the hold to end.
     */
    private void readTopWindowNow() {
        if (systemDied || ((phase != BarContract.PHASE_UP || renderer == null) && !bydDefer.waiting())) return;
        BarSystem.TopWindow top = BarSystem.topWindow(display != null ? display.getDisplayId() : 0,
                WINDOW_READ_TIMEOUT_MS);
        noteTopWindow(top != null ? top.pkg : null);
    }

    /** The owner of display 0's top window, as just read: a listed one holds the bar away. */
    private void noteTopWindow(@Nullable String pkg) {
        topWindowReadAt = SystemClock.uptimeMillis();
        if (Objects.equals(pkg, topWindowPkg)) return;
        topWindowPkg = pkg;
        if (evaluateNativeHold("window")) updateAutoHide();
    }

    /**
     * Debug builds only: the gear the scratch file {@code lv2_bar_gear} names (R, N, D or P), standing in for the car's
     * on an emulator; -1 (the car's own) when the file is missing, and always in a release build. Read at most about
     * once a second.
     */
    private int debugGear() {
        if (!com.overdrive.app.BuildConfig.DEBUG) return -1;
        long now = SystemClock.uptimeMillis();
        if (debugGearReadAt != 0L && now - debugGearReadAt < NATIVE_TICK_MS - 100L) return debugGear;
        debugGearReadAt = now;
        int g = -1;
        try {
            java.io.File f = new java.io.File(com.overdrive.app.util.ScratchRoot.path("lv2_bar_gear"));
            if (f.isFile()) {
                g = BarNativeScreens.gearOf(new String(java.nio.file.Files.readAllBytes(f.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable unreadable) {
            g = -1;
        }
        if (g != debugGear) {
            log.info("Bar: debug gear " + (g < 0 ? "off (the car's own)"
                    : com.overdrive.app.monitor.GearMonitor.gearToString(g)) + " (scratch file lv2_bar_gear)");
        }
        debugGear = g;
        return g;
    }

    // ── Parking BYD's bar under ours ─────────────────────────────────────────────────────────────────────────────

    /** Whether BYD's bar should be parked under ours now: our bar steadily up, in hide mode, over a window that shows
     *  the navigation bar. */
    private boolean parkWanted() {
        if (phase != BarContract.PHASE_UP || autoHidden || renderer == null || systemDied || !spec.hideByd) return false;
        // Never while BYD's camera view holds the bar away: its writes wait then.
        if (bydDefer.held()) return false;
        if (!byd.parkable(parkBand(apps.foreground))) return false;
        String fg = apps.foreground;
        if (fgKey().equals(navHiddenFor)) return false;
        // An older launcher's home hides the navigation bar itself while our bar is up.
        return spec.homeShowsNavigation || !isLauncher(fg);
    }

    /** Parks BYD's bar once the bar has been steady for a moment; unparks at once when parking is no longer wanted. */
    private void updatePark() {
        if (bydDefer.held()) {
            // lv2-reverseshown: BYD's bar stays exactly as it is while BYD's screen holds the bar (every write waits):
            // neither parked nor unparked, so ours shown over it keeps it parked; looked at again once it ends.
            state.removeCallbacks(parkNow);
            return;
        }
        if (!parkWanted()) {
            state.removeCallbacks(parkNow);
            if (parked) {
                cancelPark();
                applyByd("unpark");
                publishAndSend();
            }
            return;
        }
        if (parked) return;
        state.removeCallbacks(parkNow);
        state.postDelayed(parkNow, PARK_SETTLE_MS);
    }

    /** The app in front as {@link #navHiddenFor} names it (never null, so an unknown one is remembered too). */
    private String fgKey() {
        return apps.foreground != null ? apps.foreground : "?";
    }

    private void cancelPark() {
        parked = false;
        parkConfirming = false;
        state.removeCallbacks(parkNow);
        state.removeCallbacks(parkUnconfirmed);
    }

    private final Runnable parkNow = new Runnable() {
        @Override
        public void run() {
            if (parked || !parkWanted()) return;
            if (expanded) {
                // Nothing moves behind an open climate panel; closing it asks again.
                return;
            }
            parked = true;
            // Until the window in front shows the navigation bar it may be one that hides it itself.
            parkConfirming = true;
            if (!applyByd("park") || !parked || bydDefer.waiting()) {
                cancelPark();
                return;
            }
            state.removeCallbacks(parkUnconfirmed);
            state.postDelayed(parkUnconfirmed, PARK_CONFIRM_MS);
            publishAndSend();
        }
    };

    private final Runnable parkUnconfirmed = () -> {
        if (!parked || !parkConfirming) return;
        // lv2-reverseshown: BYD's screen came up meanwhile (the visibility is the view's): the one after it decides
        if (bydDefer.held()) {
            parkConfirming = false;
            return;
        }
        // With the policy gone the navigation bar stayed hidden: the app in front hides it itself. It keeps the hidden
        // geometry, where its content ends at our bar, until it leaves the front.
        navHiddenFor = fgKey();
        log.info("Bar: " + navHiddenFor + " hides the navigation bar itself; BYD's bar stays hidden for it");
        cancelPark();
        applyByd("the app in front hides the navigation bar");
        publishAndSend();
    };

    /** The visibility while parked: confirms a park, or sees the app in front hide the navigation bar itself. */
    private void onParkedVisibility(int visibility) {
        boolean navHidden = (visibility & View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) != 0;
        if (!navHidden) {
            if (parkConfirming) {
                parkConfirming = false;
                state.removeCallbacks(parkUnconfirmed);
                log.info("Bar: BYD's bar parked under ours (" + apps.foreground + " shows the navigation bar)");
            }
            return;
        }
        // While confirming, a visibility with the flag may still be the policy's: the timeout decides.
        if (parkConfirming) return;
        // Going fullscreen: auto-hide takes the bar away (and BYD's bar with the policy) in a moment anyway.
        if (spec.autoHide == BarContract.AUTOHIDE_FULLSCREEN && apps.fullscreen && !apps.foregroundHome
                && !isLauncher(apps.foreground)) {
            return;
        }
        navHiddenFor = fgKey();
        log.info("Bar: " + navHiddenFor + " hid the navigation bar itself; BYD's bar goes back to hidden for it");
        cancelPark();
        applyByd("the app in front hid the navigation bar");
        publishAndSend();
    }

    private void onRevealed(boolean show) {
        if (phase != BarContract.PHASE_UP || !autoHidden || (!show && expanded) || (show && nativeHold.held())) {
            // (The bar stays out under an open climate panel, and away over BYD's own screen.)
            publishAndSend();
            return;
        }
        revealed = show;
        slidingOut = false;
        layoutBar();
        publishAndSend();
        updateCover(); // lv2-reverse
    }

    // ── Expanded surface ─────────────────────────────────────────────────────────────────────────────────────────

    private void onExpanded(boolean open) {
        // The sheet opens from the bottom bar, or from the top band where it is the only one up (the bottom bar off,
        // or Android 11+ where it can't run): its climate, Connections and REC panels open over the app.
        boolean host = phase == BarContract.PHASE_UP || (barTop != null && barTop.showsBand());
        boolean held = nativeHold.held();
        boolean reverse = reverseFresh || (nativeHold.reasons() & BarNativeScreens.REVERSE) != 0;
        if (open && (!host || !BarNativeScreens.sheetAllowed(held, nativeMode, reverse))) {
            // (dock-native: nothing opens over BYD's own screen in R or with our bar away: the panel would cover the
            // camera view. lv2-reverseshown: out of R, from our bar shown over it, that is the driver's choice.)
            if (held) {
                log.info("Bar: climate panel refused over BYD's screen (" + (reverse ? "in R"
                        : "our bar " + BarNativeScreens.modeName(nativeMode)) + ")");
            }
            expanded = false;
            publishAndSend();
            return;
        }
        if (open == expanded) return;
        expanded = open;
        if (open) {
            if (autoHidden && !revealed) {
                revealed = true;
                layoutBar();
            }
            Rect full = new Rect(0, 0, dispW, dispH);
            int sysUi = apps.fullscreen ? View.SYSTEM_UI_FLAG_FULLSCREEN : 0;
            Point origin = originNow(); // lv2-portrait2
            sheetFrame.opened(dispW, dispH, origin.x, origin.y); // portrait: what a turn is measured against
            ui.post(() -> {
                try {
                    windows.setSystemUi(BarContract.SURFACE_SHEET, sysUi);
                    windows.show(BarContract.SURFACE_SHEET, full, origin.x, origin.y);
                } catch (Throwable t) {
                    log.warn("Bar sheet refused: " + BarSystem.describe(t));
                    state.post(() -> {
                        expanded = false;
                        publishAndSend();
                    });
                }
            });
        } else {
            sheetFrame.closed();
            ui.post(() -> windows.hide(BarContract.SURFACE_SHEET));
        }
        updateAutoHide();
        if (!open) updatePark();
        publishAndSend();
    }

    /**
     * portrait: the open sheet follows the screen ({@link BarSheetFrame}): shown again over the whole display as it
     * stands, from {@code origin} (where the bar's windows are placed from now), so its surface turns with the screen
     * and the launcher hears the new size at once, as it does the band's. Nothing to do while closed or unchanged.
     */
    private void layoutSheet(@NonNull Point origin) {
        if (!expanded || !sheetFrame.follow(dispW, dispH, origin.x, origin.y)) return;
        Rect full = new Rect(0, 0, dispW, dispH);
        log.info("Bar: the open sheet follows the screen (" + dispW + "x" + dispH + ")");
        ui.post(() -> {
            try {
                // (closed meanwhile: it stays hidden)
                if (windows.isShown(BarContract.SURFACE_SHEET)) {
                    windows.show(BarContract.SURFACE_SHEET, full, origin.x, origin.y);
                }
            } catch (Throwable t) {
                log.warn("Bar sheet relayout failed: " + BarSystem.describe(t));
            }
        });
    }

    // ── Renewing a surface ───────────────────────────────────────────────────────────────────────────────────────

    /** At most one renewal per surface in this long, so a confused renderer can't keep recreating our surfaces. */
    private static final long RENEW_MIN_MS = 5_000L;
    private final long[] renewedAt = new long[3];

    /**
     * The renderer can't draw into surface id of generation any more (its renderer dropped the surface and taking it
     * again failed): the window gets a new surface, and the launcher hears the old one go and the new one come. BYD's
     * bar, the band and the phase stay as they are.
     */
    private void onRenewSurface(int id, int generation) {
        if (id == BarContract.SURFACE_TOP) {
            if (barTop == null || !barTop.windowShown()) return;
        } else {
            if (id != BarContract.SURFACE_BAR && id != BarContract.SURFACE_SHEET) return;
            if (phase != BarContract.PHASE_UP && phase != BarContract.PHASE_STARTING) return;
            if (id == BarContract.SURFACE_SHEET && !expanded) return;
        }
        long now = SystemClock.uptimeMillis();
        if (renewedAt[id] != 0 && now - renewedAt[id] < RENEW_MIN_MS) return;
        renewedAt[id] = now;
        log.warn("Bar: the launcher can't draw into surface " + id + " #" + generation + "; giving it a new one");
        ui.post(() -> {
            try {
                if (!windows.renew(id, generation)) {
                    log.info("Bar: surface " + id + " #" + generation + " is no longer the current one");
                }
            } catch (Throwable t) {
                log.warn("Bar: surface renewal failed: " + BarSystem.describe(t));
            }
        });
    }

    // ── Tasks, display, packages ─────────────────────────────────────────────────────────────────────────────────

    /** Scratch for {@link #onTasksEarly}: what the first notice of a burst reads. State thread. */
    private final BarApps earlyApps = new BarApps();

    /**
     * A burst of task notices has begun: the top band hears a new app in front at once, so it shows (or stays aside)
     * as the app comes; everything else waits for the burst's end ({@link #onTasksChanged}). State thread.
     */
    private void onTasksEarly() {
        if (barTop == null || (renderer == null && !topCover) || !(barTop.wantsLauncher() || topCover)) return;
        tasks.read(context, earlyApps);
        String front = earlyApps.foreground;
        if (Objects.equals(front, barTop.front())) return;
        if (com.overdrive.app.BuildConfig.DEBUG) log.info("Bar tasks: " + front + " in front (a burst's first notice)");
        barTop.onForeground(front, isLauncher(front), topVisFull);
    }

    private void onTasksChanged() {
        if (renderer == null && !topCover) return;
        readTasks();
        topForeground();
        // The app that hid the navigation bar itself has left the front: the next one gets parked again.
        if (navHiddenFor != null && !navHiddenFor.equals(fgKey())) navHiddenFor = null;
        sendApps();
        evaluateNativeHold("front");
        updateAutoHide();
        if (phase == BarContract.PHASE_UP) {
            heal(false);
            // A new app in front may have its own bottom margin (the setting is read again too: it is edited in the
            // main app, which was in front a moment ago).
            refreshMargins();
            followFront();
            updatePark();
        }
    }

    /**
     * The band and the margin follow the app in front. lv2-reverseshown: not while BYD's screen holds the bar (nothing
     * is written then, and the band window keeps the band over BYD's bar): followed once it ends ({@link #afterHold}).
     */
    private void followFront() {
        if (bydDefer.held()) return;
        // (lv2-reverse: not while the cover keeps the band BYD's bar is laid out for: nothing is written then)
        if (windowBand > 0 && bandFor(apps.foreground) != windowBand && !(coverOn && autoHidden)) {
            if (!parked || autoHidden || marginFor(apps.foreground) != appliedMargin
                    || !byd.parkable(bandFor(apps.foreground))) {
                // carplay: our bar's own height follows the app in front (BYD's bar's over a projection app). BYD's bar
                // goes back to hidden for the change, so it never shows above ours while both move, and is parked
                // again once ours is steady.
                cancelPark();
                applyByd("band for " + apps.foreground);
            }
            // slimband: else the same is kept and BYD's bar lies parked where it was, under both bands: only ours
            // changes height, nothing is written to display 0 and no app lays out again.
            layoutBar();
            publishAndSend();
        } else if (!autoHidden && marginFor(apps.foreground) != appliedMargin) {
            applyByd("margin for " + apps.foreground);
            publishAndSend();
        }
    }

    /** Re-reads the foreground and running apps, keeping the visibility's fullscreen flag (and the window's, for the same app). */
    private void readTasks() {
        String before = apps.foreground;
        tasks.read(context, apps);
        if (!Objects.equals(before, apps.foreground)) {
            foregroundAt = SystemClock.uptimeMillis();
            // A window's flag is read afresh for each app that comes to the front: one that was fullscreen when it
            // left may not be when it comes back.
            windowFullFor = null;
            windowCheckRound = 0;
            scheduleWindowCheck(WINDOW_CHECKS_MS[0]);
            // dock-native: so is the top window's owner; with no task to go by, the window manager's is read instead.
            topWindowPkg = null;
            if (apps.foreground == null) {
                state.removeCallbacks(nativeWindowCheck);
                state.postDelayed(nativeWindowCheck, NATIVE_WINDOW_FIRST_MS);
            }
        }
        apps.fullscreen = fullscreenNow();
    }

    private void onSystemUi(int visibility) {
        sysUiVisibility = visibility;
        // While the climate panel is open it has the focus, so the visibility is its own, not the app's.
        if (expanded) return;
        cover.visibility(visibility, SystemClock.uptimeMillis()); // lv2-reverse
        // The visibility is the focused window's: read who is in front now, so the flag is pinned to that app even
        // when this arrives before the coalesced task notice.
        if (renderer != null) readTasks();
        fullscreenFor = apps.foreground;
        sysUiFull = (visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) != 0;
        boolean full = fullscreenNow();
        if (full != apps.fullscreen) log.info("Bar: " + apps.foreground + (full ? " went fullscreen" : " left fullscreen"));
        apps.fullscreen = full;
        // An app's window flag shows in no visibility: read the policy once the change has settled.
        if (!sysUiFull) scheduleWindowCheck(WINDOW_CHECK_AFTER_VISIBILITY_MS);
        if (navHiddenFor != null && !navHiddenFor.equals(fgKey())) navHiddenFor = null;
        sendApps();
        evaluateNativeHold("visibility");
        if (nativeHold.held() && !nativeVisibilityLogged && BarNativeScreens.listed(apps.foreground)) {
            // The system UI flags with BYD's screen in front (its layout flags with the policy's), for the next car log.
            nativeVisibilityLogged = true;
            log.info("Bar: system UI 0x" + Integer.toHexString(visibility) + " with " + apps.foreground + " in front");
        }
        updateAutoHide();
        // Only while parked does the flag say what the app wants: otherwise the policy sets it for every window.
        // (lv2-reverseshown: not while BYD's screen holds the bar: BYD's bar stays as it is; afterHold looks again.)
        if (parked && !autoHidden && !bydDefer.held()) onParkedVisibility(visibility);
        else updatePark();
        updateCover(); // lv2-reverse: the app in front shows or hides the navigation bar
    }

    /** The app in front, for the top band: our home draws its own strip. */
    private void topForeground() {
        if (barTop != null) barTop.onForeground(apps.foreground, isLauncher(apps.foreground), topVisFull);
    }

    /** The band's visibility (its own window on Android 10, the sensor on 11+): the status bar hidden or shown. */
    private void onTopVisibility(boolean full) {
        topVisFull = full;
        // The visibility is the focused window's: who is in front now, so it is pinned to that app.
        if (renderer != null || topCover) readTasks();
        topForeground();
    }

    private void sendApps() {
        IBarCallback r = renderer;
        if (r == null) return;
        if (sentApps != null && sentApps.sameAs(apps)) return;
        BarApps copy = new BarApps();
        copy.foreground = apps.foreground;
        copy.foregroundHome = apps.foregroundHome;
        copy.fullscreen = apps.fullscreen;
        copy.running = apps.running;
        sentApps = copy;
        try {
            r.onApps(copy);
        } catch (RemoteException | RuntimeException ignored) {
            // Its death notice follows.
        }
    }

    private boolean isLauncher(@Nullable String pkg) {
        return BarContract.LAUNCHER_PACKAGE.equals(pkg);
    }

    private final Runnable verify = new Runnable() {
        @Override
        public void run() {
            if (phase != BarContract.PHASE_UP) return;
            // No package broadcasts reach the daemon, so look: OverDrive removed (the daemon outlives its APK) or the
            // launcher disabled without a death notice.
            if (!installed(com.overdrive.rails.RailsContract.CORE_PACKAGE)) {
                log.warn("Bar: OverDrive was removed; restoring BYD's bar for good");
                bringDown("OverDrive removed");
                spec.enabled = false;
                journal.saveSpec(spec);
                if (barTop != null) barTop.setSpec(false);
                link.release();
                setPhase(BarContract.PHASE_OFF, "OverDrive removed");
                publishAndSend();
                return;
            }
            if (!installed(BarContract.LAUNCHER_PACKAGE) || !launcherEnabled()) {
                bringDown("launcher removed or disabled");
                setPhase(BarContract.PHASE_WAITING, "launcher removed or disabled");
                publishAndSend();
                return;
            }
            heal(true);
            if (refreshMargins() && !autoHidden && marginFor(apps.foreground) != appliedMargin) {
                applyByd("margins changed");
                updatePark();
                publishAndSend();
            }
            state.postDelayed(this, VERIFY_MS);
        }
    };

    private boolean installed(String pkg) {
        try {
            context.getPackageManager().getApplicationInfo(pkg, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException gone) {
            return false;
        } catch (Throwable unknown) {
            return true;
        }
    }

    /**
     * Puts the band back if something else undid it (BYD software rewriting policy_control, an app resetting the
     * overscan). At most once every 2 s, so it never fights.
     */
    private void heal(boolean periodic) {
        if (systemDied) return;
        long now = SystemClock.uptimeMillis();
        if (!journal.held || now - lastHealAt < 2_000L) return;
        try {
            String policy = BarSystem.globalGet(BarSystem.POLICY_CONTROL);
            Rect o = new Rect();
            BarSystem.overscanOf(display, o);
            // (Parked, what we applied is the original, which may be unset.)
            boolean policyOk = !journal.policyTouched || Objects.equals(policy, journal.policyApplied);
            boolean overscanOk = !journal.overscanTouched || o.equals(journal.overscanApplied);
            if (policyOk && overscanOk) return;
            lastHealAt = now;
            // (While BYD's camera view holds the bar away, the band goes back with the rest once it has closed.)
            if (bydWaits(BarBydDefer.APPLY, "settings changed by someone else")) return;
            log.warn("Bar: BYD's bar settings changed by someone else (policy_control \"" + policy + "\", overscan "
                    + o.toShortString() + "); putting the band back" + (periodic ? " (periodic check)" : ""));
            applyBydNow();
            publishAndSend();
        } catch (Throwable ignored) {
            // The next check tries again.
        }
    }

    private void watchPackages() {
        packages = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                String action = intent.getAction();
                if (Intent.ACTION_SHUTDOWN.equals(action)) {
                    // Power off: put BYD's bar back for the next boot, before the system goes down.
                    state.post(() -> {
                        if (journal.held) byd.restore("shutdown", display);
                    });
                    return;
                }
                String pkg = intent.getData() != null ? intent.getData().getSchemeSpecificPart() : null;
                state.post(() -> {
                    if (tasks != null) tasks.homeChanged();
                    if (BarContract.LAUNCHER_PACKAGE.equals(pkg)) {
                        log.info("Bar: launcher package " + action);
                        launcherPackageChanged(Intent.ACTION_PACKAGE_REMOVED.equals(action), "launcher " + action);
                    }
                });
            }
        };
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_PACKAGE_ADDED);
            f.addAction(Intent.ACTION_PACKAGE_REMOVED);
            f.addAction(Intent.ACTION_PACKAGE_CHANGED);
            f.addAction(Intent.ACTION_PACKAGE_REPLACED);
            f.addDataScheme("package");
            context.getApplicationContext().registerReceiver(packages, f, null, state);
            IntentFilter s = new IntentFilter(Intent.ACTION_SHUTDOWN);
            context.getApplicationContext().registerReceiver(packages, s, null, state);
        } catch (Throwable t) {
            log.warn("Bar: no package watcher (" + BarSystem.describe(t) + ")");
            packages = null;
        }
    }

    /** The launcher package changed: our bar down when it is gone or off, and the keep-alive tries again. State thread. */
    private void launcherPackageChanged(boolean removed, String why) {
        if (ended || byd == null) return;
        if (tasks != null) tasks.homeChanged();
        if (removed || !launcherEnabled()) {
            if (renderer != null && phase != BarContract.PHASE_OFF) {
                bringDown(why);
            } else if (journal.held) {
                // Still hidden from before core started, waiting for a launcher that is now off: back at once (once
                // BYD's camera view has closed, if it is up).
                state.removeCallbacks(graceExpired);
                restoreByd(why);
                publish();
            }
        }
        if (link != null) link.poke();
    }

    /** Whether the launcher is installed and not turned off. Any thread (one package manager call). */
    private boolean launcherEnabled() {
        try {
            int s = context.getPackageManager().getApplicationEnabledSetting(BarContract.LAUNCHER_PACKAGE);
            return s != android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    && s != android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
        } catch (Throwable t) {
            return false;
        }
    }

    /** lv2-fixcore: after a density change, before BYD's bar is measured again (the policy follows the display). */
    private static final long REDETECT_MS = 400L;

    /** lv2-optin: BYD's bar has been measured (a window dump, so only once a launcher wants our bar). */
    private boolean bydDetected;

    /** lv2-optin: measures BYD's bar the first time it is needed. State thread. */
    private void detectByd() {
        if (bydDetected || byd == null || display == null || platform != BarContract.PLATFORM_OK) return;
        bydDetected = true;
        byd.detect(display);
    }

    /** lv2-fixcore: BYD's bar measured again; the band re-applied when its height changed. */
    private final Runnable redetectByd = () -> {
        if (byd == null || platform != BarContract.PLATFORM_OK || !bydDetected) return;
        int before = byd.heightPx;
        byd.detect(display);
        if (byd.heightPx == before) return;
        log.info("Bar: " + dpi + " dpi; BYD's bar " + before + " -> " + byd.heightPx + " px");
        if (phase == BarContract.PHASE_UP && journal.held) {
            // Parked if it still fits under the band (else hidden), and parked again once it fits again.
            applyByd("BYD's bar height changed"); // lv2-portrait2: after a density change or a turn
            updatePark();
            publishAndSend();
        }
    };

    private void watchDisplay(@Nullable DisplayManager dm) {
        if (dm == null) return;
        displayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {}

            @Override
            public void onDisplayRemoved(int displayId) {}

            @Override
            public void onDisplayChanged(int displayId) {
                if (displayId != Display.DEFAULT_DISPLAY) return;
                int w = dispW;
                int h = dispH;
                int d = dpi;
                int r = rotation;
                readDisplay();
                boolean turned = r != rotation;
                if (barTop != null) {
                    barTop.onScreen(screenOn());
                    // The status bar's frame follows a turn or a new size: the band moves to it.
                    if (w != dispW || h != dispH || turned || d != dpi) barTop.onDisplayChanged();
                }
                if ((w != dispW || h != dispH || turned) && phase == BarContract.PHASE_UP) {
                    log.info("Bar: display now " + dispW + "x" + dispH + (turned ? ", turned to " + rotation * 90 + "°"
                            : ""));
                    // lv2-portrait2: the band's overscan goes to the edge that is the screen's bottom now (Android
                    // turned it to a side with the screen), then the windows are laid out from it
                    if (turned) applyByd("screen turned");
                    // lv2-cambar: with BYD's screen up that write waits: the reads of BYD's bar and the view were of
                    // the screen as it stood, and what our bar does at the bottom now follows what is there
                    boolean inHold = turned && nativeHold.held();
                    if (inHold) forgetEdge();
                    layoutBar();
                    if (inHold) turnedInHold();
                } else if (turned && phase == BarContract.PHASE_STARTING) {
                    // lv2-portrait2: turned while the bar comes up: its window follows now; the band goes on with its
                    // first frame, on the screen's bottom as it stands then
                    layoutBar();
                }
                // portrait: an open sheet turns with the screen whatever hosts it (the top band alone, without the
                // bottom bar, opens it too); done already where layoutBar ran
                if ((w != dispW || h != dispH || turned) && expanded) layoutSheet(originNow());
                // lv2-portrait2: BYD's bar may be another height upright, and a parked one sits on the band less it
                if (turned && platform == BarContract.PLATFORM_OK) {
                    state.removeCallbacks(redetectByd);
                    state.postDelayed(redetectByd, REDETECT_MS);
                }
                // lv2-fixcore: BYD's bar is as tall as the density makes it (72 px at 240 dpi, 96 at 320), and a parked
                // one sits on an overscan of the band less that height: measured again once the window manager has
                // the new density, or it would stick out above our band.
                if (d != 0 && d != dpi && platform == BarContract.PLATFORM_OK) {
                    state.removeCallbacks(redetectByd);
                    state.postDelayed(redetectByd, REDETECT_MS);
                    state.postDelayed(redetectByd, REDETECT_MS * 4);
                }
                if (phase == BarContract.PHASE_UP) heal(false);
            }
        };
        try {
            dm.registerDisplayListener(displayListener, state);
        } catch (Throwable t) {
            displayListener = null;
        }
    }

    /**
     * A system server restart (a soft reboot) leaves core alive with every system binder dead, and BYD's bar hidden by
     * settings that outlive it. The switch is a separate process: it writes the originals back to the new system server
     * as soon as it answers. Our bar stays down until core restarts (its window session died too).
     */
    private void watchSystem() {
        IBinder b = BarSystem.serviceBinder("window");
        if (b == null) return;
        IBinder.DeathRecipient d = () -> state.post(this::onSystemDied);
        try {
            b.linkToDeath(d, 0);
            systemBinder = b;
            systemDeath = d;
        } catch (RemoteException dead) {
            state.post(this::onSystemDied);
        }
    }

    private void onSystemDied() {
        if (systemDied || ended) return;
        systemDied = true;
        systemBinder = null;
        systemDeath = null;
        boolean fired = deadman.fire();
        log.warn("Bar host: Android's system server restarted; " + (fired
                ? "the switch hands BYD's bar back as soon as the new one answers"
                : "no switch was armed") + "; our bar returns when core restarts");
        state.removeCallbacksAndMessages(null);
        clearRenderer();
        if (link != null) link.quit();
        parked = false;
        parkConfirming = false;
        autoHidden = false;
        revealed = false;
        expanded = false;
        coverOnly = false; // (its window went with the window manager)
        coverOnlyWhy = null;
        nativeMode = BarNativeScreens.MODE_NONE;
        reason = "Android restarted";
        setPhase(BarContract.PHASE_FAILED, "Android restarted");
        publish();
    }

    private void unwatch() {
        try {
            if (packages != null) context.getApplicationContext().unregisterReceiver(packages);
        } catch (Throwable ignored) {
            // Gone with the process.
        }
        try {
            DisplayManager dm = context.getSystemService(DisplayManager.class);
            if (dm != null && displayListener != null) dm.unregisterDisplayListener(displayListener);
        } catch (Throwable ignored) {
            // Gone with the process.
        }
    }

    // ── Repair ───────────────────────────────────────────────────────────────────────────────────────────────────

    private BarRepair repairNow(int flags) {
        if (platform == BarContract.PLATFORM_UNSUPPORTED) {
            return BarRepair.of(BarContract.REPAIR_UNSUPPORTED, 0, 0, "not on this head unit");
        }
        if (bydDefer.held()) {
            // A repair rewrites display 0 several times: never under BYD's camera view.
            log.info("Bar: repair refused while " + (holdPkg != null ? holdPkg + " is up" : "the car is in R"));
            return BarRepair.of(BarContract.REPAIR_FAILED, 0, 0, "BYD's camera view is up; repair once it has closed");
        }
        boolean wasUp = phase == BarContract.PHASE_UP;
        // Our own band is legitimate: take it down quietly, look for what others left, then put ours back.
        if (wasUp && journal.held) byd.restore("repair", display);
        BarRepair r = byd.repair(flags | BarContract.REPAIR_FACTORY, display);
        byd.detect(display);
        if (wasUp) {
            r.found |= BarContract.ITEM_OUR_BAR;
            r.fixed |= BarContract.ITEM_OUR_BAR;
            captureOriginalOverscan();
            layoutBar();
            // Hidden first (whatever is in front now gets looked at again), parked once steady.
            cancelPark();
            navHiddenFor = null;
            applyByd("repair");
            updatePark();
        }
        publishAndSend();
        return r;
    }

    // ── Publishing ───────────────────────────────────────────────────────────────────────────────────────────────

    private void setPhase(int p, String why) {
        if (phase == p) return;
        log.info("Bar phase " + BarContract.phaseName(phase) + " -> " + BarContract.phaseName(p) + " (" + why + ")");
        phase = p;
        phaseSince = SystemClock.elapsedRealtime();
        if (p == BarContract.PHASE_UP) reason = null;
    }

    private void publish() {
        // the Vehicle screen's seat-memory signal (its probe reads the car once; outside the lock)
        int seatMemory = SeatMemorySupport.capability();
        synchronized (publishedLock) {
            BarState s = published;
            s.phase = phase;
            s.platform = platform;
            s.bydBar = byd != null ? byd.kind : BarContract.BYD_UNKNOWN;
            s.bydState = byd != null ? byd.state : BarContract.BYD_SHOWN;
            s.bydOwner = byd != null ? byd.owner : null;
            s.bydHeightPx = byd != null ? byd.heightPx : 0;
            // lv2-reverse: stepped aside for BYD's screen, the band in force is still reserved (its writes wait)
            s.bandPx = phase == BarContract.PHASE_UP || phase == BarContract.PHASE_STARTING
                    ? (autoHidden ? BarNativeScreens.bandWhileAway(bydDefer.held(),
                    BarBand.told(slimBand(), byd != null ? byd.bandInForce : 0, spec.bandPx)) : spec.bandPx) : 0;
            s.autoHidden = autoHidden;
            s.revealed = revealed;
            s.expanded = expanded;
            s.journalHeld = journal.held;
            s.displayWidth = dispW;
            s.displayHeight = dispH;
            s.densityDpi = dpi;
            s.reason = reason;
            s.sinceMs = phaseSince;
            s.screenOff = screenOff != null ? screenOff.capability() : BarContract.SCREEN_OFF_NONE;
            s.screenRotate = RotateSupport.get().unsupported() ? BarContract.SCREEN_ROTATE_NONE
                    : BarContract.SCREEN_ROTATE_TOGGLE;
            s.seatMemory = seatMemory;
            s.heldTaps = heldTaps; // lv2-reverseshown
            s.nativeMode = nativeMode;
            s.fitPx = 0; // lv2-reverseband: our bar fills its band over BYD's screen too (viewBand)
            if (barTop != null) barTop.fill(s);
        }
    }

    // lv2-rotate: the launcher hears at once when core finds the screen doesn't turn, and again when it forgets that.
    private final Runnable rotateChanged = () -> {
        Handler s = state;
        if (s != null && !ended) s.post(this::rotateRepublish);
    };

    private void rotateRepublish() {
        if (ended) return;
        publishAndSend();
        state.removeCallbacks(rotateForget);
        long ms = RotateSupport.get().msUntilForgotten();
        if (ms > 0L) state.postDelayed(rotateForget, ms + 1_000L);
    }

    private final Runnable rotateForget = this::rotateRepublish;

    private void publishAndSend() {
        publish();
        IBarCallback r = renderer;
        if (r == null) return;
        BarState copy;
        synchronized (publishedLock) {
            copy = published.copy();
        }
        try {
            r.onState(copy);
        } catch (RemoteException | RuntimeException ignored) {
            // Its death notice follows.
        }
    }

    // ── Window thread: surfaces and input, straight to the renderer ──────────────────────────────────────────────

    private final BarWindows.Sink sink = new BarWindows.Sink() {
        @Override
        public void surface(int id, int generation, @NonNull Surface surface, int width, int height) {
            if (id == BarContract.SURFACE_TOP) topGeneration = generation;
            IBarCallback r = inputTarget;
            if (r == null) return;
            try {
                r.onSurface(id, generation, surface, width, height, dpi);
            } catch (RemoteException | RuntimeException ignored) {
                // Its death notice follows.
            }
        }

        @Override
        public void surfaceGone(int id, int generation) {
            IBarCallback r = inputTarget;
            if (r == null) return;
            try {
                r.onSurfaceGone(id, generation);
            } catch (RemoteException | RuntimeException ignored) {
                // Gone.
            }
        }

        @Override
        public void touch(int id, @NonNull MotionEvent event) {
            if (id == BarContract.SURFACE_TOP) {
                // The band reads the pull-down at once when a touch goes down or the system takes one; a replay of the
                // swipe waits for the gesture's end.
                int a = event.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    state.post(() -> {
                        if (barTop != null) barTop.onTouch(a);
                    });
                }
            }
            IBarCallback r = inputTarget;
            if (r == null) return;
            try {
                r.onTouch(id, event);
            } catch (RemoteException | RuntimeException ignored) {
                // Gone.
            }
        }

        @Override
        public void key(int id, @NonNull KeyEvent event) {
            IBarCallback r = inputTarget;
            if (r == null) return;
            try {
                r.onKey(id, event);
            } catch (RemoteException | RuntimeException ignored) {
                // Gone.
            }
        }

        @Override
        public void systemUi(int visibility) {
            state.post(() -> onSystemUi(visibility));
        }

        @Override
        public void topSystemUi(int visibility) {
            boolean full = (visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) != 0;
            state.post(() -> onTopVisibility(full));
        }

        @Override
        public void trusted(int id, boolean ok) {
            if (id != BarContract.SURFACE_TOP) return;
            if (!ok) log.warn("Bar top: the band's surface was not made a trusted overlay");
            state.post(() -> {
                if (barTop != null) barTop.onTrusted(ok);
            });
        }

        @Override
        public void held(int id) {
            state.post(() -> onTapHeld(id)); // lv2-reverseshown
        }

        @Override
        public void layer(int id, int generation, int epoch, int mode) {
            IBarCallback r = inputTarget;
            if (r == null) return;
            try {
                r.onLayer(id, generation, epoch, mode, 0); // fewer-layers: unasked
            } catch (RemoteException | RuntimeException ignored) {
                // Gone.
            }
        }
    };

    // ── The top band's Android ───────────────────────────────────────────────────────────────────────────────────

    /** A dump this long at most: the window manager's full window list is 20 to 40 KB, the input dump about 60. */
    private static final int TOP_DUMP_MAX = 512 * 1024;

    private final BarTop.Platform topPlatform = new BarTop.Platform() {
        @Override
        public long now() {
            return SystemClock.uptimeMillis();
        }

        @Override
        public void post(@NonNull Runnable r, long delayMs) {
            state.postDelayed(r, delayMs);
        }

        @Override
        public void cancel(@NonNull Runnable r) {
            state.removeCallbacks(r);
        }

        @Override
        public int sdk() {
            return Build.VERSION.SDK_INT;
        }

        @Override
        public int displayHeight() {
            return dispH;
        }

        @Override
        public int statusStripPx() {
            readStrips(); // projbands
            return Math.max(0, statusStripPx);
        }

        @Override
        public void show(@NonNull Rect frame, boolean touchable, boolean cover) {
            Rect f = new Rect(frame);
            Point origin = originNow(); // lv2-portrait2: placed from the display less its overscan, as the bar is
            ui.post(() -> {
                try {
                    if (windows == null) return;
                    windows.setCoverColor(BarContract.SURFACE_TOP, TOP_COVER_COLOR);
                    windows.setCover(BarContract.SURFACE_TOP, cover, false);
                    windows.show(BarContract.SURFACE_TOP, f, origin.x, origin.y, touchable);
                } catch (Throwable t) {
                    String why = BarSystem.describe(t);
                    state.post(() -> {
                        if (barTop != null) barTop.onWindowFailed(why);
                    });
                }
            });
        }

        @Override
        public void remove() {
            ui.post(() -> {
                if (windows != null) windows.remove(BarContract.SURFACE_TOP);
            });
        }

        @Override
        public void sensor(boolean on) {
            ui.post(() -> {
                if (!on) {
                    if (topSensor != null) topSensor.remove();
                    return;
                }
                try {
                    if (topSensor == null) {
                        topSensor = new TopSensor(context, full -> state.post(() -> onTopVisibility(full)));
                    }
                    topSensor.add();
                } catch (Throwable t) {
                    String why = BarSystem.describe(t);
                    state.post(() -> {
                        if (barTop != null) barTop.onSensorFailed(why);
                    });
                }
            });
        }

        @Nullable
        @Override
        public String windows(@Nullable String name) {
            return BarSystem.dump("window", new String[] {name != null ? name : "windows"}, TOP_DUMP_MAX,
                    WINDOW_READ_TIMEOUT_MS);
        }

        @Nullable
        @Override
        public String displays() {
            return BarSystem.dump("window", new String[] {"displays"}, TOP_DUMP_MAX, WINDOW_READ_TIMEOUT_MS);
        }

        @Nullable
        @Override
        public String input() {
            return BarSystem.dump("input", new String[0], 2 * TOP_DUMP_MAX, 2 * WINDOW_READ_TIMEOUT_MS);
        }

        @Override
        public boolean installed(@NonNull String packagePrefix) {
            try {
                for (android.content.pm.PackageInfo i : context.getPackageManager().getInstalledPackages(0)) {
                    if (i.packageName != null && i.packageName.startsWith(packagePrefix)) return true;
                }
            } catch (Throwable unreadable) {
                // Unknown: not watched (as before the band).
            }
            return false;
        }

        @NonNull
        @Override
        public PullDown pullDown(@NonNull PullDown.Reader reader) {
            return new PullDown(BarSystem::expandStatusBar, BarSystem::injectMotion, reader, state);
        }

        @Override
        public void changed() {
            boolean wants = barTop != null && barTop.wantsLauncher();
            if (wants != topLinkWanted) {
                topLinkWanted = wants;
                updateLink();
            }
            // A sheet the band hosted, the band gone (off, failed, its frame lost) and no bottom bar up: it closes.
            if (expanded && phase != BarContract.PHASE_UP && barTop != null && !barTop.hostsSheet()) {
                closeSheet("the top band went");
            }
            publishAndSend();
        }

        @Override
        public void log(@NonNull String line) {
            log.info(line);
        }

        @Override
        public void launcherFeeds() {
            // (A moment after: the launcher hears the band's state on its own main thread first.)
            int user = rendererUid / 100_000;
            state.postDelayed(() -> {
                if (ended || renderer == null) return;
                work.execute(() -> askStatusAgain(user));
            }, STATUS_AGAIN_DELAY_MS);
        }
    };

    /** After the launcher draws the band afresh, when core asks the main app for its chips. */
    private static final long STATUS_AGAIN_DELAY_MS = 300L;

    /**
     * The main app sends its status chips only as they change, so a launcher that (re)started has none until they do:
     * core asks it to send them again (its rails provider, which only the shell may call). Work thread.
     */
    private void askStatusAgain(int user) {
        try {
            android.os.Bundle reply = com.overdrive.app.rails.host.RailsHost.callApp(
                    com.overdrive.app.rails.broker.RailsRegistrationProvider.METHOD_STATUS_AGAIN, new android.os.Bundle(),
                    user);
            log.info("Bar top: asked the main app for its status chips again" + (reply == null ? " (not taken)" : ""));
        } catch (Throwable t) {
            log.info("Bar top: couldn't ask the main app for its status chips: " + BarSystem.describe(t));
        }
    }

    // ── The binder ───────────────────────────────────────────────────────────────────────────────────────────────

    /** The top band's downward swipe from x (display px): opens BYD's pull-down. State thread. */
    private void onOpenPullDown(int x) {
        if (barTop != null) barTop.openPullDown(x);
    }

    /** Display 0's screen is on (any state that shows a picture). */
    private boolean screenOn() {
        int st;
        try {
            st = display != null ? display.getState() : Display.STATE_ON;
        } catch (Throwable unreadable) {
            st = Display.STATE_ON;
        }
        return st == Display.STATE_ON || st == Display.STATE_VR || st == Display.STATE_ON_SUSPEND;
    }

    /** Debug builds: debug.od.top.cover, polled while core runs (one property read every two seconds). */
    private final Runnable topCoverPoll = new Runnable() {
        @Override
        public void run() {
            if (ended || barTop == null) return;
            boolean on = "1".equals(BarSystem.prop("debug.od.top.cover"));
            if (on && renderer == null && tasks != null) tasks.start();
            if (on != topCover) {
                topCover = on;
                log.info("Bar top: debug cover " + (on ? "on" : "off") + " (debug.od.top.cover)");
                barTop.setDebugCover(on);
                if (on) {
                    onTasksChanged();
                } else if (renderer == null && tasks != null) {
                    tasks.stop();
                }
            }
            state.postDelayed(this, TOP_COVER_POLL_MS);
        }
    };

    private final class BarStub extends IRailsBar.Stub {
        @Override
        public int version() {
            if (!RailsExtensions.callerAllowed("bar.version")) return 0;
            return BarContract.VERSION;
        }

        @Override
        public int attach(IBarCallback callback, BarSpec s) {
            if (!RailsExtensions.callerAllowed("bar.attach")) return BarContract.STATUS_REFUSED;
            if (callback == null || s == null) return BarContract.STATUS_INVALID;
            if (ended) return BarContract.STATUS_UNAVAILABLE;
            int uid = Binder.getCallingUid();
            BarSpec copy = s.copy();
            state.post(() -> onAttach(callback, copy, uid));
            return platform == BarContract.PLATFORM_UNSUPPORTED && s.enabled ? BarContract.STATUS_UNSUPPORTED
                    : BarContract.STATUS_OK;
        }

        @Override
        public void detach(IBarCallback callback) {
            if (!RailsExtensions.callerAllowed("bar.detach") || callback == null) return;
            IBinder b = callback.asBinder();
            state.post(() -> onDetach(b));
        }

        @Override
        public void setSpec(IBarCallback callback, BarSpec s) {
            if (!RailsExtensions.callerAllowed("bar.setSpec") || callback == null || s == null) return;
            IBinder b = callback.asBinder();
            BarSpec copy = s.copy();
            state.post(() -> {
                if (rendererBinder == b) {
                    applySpec(copy);
                    publishAndSend();
                }
            });
        }

        @Override
        public void setExpanded(IBarCallback callback, boolean open) {
            if (!RailsExtensions.callerAllowed("bar.setExpanded") || callback == null) return;
            IBinder b = callback.asBinder();
            state.post(() -> {
                if (rendererBinder == b) onExpanded(open);
            });
        }

        @Override
        public void setRevealed(IBarCallback callback, boolean show) {
            if (!RailsExtensions.callerAllowed("bar.setRevealed") || callback == null) return;
            IBinder b = callback.asBinder();
            state.post(() -> {
                if (rendererBinder == b) onRevealed(show);
            });
        }

        @Override
        public void drawn(IBarCallback callback, int surface, int generation) {
            if (!RailsExtensions.callerAllowed("bar.drawn") || callback == null) return;
            IBinder b = callback.asBinder();
            state.post(() -> {
                if (rendererBinder == b) onDrawn(surface, generation);
            });
        }

        @Override
        public void pong(IBarCallback callback, long token) {
            if (!RailsExtensions.callerAllowed("bar.pong") || callback == null) return;
            IBinder b = callback.asBinder();
            state.post(() -> onPong(b));
        }

        @Override
        public void key(IBarCallback callback, int key) {
            if (!RailsExtensions.callerAllowed("bar.key")) return;
            int code;
            switch (key) {
                case BarContract.KEY_BACK: code = KeyEvent.KEYCODE_BACK; break;
                case BarContract.KEY_HOME:
                    if (homeToLauncher(Binder.getCallingUid())) return;
                    code = KeyEvent.KEYCODE_HOME;
                    break;
                case BarContract.KEY_RECENTS: code = KeyEvent.KEYCODE_APP_SWITCH; break;
                case BarContract.KEY_SCREEN_OFF:
                    // BYD's backlight off, which a touch undoes; never KEYCODE_SLEEP (the head unit asleep, no touch
                    // woke it).
                    state.post(() -> {
                        if (!ended && screenOff != null) screenOff.turnOff();
                    });
                    return;
                default: return;
            }
            // Here, on the binder thread: injection is asynchronous and quick, and any hop would add latency.
            if (!BarSystem.injectKey(code, Display.DEFAULT_DISPLAY)) log.warn("Bar key " + key + " not injected");
        }

        /**
         * #home-key: Home while OverDrive Launcher is wanted as the home but another home has HOME (BYD's launcher takes
         * it back as the car wakes): Android's HOME would land on that home, so the launcher is opened itself and HOME
         * is put back. False when Home should go to Android as always (the launcher is the home, isn't wanted as it, or
         * the car blocks apps while driving).
         */
        private boolean homeToLauncher(int uid) {
            String lost = com.overdrive.app.rails.bundle.LauncherBundle.homeKeyTarget();
            if (lost == null) return false;
            work.execute(() -> {
                boolean opened = startSelf(uid, BarContract.OPEN_HOME);
                if (opened) {
                    log.info("Bar Home: " + lost + " has HOME while OverDrive Launcher is wanted as the home; opened the "
                            + "launcher, HOME is put back");
                } else {
                    log.warn("Bar Home: " + lost + " has HOME; the launcher didn't open, Home sent to Android");
                    BarSystem.injectKey(KeyEvent.KEYCODE_HOME, Display.DEFAULT_DISPLAY);
                }
                com.overdrive.app.rails.bundle.LauncherBundle.onBarHomeWhileLost(lost);
            });
            return true;
        }

        @Override
        public void launch(IBarCallback callback, String packageName, int requestId) {
            if (!RailsExtensions.callerAllowed("bar.launch") || callback == null) return;
            work.execute(() -> {
                int status = startPackage(packageName);
                try {
                    callback.onLaunchResult(requestId, status);
                } catch (RemoteException | RuntimeException ignored) {
                    // Gone.
                }
            });
        }

        @Override
        public void launchSelf(IBarCallback callback, String what, int requestId) {
            if (!RailsExtensions.callerAllowed("bar.launchSelf") || callback == null) return;
            int uid = Binder.getCallingUid();
            String target = what != null && what.length() <= 32 ? what : BarContract.OPEN_HOME;
            work.execute(() -> {
                int status = startSelf(uid, target) ? BarContract.LAUNCH_OK : BarContract.LAUNCH_FAILED;
                try {
                    callback.onLaunchResult(requestId, status);
                } catch (RemoteException | RuntimeException ignored) {
                    // Gone.
                }
            });
        }

        @Override
        public void renewSurface(IBarCallback callback, int surface, int generation) {
            if (!RailsExtensions.callerAllowed("bar.renewSurface") || callback == null) return;
            IBinder b = callback.asBinder();
            state.post(() -> {
                if (rendererBinder == b) onRenewSurface(surface, generation);
            });
        }

        @Override
        public void setLayer(IBarCallback callback, int surface, int generation, int epoch, int mode, long frame,
                int seq) {
            if (!RailsExtensions.callerAllowed("bar.setLayer") || callback == null) return;
            IBinder b = callback.asBinder();
            // fewer-layers: on the window thread, which owns the SurfaceViews; answered from there, so an answer never
            // passes the surface's own news (onSurface, onSurfaceGone)
            ui.post(() -> {
                IBarCallback t = inputTarget;
                if (t == null || t.asBinder() != b || windows == null) {
                    if (com.overdrive.app.BuildConfig.DEBUG) {
                        log.info("Bar layer: ask #" + seq + " for surface " + surface + " dropped: "
                                + (windows == null ? "no windows" : "not from the attached renderer"));
                    }
                    return;
                }
                int[] answer = windows.setLayer(surface, generation, epoch, mode, frame, seq);
                if (answer == null) return;
                try {
                    t.onLayer(surface, generation, answer[0], answer[1], seq);
                } catch (RemoteException | RuntimeException ignored) {
                    // Its death notice follows.
                }
            });
        }

        @Override
        public void openPullDown(IBarCallback callback, int x) {
            if (!RailsExtensions.callerAllowed("bar.openPullDown") || callback == null) return;
            IBinder b = callback.asBinder();
            state.post(() -> {
                if (rendererBinder == b) onOpenPullDown(x);
            });
        }

        @Override
        public void launchCore(IBarCallback callback, String page, int requestId) {
            if (!RailsExtensions.callerAllowed("bar.launchCore") || callback == null) return;
            work.execute(() -> {
                int status = startCorePage(page);
                try {
                    callback.onLaunchResult(requestId, status);
                } catch (RemoteException | RuntimeException ignored) {
                    // Gone.
                }
            });
        }

        @Override
        public BarState state() {
            if (!RailsExtensions.callerAllowed("bar.state")) return null;
            synchronized (publishedLock) {
                return published.copy();
            }
        }

        @Override
        public BarRepair repair(int flags) {
            if (!RailsExtensions.callerAllowed("bar.repair")) return null;
            if (ended) return BarRepair.of(BarContract.REPAIR_FAILED, 0, 0, "core stopping");
            AtomicReference<BarRepair> out = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            state.post(() -> {
                try {
                    out.set(repairNow(flags));
                } catch (Throwable t) {
                    out.set(BarRepair.of(BarContract.REPAIR_FAILED, 0, 0, BarSystem.describe(t)));
                } finally {
                    done.countDown();
                }
            });
            try {
                if (!done.await(REPAIR_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    return BarRepair.of(BarContract.REPAIR_FAILED, 0, 0, "timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return BarRepair.of(BarContract.REPAIR_FAILED, 0, 0, "interrupted");
            }
            return out.get();
        }
    }

    /** Starts the launcher's own entry with ACTION_OPEN, for a caller in the launcher's package only. */
    private boolean startSelf(int uid, String what) {
        try {
            String[] pkgs = context.getPackageManager().getPackagesForUid(uid);
            boolean launcher = false;
            if (pkgs != null) for (String p : pkgs) launcher |= BarContract.LAUNCHER_PACKAGE.equals(p);
            if (!launcher) return false;
            Intent i = new Intent(BarContract.ACTION_OPEN)
                    .setComponent(new ComponentName(BarContract.LAUNCHER_PACKAGE, BarContract.LAUNCHER_ENTRY))
                    .putExtra(BarContract.EXTRA_OPEN, what)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            int r = BarSystem.startActivity(i, displayZero(), uid / 100000);
            if (r < 0) log.warn("Bar: launcher open " + what + " refused (" + r + ")");
            return r >= 0;
        } catch (Throwable t) {
            log.warn("Bar: launcher open " + what + " failed: " + BarSystem.describe(t));
            return false;
        }
    }

    /**
     * Starts pkg's launcher activity on display 0, in process (no shell command): a launcher's start, so an app
     * already running comes forward as it was. Display 0 also pulls back a task a cluster cast left elsewhere.
     */
    /** odmapshort: OverDrive Map full screen, what {@link com.overdrive.rails.panes.PanesContract#APP_OVERDRIVE_MAP} opens from the dock. */
    private static final String HOME_MAP_ACTIVITY = "com.overdrive.app.navmap.RoadSenseHomeMapActivity";

    private int startPackage(@Nullable String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.length() > 255) return BarContract.LAUNCH_NOT_FOUND;
        for (int i = 0; i < pkg.length(); i++) {
            char c = pkg.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '.' || c == '_')) {
                return BarContract.LAUNCH_NOT_FOUND;
            }
        }
        // carplay: a phone projection app the cluster shows comes back here. Its start alone does nothing then: Android
        // opens its entry in a new task here, and CarPlay's entry closes itself while its screen runs elsewhere. The
        // cluster's host reads the task leaving its display as the driver taking it back.
        if (ProjectionApps.isProjection(pkg)) {
            int[] onCluster = BarSystem.projectionStackOf(context, pkg);
            if (onCluster != null) {
                boolean back = BarSystem.moveStack(onCluster[0], Display.DEFAULT_DISPLAY);
                log.info("Bar: " + pkg + " was on the cluster (display " + onCluster[1] + "); back on the head unit="
                        + back);
                if (back) return BarContract.LAUNCH_OK;
            }
        }
        Intent launch;
        if (com.overdrive.rails.panes.PanesContract.APP_OVERDRIVE_MAP.equals(pkg)) {
            // odmapshort: OverDrive Map by its name only, full screen in a task of its own (its activity, not a package)
            launch = new Intent().setComponent(new ComponentName(com.overdrive.rails.RailsContract.CORE_PACKAGE, HOME_MAP_ACTIVITY));
        } else {
            try {
                launch = context.getPackageManager().getLaunchIntentForPackage(pkg);
            } catch (Throwable t) {
                launch = null;
            }
        }
        int user = BarSystem.currentUser();
        if (launch == null) {
            // #2138: this lookup is the shell's (user 0). On a head unit whose driver is another user (Atto 3 EVO), an
            // app only that user has isn't found here: the activity manager resolves the package's entry in the driver's
            // user instead. Nothing there either: not found, and the launcher starts it itself.
            if (user <= 0) {
                log.info("Bar: " + pkg + " has no launcher entry");
                return BarContract.LAUNCH_NOT_FOUND;
            }
            log.info("Bar: " + pkg + " not in user 0; resolving it in user " + user);
            launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg);
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        // (A tap on BYD's camera app in the dock opens its view by hand: counted for the camera view watch's line.)
        if (com.overdrive.app.camera.FactoryCameraView.PACKAGE.equals(pkg)) {
            com.overdrive.app.camera.BydCameraViewActions.avcLaunch();
        }
        try {
            int r = BarSystem.startActivity(launch, displayZero(), user);
            if (r < 0) log.warn("Bar: start " + pkg + " refused (" + r + ") in user " + user);
            return r >= 0 ? BarContract.LAUNCH_OK : BarContract.LAUNCH_FAILED;
        } catch (Throwable t) {
            log.warn("Bar: start " + pkg + " failed in process (" + BarSystem.describe(t) + "); trying the shared launcher");
            return com.overdrive.app.launcher.AppLauncher.launch(pkg) ? BarContract.LAUNCH_OK : BarContract.LAUNCH_FAILED;
        }
    }

    /**
     * The main app's MainActivity at {@code page} (a navigate_to name: lower case letters and '_' only) on display 0. Its
     * task comes forward and the activity takes the page as a new intent (singleTop, clear-top); a page the main app
     * doesn't know opens it where it was.
     */
    private int startCorePage(@Nullable String page) {
        if (page == null || page.isEmpty() || page.length() > 32) return BarContract.LAUNCH_NOT_FOUND;
        for (int i = 0; i < page.length(); i++) {
            char c = page.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c == '_')) return BarContract.LAUNCH_NOT_FOUND;
        }
        Intent i = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(com.overdrive.rails.RailsContract.CORE_PACKAGE, BarContract.CORE_MAIN_ACTIVITY)
                .putExtra(BarContract.EXTRA_CORE_PAGE, page)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            int r = BarSystem.startActivity(i, displayZero(), BarSystem.currentUser());
            if (r < 0) log.warn("Bar: main app at " + page + " refused (" + r + ")");
            return r >= 0 ? BarContract.LAUNCH_OK : BarContract.LAUNCH_FAILED;
        } catch (Throwable t) {
            log.warn("Bar: main app at " + page + " failed: " + BarSystem.describe(t));
            return BarContract.LAUNCH_FAILED;
        }
    }

    private static android.os.Bundle displayZero() {
        return android.app.ActivityOptions.makeBasic().setLaunchDisplayId(0).toBundle();
    }
}
