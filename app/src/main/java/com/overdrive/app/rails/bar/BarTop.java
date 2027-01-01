package com.overdrive.app.rails.bar;

import android.graphics.Rect;
import android.view.MotionEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.rails.bar.BarContract;
import com.overdrive.rails.bar.BarState;

import java.util.Objects;

/**
 * The top band ({@link BarContract#SURFACE_TOP}): OverDrive's strip exactly over BYD's status bar, over every app on
 * display 0 but our home, which the launcher draws as it draws the bottom bar. BYD's status bar stays shown under it,
 * so the band's window coming or going is the whole of it: nothing is written to the display, and any failure leaves
 * BYD's bar (fail-closed).
 *
 * <p>The window is up while the band is on, this head unit passed the self-check ({@link TopSelfCheck}) or is being
 * checked, a launcher is attached and the status bar's frame is known. While {@link TopDecision} keeps the band aside
 * the window stays, takes no touch and the launcher draws nothing in it (it fades out), so coming back needs no new
 * surface. A launcher gone or hung takes the window down at once.
 *
 * <p>Watching, within the plan's limits: the pull-down window (and, where BYD's voice assistant is installed, its
 * overlays) once a second while the band shows, every {@link #PULL_WATCH_MS} while a pull-down is opening, open or
 * closing, and at once on a touch going down or cancelled on the band and before the band comes back; nothing while it
 * is off or the screen is. The policy's fullscreen flag is read after the app in front changes (at once, then as it
 * starts) and to confirm a visibility that says the status bar is back (the shade and heads-ups read "not fullscreen"
 * meanwhile, so the band stays aside while one shows). Leaving our home, whose own window hid the status bar, the band
 * stays aside as for the home until a read names the arriving app's window, so an app hiding the status bar by its
 * window's flag alone never gets the band for a moment: {@link #LEAVE_WAIT_MS} at most, longer only while that app's
 * splash is up ({@link #LEAVE_STARTING_MS}). The status bar's frame is read again on a display change, as the band
 * comes up or back, and as the screen comes on: it may have moved or changed size while the band was off or away.
 *
 * <p>The bar's state thread; Android behind {@link Platform}, so it runs on the JVM in tests.
 */
final class BarTop {
    /** While the band shows: how often the pull-down window and BYD's overlays are read. */
    static final long WATCH_MS = 1_000L;
    /** While a pull-down is opening, open or closing. */
    static final long PULL_WATCH_MS = 250L;
    /** Android 11+: a touch on the band cancelled is the system's own pull-down, if its window opens within this. */
    static final long OPENING_MS = 1_000L;
    /** After a display change (a turn, a new size), when the status bar's frame is read again. */
    static final long[] FRAME_CHECKS_MS = {300L, 1_000L, 2_500L};
    /**
     * After the app in front changes, when the policy is read for a window hiding the status bar by its flag (it is read
     * at once too). The third is {@link #LEAVE_WAIT_MS}.
     */
    static final long[] FULLSCREEN_CHECKS_MS = {150L, 400L, 600L, 1_500L, 4_000L};
    /**
     * Leaving our home: the band waits, as for the home, until a read of the arriving app's window says it shows the
     * status bar (an app hiding it by its window's flag alone tells no visibility, the home having hidden it already).
     * Reads that fail or never name the app show it after this long, so it never stays away for nothing.
     */
    static final long LEAVE_WAIT_MS = 600L;
    /**
     * While a read finds the arriving app's starting window (its splash) in front, the app's own window is still to come:
     * the band waits for it up to this long, reading every {@link #STARTING_READ_MS}.
     */
    static final long LEAVE_STARTING_MS = 1_500L;
    static final long STARTING_READ_MS = 150L;
    /** A visibility this shortly before the app in front changes is the arriving app's (Android 13 may tell it first). */
    static final long VISIBILITY_AHEAD_MS = 500L;
    /** Without the sensor: while the app in front hides the status bar by its window's flag only, how often to look. */
    static final long FULLSCREEN_POLL_MS = 3_000L;
    /** After a visibility says the status bar is back, or a pull-down closed: when the policy confirms. */
    static final long FULLSCREEN_CONFIRM_MS = 300L;
    /** After our window shows for the self-check: when its landing and its surface's trust are read back. */
    static final long VERIFY_MS = 600L;
    private static final int VERIFY_TRIES = 3;
    /** The self-check's dumps unreadable: tries again this many times, this far apart. */
    private static final int CHECK_TRIES = 3;
    private static final long CHECK_RETRY_MS = 2_000L;
    /** A read this recent decides for now (no second read for the same moment). */
    private static final long FRESH_MS = 100L;
    /** BYD's voice assistant's overlays (the DiLink 3 dump has one at (100,30)). */
    static final String OVERLAY_PREFIX = "com.byd.vrassistant";
    /** An open from the band failed both ways: the band stays aside this long, BYD's own bar right there to swipe. */
    static final long PULL_FAILED_ASIDE_MS = 60_000L;
    /** Opens from the band failed this many times in a row, with no late landing after the earlier failure: the band is off until core restarts. */
    static final int PULL_FAILURES_OFF = 2;
    /** An open seen this long after a failure still counts as the open landing late, not a swipe on BYD's bar. */
    static final long PULL_LATE_MS = 5_000L;

    /** Android, as the band needs it. Every call on the bar's state thread. */
    interface Platform {
        long now();

        void post(@NonNull Runnable r, long delayMs);

        void cancel(@NonNull Runnable r);

        int sdk();

        int displayHeight();

        /**
         * projbands: the framework's status_bar_height at display 0's density, the top strip BYD's receivers whose
         * strips are known leave free above the phone's picture; 0 when unreadable.
         */
        int statusStripPx();

        /**
         * The band's window at frame (display px): added, or moved, taking touches or not, showing its debug cover or
         * not. A refusal comes back as {@link #onWindowFailed}.
         */
        void show(@NonNull Rect frame, boolean touchable, boolean cover);

        void remove();

        /** Android 11+: the {@link TopSensor} up or down. A refusal comes back as {@link #onSensorFailed}. */
        void sensor(boolean on);

        /** {@code dumpsys window <name>} ({@code windows} for null), in process; null when unreadable. */
        @Nullable
        String windows(@Nullable String name);

        /** {@code dumpsys window displays}; null when unreadable. */
        @Nullable
        String displays();

        /** {@code dumpsys input}; null when unreadable. */
        @Nullable
        String input();

        /** Whether a package whose name starts with prefix is installed. */
        boolean installed(@NonNull String packagePrefix);

        /** The pull-down opener, reading the pull-down window with reader. */
        @NonNull
        PullDown pullDown(@NonNull PullDown.Reader reader);

        /** The band's state changed: publish it and tell the launcher. */
        void changed();

        /**
         * The launcher, attached afresh, now draws what the band shows (its strip's data and the main app's chips
         * come to it from here on): the main app's chips go only as they change, so they are asked for again. Once per
         * attach.
         */
        void launcherFeeds();

        void log(@NonNull String line);
    }

    private static final int OPENING_NONE = 0;
    private static final int OPENING_SYSTEM = 1;
    private static final int OPENING_OURS = 2;

    private final Platform p;
    private final PullDown pullDown;

    // ── Inputs ───────────────────────────────────────────────────────────────────────────────────────────────────
    private boolean enabled;
    /** Debug builds: debug.od.top.cover 1, the window's plain cover shown without a launcher. */
    private boolean debugCover;
    /** Held off ({@link BarHost#setTopHold}: a hidden Service Mode visit): off whatever the toggle says. */
    private boolean held;
    private boolean attached;
    /** The launcher drew the band's first frame into the window as it is now. */
    private boolean drawn;
    /** Since the launcher attached, it has drawn the band's data ({@link Platform#launcherFeeds}). */
    private boolean fed;
    @Nullable private String fg;
    /** Our home is in front, or nothing known is: the home draws its own strip. */
    private boolean home = true;
    /**
     * projbands: the app in front is one of BYD's receivers whose strips are known
     * ({@link com.overdrive.rails.ProjectionApps#knownBands}): the band is exactly its top strip and never steps aside
     * for its fullscreen flag.
     */
    private boolean receiver;
    /** The visibility's fullscreen flag, as last said (whichever app it was for). */
    private boolean visFull;
    /** Since the app in front came: its visibility said the status bar is hidden. */
    private boolean hintFull;
    /** The policy says the app in front's window hides the status bar. */
    private boolean policyFull;
    /** What the decision takes: either of those, kept while a pull-down or heads-up shows. */
    private boolean fullscreen;
    /** Fullscreen kept while a pull-down or heads-up showed: confirm it once that has gone. */
    private boolean fullscreenRecheck;
    /** When the visibility last changed with the same app in front; -1 once a change of app took it. */
    private long visChangedAt = -1L;
    /** The app in front came from our home: aside as for the home until a read of its window ({@link #LEAVE_WAIT_MS}). */
    private boolean leaving;
    /** The last read found the arriving app's own starting window in front ({@link #LEAVE_STARTING_MS}). */
    private boolean starting;
    private long fgAt;
    private int fsRound;
    private long fsDue = -1L;
    private boolean nativeUp;
    private boolean screenOn = true;

    // ── The self-check ───────────────────────────────────────────────────────────────────────────────────────────
    private int support = BarContract.TOP_UNCHECKED;
    @Nullable private String reason;
    /** The self-check runs: the window may be up (taking nothing, drawing nothing) to be read back. */
    private boolean checking;
    private int checkTries;
    private int verifyTries;
    /** Android 12+: the window's surface was made a trusted overlay since it was shown. */
    private boolean trustedSeen;
    @Nullable private String pullWindow;
    private boolean overlayKnown;

    // ── Readings ─────────────────────────────────────────────────────────────────────────────────────────────────
    @Nullable private Rect frame;
    private int frameRound;
    /** When the status bar's frame was last read (-1: never). */
    private long frameReadAt = -1L;
    /** The last displays dump and when it was read: a frame read a moment after a policy read takes it again. */
    @Nullable private String lastDisplays;
    private long lastDisplaysAt = -1L;
    private int pull = TopDumps.PULL_CLOSED;
    /** The pull-down was open and hasn't read closed since. */
    private boolean pullCycle;
    private int openingBy = OPENING_NONE;
    private long openingUntil;
    /** Opens from the band that failed both ways in a row (an open that worked, or a late landing, starts it again). */
    private int pullFailures;
    /** When the last open failed (-1: none yet): a panel seen soon after still counts as the open landing late. */
    private long pullFailedAt = -1L;
    /** After a failed open: aside until then (uptime ms), BYD's own bar shown under the band. */
    private long pullAsideUntil = -1L;
    private boolean overlay;
    private long pullReadAt = -1L;

    // ── Output ───────────────────────────────────────────────────────────────────────────────────────────────────
    private int aside = BarContract.TOP_ASIDE_OFF;
    private int phase = BarContract.PHASE_OFF;
    private boolean windowShown;
    @Nullable private Rect windowFrame;
    private boolean windowTouchable;
    private boolean windowCover;
    /** The pull-down's replayed swipe goes to BYD's status bar under the band. */
    private boolean replayHold;
    private boolean sensorOn;
    private boolean sensorFailed;
    /** An open being cancelled: its last word (touches back) is ours already. */
    private boolean cancelling;
    /** Something the launcher shows changed outside a window change (the frame while aside). */
    private boolean stateDirty;

    BarTop(@NonNull Platform p) {
        this.p = p;
        this.pullDown = p.pullDown(this::readPullForOpen);
    }

    // ── Inputs ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** The launcher's toggle ({@link com.overdrive.rails.bar.BarSpec#topBar}). */
    void setSpec(boolean topBar) {
        if (enabled == topBar) return;
        enabled = topBar;
        p.log("Bar top: " + (topBar ? "on" : "off"));
        if (on()) startCheck();
        evaluate(topBar ? "turned on" : "turned off");
    }

    /**
     * Held off or not ({@link BarHost#setTopHold}): while held the band is off, its window gone and BYD's status bar
     * alone; lifted, it comes back as the toggle has it.
     */
    void setHeld(boolean held) {
        if (this.held == held) return;
        this.held = held;
        p.log("Bar top: " + (held ? "held off" : "no longer held"));
        if (on()) startCheck();
        evaluate(held ? "held" : "hold lifted");
    }

    /** Debug builds: the window's plain cover without a launcher (debug.od.top.cover). */
    void setDebugCover(boolean on) {
        if (debugCover == on) return;
        debugCover = on;
        p.log("Bar top: debug cover " + (on ? "on" : "off"));
        if (on) startCheck();
        evaluate(on ? "debug cover" : "debug cover off");
    }

    /** A launcher attached (or answering again), or not. */
    void onRenderer(boolean attached) {
        if (!attached) {
            onRendererGone();
            return;
        }
        if (this.attached) return;
        this.attached = true;
        fed = false;
        evaluate("renderer attached");
    }

    /** The launcher detached, died or stopped answering: the window goes at once, BYD's bar shows. */
    void onRendererGone() {
        if (!attached && !drawn) return;
        attached = false;
        drawn = false;
        fed = false;
        cancelOpening();
        evaluate("renderer gone");
    }

    /** The launcher drew the band's first frame into the window's current surface. */
    void onFirstFrame() {
        if (!windowShown || drawn) return;
        drawn = true;
        evaluate("first frame");
    }

    /** The app in front on display 0 (null: unknown), whether it is our home, and the visibility's fullscreen flag. */
    void onForeground(@Nullable String pkg, boolean home, boolean fullscreen) {
        boolean hint = fullscreen;
        boolean homeNow = home || pkg == null;
        if (!Objects.equals(pkg, fg)) {
            long now = p.now();
            // The flag is the last app's until this one's own visibility comes (this one shows the status bar until its
            // visibility or its window says otherwise), unless it changed with this very call: core reads who is in
            // front when a visibility comes, so a new one that arrives with the app is that app's. So is one that came
            // a moment before it, the last app still read in front then: Android 13 may tell the arriving app's
            // visibility before its task.
            boolean ahead = visChangedAt >= 0L && now - visChangedAt <= VISIBILITY_AHEAD_MS;
            boolean hintNew = hint != visFull || ahead;
            // Leaving our home (or still waiting since it left): its own window hid the status bar, so an app hiding
            // it by its window's flag alone changes no visibility, and only a read of that window can tell.
            boolean fromHome = this.home || leaving;
            fg = pkg;
            this.home = homeNow;
            receiver = !homeNow && com.overdrive.rails.ProjectionApps.knownBands(pkg); // projbands
            visFull = hint;
            visChangedAt = -1L;
            hintFull = hintNew && hint;
            if (ahead && hint && !homeNow) p.log("Bar top: " + pkg + " hides the status bar (its visibility came first)");
            policyFull = false;
            fullscreenRecheck = false;
            this.fullscreen = hintFull;
            fgAt = now;
            fsRound = 0;
            p.cancel(fullscreenCheck);
            fsDue = -1L;
            leaving = fromHome && !homeNow;
            starting = false;
            if (!homeNow) {
                // At once (an app already running has its window up), then as it starts.
                if (readsAllowed()) readPolicy();
                fullscreenSoon(FULLSCREEN_CHECKS_MS[0]);
            }
            evaluate("front " + pkg);
            return;
        }
        boolean changed = homeNow != this.home;
        this.home = homeNow;
        receiver = !homeNow && com.overdrive.rails.ProjectionApps.knownBands(pkg); // projbands
        if (homeNow) leaving = false;
        if (hint != visFull) {
            visFull = hint;
            hintFull = hint;
            visChangedAt = p.now();
            if (!hint) {
                // The status bar back: the shade or a heads-up shows it too, so read the pull-down first, and have
                // the policy confirm.
                readPull();
                fullscreenSoon(FULLSCREEN_CONFIRM_MS);
            }
            updateFullscreen();
            changed = true;
        }
        if (changed) evaluate(hint ? "fullscreen" : "visibility");
    }

    /** BYD's camera view is up or the car is in R. */
    void onNativeScreen(boolean up) {
        if (nativeUp == up) return;
        nativeUp = up;
        evaluate(up ? "BYD's screen" : "BYD's screen closed");
    }

    /** Display 0's screen on or off. */
    void onScreen(boolean on) {
        if (screenOn == on) return;
        screenOn = on;
        // (Nothing is read while the screen is off: the status bar may have moved or changed size meanwhile.)
        if (on && bandOn() && !frameFresh()) readFrame("screen on");
        if (on && !home) fullscreenSoon(FULLSCREEN_CONFIRM_MS);
        evaluate(on ? "screen on" : "screen off");
    }

    /**
     * A touch on the band's window (its action): DOWN, UP and CANCEL. DOWN and CANCEL read the pull-down at once; the
     * gesture's end lets a waiting replay of the swipe go ({@link PullDown#fingerDown}).
     */
    void onTouch(int action) {
        if (!windowShown) return;
        if (action == MotionEvent.ACTION_DOWN) {
            pullDown.fingerDown(true);
            readPull();
            evaluate("touch");
        } else if (action == MotionEvent.ACTION_UP) {
            // (A replay of the swipe waits for this.)
            pullDown.fingerDown(false);
        } else if (action == MotionEvent.ACTION_CANCEL) {
            pullDown.fingerDown(false);
            readPull();
            // Android 11+: a fast swipe from the top edge is the system's, which opens the shade itself and cancels
            // ours a moment in. Aside at once, until its window has opened and closed (or didn't open).
            if (p.sdk() >= 30 && openingBy == OPENING_NONE && aside == BarContract.TOP_ASIDE_NONE) {
                openingBy = OPENING_SYSTEM;
                openingUntil = p.now() + OPENING_MS;
            }
            evaluate("touch cancelled");
        }
    }

    /** The launcher saw a downward swipe on the band at x (display px): opens BYD's pull-down. */
    void openPullDown(int x) {
        Rect f = frame;
        if (!windowShown || support != BarContract.TOP_OK || f == null || pullDown.busy()) return;
        if (aside != BarContract.TOP_ASIDE_NONE && aside != BarContract.TOP_ASIDE_PULLDOWN) return;
        if (failedAside()) return;
        if (fullscreen && overStrip()) {
            // projbands: the band stays over a receiver hiding the status bar (its strip is there all the same), but
            // BYD's status bar under it is hidden: a swipe replayed to it would reach the phone's picture instead, and
            // an open that can't work must not count against the band
            p.log("Bar top: no pull-down over " + fg + " while it hides the status bar");
            return;
        }
        p.log("Bar top: pull-down at x=" + x);
        openingBy = OPENING_OURS;
        evaluate("pull-down asked");
        pullDown.open(x, f, p.displayHeight(), pullResult);
    }

    /** The display turned or changed size: the status bar's frame is read again, a few times as it settles. */
    void onDisplayChanged() {
        frameRound = 0;
        p.cancel(frameCheck);
        p.post(frameCheck, FRAME_CHECKS_MS[0]);
    }

    /** Window thread's word: the band's surface was made a trusted overlay, or that failed (Android 12+). */
    void onTrusted(boolean ok) {
        if (!windowShown) return;
        if (!ok) {
            fail(BarContract.TOP_NOT_TRUSTED, "the band's surface could not be made a trusted overlay");
            evaluate("not trusted");
            return;
        }
        trustedSeen = true;
    }

    /** The window manager refused the band's window. */
    void onWindowFailed(@NonNull String why) {
        if (!windowShown) return;
        fail(BarContract.TOP_NO_WINDOW, "the window manager refused the band's window: " + why);
        evaluate("window refused");
    }

    /** The sensor's window was refused: fullscreen comes from the policy alone (read more often). */
    void onSensorFailed(@NonNull String why) {
        sensorFailed = true;
        sensorOn = false;
        p.log("Bar top: no fullscreen sensor (" + why + "); reading the policy instead");
    }

    // ── Outputs ──────────────────────────────────────────────────────────────────────────────────────────────────

    void fill(@NonNull BarState s) {
        s.topSupport = support;
        s.topPhase = phase;
        s.topAside = aside;
        Rect f = bandFrame();
        s.topLeft = f != null ? f.left : 0;
        s.topTop = f != null ? f.top : 0;
        s.topRight = f != null ? f.right : 0;
        s.topBottom = f != null ? f.bottom : 0;
        s.topReason = reason;
    }

    /** The band's window is up (a renewal of its surface is possible). */
    boolean windowShown() {
        return windowShown;
    }

    /** The app in front as last told (null: unknown). */
    @Nullable
    String front() {
        return fg;
    }

    /**
     * The launcher reads what the band shows now (its own feed runs while the band is attached and neither off nor
     * aside for the screen): its chips receiver is up from here on.
     */
    boolean launcherFeeds() {
        return windowShown && attached && drawn && aside != BarContract.TOP_ASIDE_OFF
                && aside != BarContract.TOP_ASIDE_SCREEN_OFF;
    }

    /** Whether core should keep the launcher running for the band: on, and not failed here. */
    boolean wantsLauncher() {
        return enabled && !supportFailed();
    }

    /**
     * The band shows now (supported, drawn, not aside): its pills may open the bar's sheet over the app (the climate,
     * Connections and REC panels) where no bottom bar is up.
     */
    boolean showsBand() {
        return windowShown && support == BarContract.TOP_OK && aside == BarContract.TOP_ASIDE_NONE
                && (debugCover || (attached && drawn));
    }

    /** The band's window is up with a launcher drawing it: a sheet it opened may stay open while it steps aside. */
    boolean hostsSheet() {
        return windowShown && support == BarContract.TOP_OK && attached;
    }

    // ── The self-check ───────────────────────────────────────────────────────────────────────────────────────────

    private void startCheck() {
        if (support != BarContract.TOP_UNCHECKED || checking) return;
        p.cancel(retryCheck);
        int sdk = TopSelfCheck.sdkSupport(p.sdk());
        if (sdk != BarContract.TOP_OK) {
            fail(sdk, "Android SDK " + p.sdk() + " (the band runs on 10 to 13)");
            return;
        }
        String displays = rememberDisplays(p.displays());
        String windows = p.windows(null);
        frameReadAt = p.now();
        if (displays == null || windows == null) {
            if (++checkTries < CHECK_TRIES) {
                p.post(retryCheck, CHECK_RETRY_MS);
                return;
            }
            fail(BarContract.TOP_NO_FRAME, "the window manager's dumps are unreadable");
            return;
        }
        Rect f = TopDumps.insetsStatusBarFrame(displays);
        if (f == null) f = TopDumps.statusBarFrame(windows);
        if (f == null) {
            fail(BarContract.TOP_NO_FRAME, "no status bar frame");
            return;
        }
        String w = TopSelfCheck.pullDownWindow(windows);
        if (w == null) {
            fail(BarContract.TOP_NO_PULLDOWN, "no known pull-down window (BydQSBar, NotificationShade, StatusBar)");
            return;
        }
        frame = f;
        pullWindow = w;
        overlayKnown = p.installed(OVERLAY_PREFIX);
        checking = true;
        verifyTries = 0;
        p.log("Bar top: status bar " + TopDumps.describe(f) + ", pull-down " + w
                + (overlayKnown ? ", BYD's voice assistant watched" : "") + "; checking the band's window");
    }

    private final Runnable retryCheck = () -> {
        if (!on() || support != BarContract.TOP_UNCHECKED) return;
        startCheck();
        evaluate("self-check again");
    };

    /** Our window landed exactly on the status bar, and (Android 12+) its surface is trusted: the band may run. */
    private final Runnable verify = new Runnable() {
        @Override
        public void run() {
            if (!checking || !windowShown) return;
            String why = null;
            int code = BarContract.TOP_OK;
            boolean strict = p.sdk() >= 31;
            if (strict && !trustedSeen) {
                code = BarContract.TOP_NOT_TRUSTED;
                why = "the band's surface was never made a trusted overlay";
            }
            if (code == BarContract.TOP_OK) {
                String ours = p.windows(BarWindows.TOP_TITLE);
                TopDumps.Block b = ours != null ? TopDumps.block(ours, BarWindows.TOP_TITLE) : null;
                Rect landed = b != null ? b.frame() : null;
                code = TopSelfCheck.frameCheck(frame, landed != null ? landed : TopDumps.rect(0, 0, 0, 0));
                if (code != BarContract.TOP_OK) {
                    why = "the band's window at " + TopDumps.describe(landed) + ", the status bar at "
                            + TopDumps.describe(frame);
                }
            }
            if (code == BarContract.TOP_OK && strict) {
                String in = p.input();
                if (in == null || !TopSelfCheck.trusted(in, BarWindows.TOP_TITLE)) {
                    code = BarContract.TOP_NOT_TRUSTED;
                    why = in == null ? "the input dump is unreadable" : "the input dump shows the band's surface untrusted";
                }
            }
            if (code != BarContract.TOP_OK) {
                if (++verifyTries < VERIFY_TRIES) {
                    p.post(this, VERIFY_MS);
                    return;
                }
                fail(code, why);
                evaluate("self-check failed");
                return;
            }
            checking = false;
            support = BarContract.TOP_OK;
            reason = null;
            p.log("Bar top: self-check passed (" + TopDumps.describe(frame) + ", pull-down " + pullWindow + ")");
            evaluate("self-check passed");
        }
    };

    private void fail(int code, @NonNull String why) {
        if (supportFailed()) return;
        support = code;
        reason = why;
        checking = false;
        p.cancel(verify);
        p.cancel(retryCheck);
        cancelOpening();
        p.log("Bar top: off until core restarts: " + why);
    }

    private boolean supportFailed() {
        return support != BarContract.TOP_OK && support != BarContract.TOP_UNCHECKED;
    }

    // ── Deciding ─────────────────────────────────────────────────────────────────────────────────────────────────

    private boolean on() {
        return (enabled || debugCover) && !held;
    }

    /** The band is on and checked here (or being checked): its frame is kept read. */
    private boolean bandOn() {
        return on() && !supportFailed() && (support == BarContract.TOP_OK || checking);
    }

    /** The window would be up if the status bar's frame is known. */
    private boolean windowCouldShow() {
        return bandOn() && (attached || debugCover);
    }

    private boolean windowWanted() {
        return windowCouldShow() && frame != null;
    }

    /**
     * projbands: the band's window: the status bar's frame, or over a receiver whose strips are known exactly its top
     * strip ({@link Platform#statusStripPx} from the frame's top), so ours fills the strip and never reaches the
     * phone's picture under it. The self-check reads our window back against the status bar's own frame, so it keeps
     * that one while it runs.
     */
    @Nullable
    private Rect bandFrame() {
        Rect f = frame;
        if (f == null || !receiver || checking) return f;
        int strip = p.statusStripPx();
        if (strip <= 0 || f.bottom - f.top == strip) return f;
        return TopDumps.rect(f.left, f.top, f.right, f.top + strip);
    }

    /** projbands: the band is over a known receiver's top strip, its height known ({@link Platform#statusStripPx}). */
    private boolean overStrip() {
        return receiver && p.statusStripPx() > 0;
    }

    private TopDecision.TopInputs inputs() {
        TopDecision.TopInputs in = new TopDecision.TopInputs();
        in.enabled = on();
        in.rendererReady = windowShown && (debugCover || (attached && drawn));
        in.screenOn = screenOn;
        in.nativeScreen = nativeUp;
        in.overlay = overlay;
        in.homeFront = home || leavingNow();
        in.fullscreen = fullscreen;
        in.knownBands = overStrip(); // projbands
        // The band is exactly the status bar's frame, and heads-ups sit below it (AOSP): it covers none.
        in.headsUpCovered = false;
        in.support = support;
        in.pull = pull;
        in.pullClosing = openingBy != OPENING_NONE || pullCycle || failedAside();
        return in;
    }

    private void evaluate(@NonNull String why) {
        if (openingBy == OPENING_SYSTEM && p.now() >= openingUntil) openingBy = OPENING_NONE;
        int a = TopDecision.aside(inputs());
        if (a == BarContract.TOP_ASIDE_NONE && aside != BarContract.TOP_ASIDE_NONE) {
            // Before the band comes back: the status bar's frame (it may have moved or changed size while the band was
            // away), the pull-down and BYD's overlays, which every other check reads past.
            if (!frameFresh()) readFrame("the band comes back");
            if (!fresh()) {
                readPull();
                readOverlay();
            }
            a = TopDecision.aside(inputs());
        }
        apply(a, why);
    }

    private void apply(int a, @NonNull String why) {
        boolean changed = false;
        if (a != aside) {
            p.log("Bar top: " + (a == BarContract.TOP_ASIDE_NONE ? "shows" : "aside: " + asideName(a)) + " (" + why
                    + ")");
            aside = a;
            changed = true;
        }
        if (!windowShown && windowCouldShow() && !frameFresh()) {
            // Coming up (turned on, a launcher back, or the frame lost): the status bar as it is now, which may have
            // moved or changed size while the band was off and read nothing.
            readFrame("the band comes up");
        }
        boolean want = windowWanted();
        if (want) {
            Rect f = bandFrame();
            boolean touch = a == BarContract.TOP_ASIDE_NONE && !replayHold;
            boolean cover = debugCover && a == BarContract.TOP_ASIDE_NONE;
            boolean fresh = !windowShown;
            if (fresh || !TopDumps.same(windowFrame, f) || touch != windowTouchable || cover != windowCover) {
                if (fresh) {
                    drawn = false;
                    trustedSeen = false;
                }
                if (f != frame && !TopDumps.same(windowFrame, f)) {
                    p.log("Bar top: over " + fg + " the band is its top strip, " + (f.bottom - f.top)
                            + " px (the framework's status_bar_height; the status bar " + TopDumps.describe(frame)
                            + ")");
                }
                windowShown = true;
                windowFrame = TopDumps.copy(f);
                windowTouchable = touch;
                windowCover = cover;
                p.show(f, touch, cover);
                changed = true;
                if (fresh) {
                    if (checking) {
                        verifyTries = 0;
                        p.cancel(verify);
                        p.post(verify, VERIFY_MS);
                    }
                    if (!home) fullscreenSoon(FULLSCREEN_CONFIRM_MS);
                }
            }
        } else if (windowShown) {
            windowShown = false;
            windowFrame = null;
            windowTouchable = false;
            windowCover = false;
            drawn = false;
            // (No gesture goes on in a window gone.)
            pullDown.fingerDown(false);
            p.remove();
            p.cancel(verify);
            changed = true;
        }
        boolean sensorWant = want && p.sdk() >= 30 && !sensorFailed;
        if (sensorWant != sensorOn) {
            sensorOn = sensorWant;
            p.sensor(sensorWant);
        }
        if (!want || a == BarContract.TOP_ASIDE_SCREEN_OFF) {
            p.cancel(fullscreenCheck);
            fsDue = -1L;
        }
        int ph = phaseNow();
        if (ph != phase) {
            p.log("Bar top phase " + BarContract.phaseName(phase) + " -> " + BarContract.phaseName(ph));
            phase = ph;
            changed = true;
        }
        scheduleWatch();
        if (changed || stateDirty) {
            stateDirty = false;
            p.changed();
        }
        if (!fed && launcherFeeds()) {
            fed = true;
            p.launcherFeeds();
        }
    }

    private int phaseNow() {
        if (!on()) return BarContract.PHASE_OFF;
        if (supportFailed()) return BarContract.PHASE_FAILED;
        if (!windowShown) return BarContract.PHASE_WAITING;
        if (support != BarContract.TOP_OK || !(debugCover || drawn)) return BarContract.PHASE_STARTING;
        return BarContract.PHASE_UP;
    }

    private static String asideName(int a) {
        switch (a) {
            case BarContract.TOP_ASIDE_OFF: return "off";
            case BarContract.TOP_ASIDE_SCREEN_OFF: return "screen off";
            case BarContract.TOP_ASIDE_NATIVE: return "BYD's screen";
            case BarContract.TOP_ASIDE_PULLDOWN: return "pull-down";
            case BarContract.TOP_ASIDE_OVERLAY: return "BYD's overlay";
            case BarContract.TOP_ASIDE_HOME: return "home";
            case BarContract.TOP_ASIDE_FULLSCREEN: return "fullscreen";
            default: return String.valueOf(a);
        }
    }

    // ── Watching ─────────────────────────────────────────────────────────────────────────────────────────────────

    private boolean pulling() {
        return openingBy != OPENING_NONE || pullCycle || pull == TopDumps.PULL_OPEN;
    }

    /** A failed open keeps the band aside a while, BYD's own bar under it to swipe instead. */
    private boolean failedAside() {
        return pullAsideUntil >= 0L && p.now() < pullAsideUntil;
    }

    private long watchDelay() {
        if (!windowShown || aside == BarContract.TOP_ASIDE_OFF || aside == BarContract.TOP_ASIDE_SCREEN_OFF) return -1L;
        if (pulling()) return PULL_WATCH_MS;
        if (aside == BarContract.TOP_ASIDE_NONE || aside == BarContract.TOP_ASIDE_OVERLAY) return WATCH_MS;
        // After a failed open: whether BYD's own panel opens meanwhile (the band stays aside until it has closed).
        if (failedAside()) return WATCH_MS;
        // Fullscreen kept while a heads-up showed: until it has gone.
        if (fullscreenRecheck) return WATCH_MS;
        return -1L;
    }

    private void scheduleWatch() {
        p.cancel(watch);
        long d = watchDelay();
        if (d >= 0L) p.post(watch, d);
    }

    private final Runnable watch = new Runnable() {
        @Override
        public void run() {
            if (!windowShown) return;
            if (aside == BarContract.TOP_ASIDE_OVERLAY && !pulling()) {
                readOverlay();
            } else if (!pullDown.busy()) {
                // (While an open is under way it reads the window itself.)
                readPull();
                if (aside == BarContract.TOP_ASIDE_NONE) readOverlay();
            }
            evaluate("watch");
        }
    };

    private boolean fresh() {
        return pullReadAt >= 0L && p.now() - pullReadAt < FRESH_MS;
    }

    /** The pull-down window, read now (unreadable: as it was). */
    private void readPull() {
        String w = pullWindow;
        if (w == null) return;
        String d = p.windows(w);
        pullReadAt = p.now();
        if (d == null) return;
        int was = pull;
        pull = TopDumps.pullDown(d, w);
        boolean cycleWas = pullCycle;
        pullCycle = pull == TopDumps.PULL_OPEN || TopDecision.stillClosing(pullCycle, pull);
        if (pull == TopDumps.PULL_OPEN && openingBy == OPENING_SYSTEM) openingBy = OPENING_NONE;
        boolean lateLanding = pull == TopDumps.PULL_OPEN && pullFailures > 0 && openingBy != OPENING_OURS
                && !supportFailed() && pullFailedAt >= 0L && p.now() - pullFailedAt <= PULL_LATE_MS;
        if (pull != was || pullCycle != cycleWas) {
            p.log("Bar top: " + w + " " + (pull == TopDumps.PULL_OPEN ? "open"
                    : pull == TopDumps.PULL_HEADS_UP ? (pullCycle ? "closing" : "heads-up") : "closed"));
        }
        if (lateLanding) {
            // Our open landed late, past PullDown's verify: it worked, so the count starts again
            // and the failed aside ends with the panel, as after an open that worked.
            pullFailures = 0;
            pullAsideUntil = -1L;
            p.cancel(failedAsideOver);
            p.log("Bar top: " + w + " landed late (" + (p.now() - pullFailedAt) + " ms after a failure); "
                    + "failed opens from the band count from 0 again");
        }
        if (pull == TopDumps.PULL_CLOSED && fullscreenRecheck) {
            fullscreenRecheck = false;
            fullscreenSoon(FULLSCREEN_CONFIRM_MS);
        }
    }

    /** PullDown's reader: the pull-down window read now. */
    private int readPullForOpen() {
        readPull();
        return pull;
    }

    /** BYD's overlays inside the band, where BYD's voice assistant is installed (unreadable: as it was). */
    private void readOverlay() {
        Rect f = frame;
        if (!overlayKnown || f == null) {
            overlay = false;
            return;
        }
        String d = p.windows(OVERLAY_PREFIX);
        if (d == null) return;
        boolean was = overlay;
        overlay = TopDumps.overlayIn(d, f, OVERLAY_PREFIX);
        if (overlay != was) p.log("Bar top: BYD's voice assistant " + (overlay ? "shows in the strip" : "gone"));
    }

    private final Runnable frameCheck = new Runnable() {
        @Override
        public void run() {
            if (!on() || supportFailed() || (support == BarContract.TOP_UNCHECKED && !checking)) return;
            if (readFrame("display changed")) evaluate("status bar frame");
            if (++frameRound < FRAME_CHECKS_MS.length) {
                p.post(this, FRAME_CHECKS_MS[frameRound] - FRAME_CHECKS_MS[frameRound - 1]);
            }
        }
    };

    private boolean frameFresh() {
        return frameReadAt >= 0L && p.now() - frameReadAt < FRESH_MS;
    }

    /** d, kept as the last displays dump (null too). */
    @Nullable
    private String rememberDisplays(@Nullable String d) {
        lastDisplays = d;
        lastDisplaysAt = p.now();
        return d;
    }

    /**
     * The status bar's frame read now (a displays dump read a moment ago is taken again). Unreadable: as it was; read
     * and gone: no band, BYD's bar. True when it changed, and the band is laid out on it at the next decision.
     */
    private boolean readFrame(@NonNull String why) {
        String displays = lastDisplays != null && lastDisplaysAt >= 0L && p.now() - lastDisplaysAt < FRESH_MS
                ? lastDisplays : rememberDisplays(p.displays());
        boolean readable = displays != null;
        Rect f = readable ? TopDumps.insetsStatusBarFrame(displays) : null;
        if (readable && f == null) {
            String bar = p.windows(TopDumps.STATUS_BAR);
            readable = bar != null;
            if (readable) f = TopDumps.statusBarFrame(bar);
        }
        frameReadAt = p.now();
        if (!readable || TopDumps.same(f, frame)) return false;
        p.log("Bar top: status bar now " + TopDumps.describe(f) + " (was " + TopDumps.describe(frame) + "; " + why
                + ")");
        frame = f != null ? TopDumps.copy(f) : null;
        if (f == null) overlay = false;
        stateDirty = true;
        return true;
    }

    // ── Fullscreen ───────────────────────────────────────────────────────────────────────────────────────────────

    private void fullscreenSoon(long delayMs) {
        long at = p.now() + delayMs;
        if (fsDue >= 0L && fsDue <= at) return;
        p.cancel(fullscreenCheck);
        fsDue = at;
        p.post(fullscreenCheck, delayMs);
    }

    /** The policy may be read now: the band's window is up (reading nothing while it is off) and the screen is on. */
    private boolean readsAllowed() {
        return windowShown && aside != BarContract.TOP_ASIDE_SCREEN_OFF;
    }

    /**
     * The app in front came from our home and no read of its window has said yet that it shows the status bar: the
     * band stays aside as for the home, {@link #LEAVE_WAIT_MS} at most ({@link #LEAVE_STARTING_MS} while its starting
     * window is still up).
     */
    private boolean leavingNow() {
        return leaving && p.now() - fgAt < (starting ? LEAVE_STARTING_MS : LEAVE_WAIT_MS);
    }

    private final Runnable fullscreenCheck = new Runnable() {
        @Override
        public void run() {
            fsDue = -1L;
            // (While the band waits for its self-check or first frame it reads too: it may come up over a fullscreen
            // app.)
            if (!readsAllowed()) return;
            if (fg == null || home) return;
            readPolicy();
            long now = p.now();
            while (fsRound < FULLSCREEN_CHECKS_MS.length && fgAt + FULLSCREEN_CHECKS_MS[fsRound] <= now) fsRound++;
            long next = fsRound < FULLSCREEN_CHECKS_MS.length ? fgAt + FULLSCREEN_CHECKS_MS[fsRound] - now : -1L;
            if (starting && now - fgAt < FULLSCREEN_CHECKS_MS[FULLSCREEN_CHECKS_MS.length - 1]) {
                // Its splash still up: its own window comes any moment, maybe hiding the status bar.
                next = next < 0L ? STARTING_READ_MS : Math.min(next, STARTING_READ_MS);
            }
            if (leaving && !leavingNow()) {
                leaving = false;
                p.log("Bar top: no read of " + fg + "'s window in " + (now - fgAt) + " ms; the band shows");
            }
            if (next >= 0L) {
                fullscreenSoon(next);
            } else if (policyFull && !hintFull && !sensorOn) {
                // By its window's flag only, and nothing tells when that goes: look again now and then.
                fullscreenSoon(FULLSCREEN_POLL_MS);
            }
            evaluate("fullscreen check");
        }
    };

    /**
     * The policy's top fullscreen window: for the app in front, whether it hides the status bar. A read that names
     * another window (the home still going, the app's splash) or fails says nothing; while leaving our home, one that
     * names the app's own window ends the wait.
     */
    private void readPolicy() {
        long at = p.now();
        String d = rememberDisplays(p.displays());
        BarSystem.TopWindow t = null;
        if (d != null) {
            BarSystem.TopWindowLines lines = new BarSystem.TopWindowLines(0, true);
            for (String line : d.split("\n")) {
                if (lines.feed(line)) break;
            }
            t = lines.result();
        }
        long readMs = p.now() - at;
        starting = t != null && fg != null && fg.equals(t.starting);
        if (t == null || fg == null || !fg.equals(t.pkg)) return;
        boolean was = policyFull;
        if (t.fullscreen) {
            policyFull = true;
        } else {
            readPull();
            policyFull = false;
        }
        if (policyFull != was) p.log("Bar top: " + fg + (policyFull ? " hides" : " shows") + " the status bar");
        updateFullscreen();
        // (Not over a shade or a heads-up: the policy reads "not fullscreen" for every app meanwhile.)
        if (leaving && (policyFull || pull == TopDumps.PULL_CLOSED)) {
            leaving = false;
            p.log("Bar top: " + fg + "'s window read " + (at - fgAt) + " ms after it came ("
                    + (policyFull ? "it hides" : "it shows") + " the status bar; the read took " + readMs + " ms)");
        }
    }

    private void updateFullscreen() {
        boolean want = hintFull || policyFull;
        if (!want && fullscreen && pull != TopDumps.PULL_CLOSED) {
            // The shade or a heads-up shows the status bar for itself: the app is still fullscreen under it.
            fullscreenRecheck = true;
            return;
        }
        fullscreen = want;
    }

    // ── The pull-down ────────────────────────────────────────────────────────────────────────────────────────────

    private void cancelOpening() {
        openingBy = OPENING_NONE;
        replayHold = false;
        cancelling = true;
        try {
            pullDown.cancel();
        } finally {
            cancelling = false;
        }
    }

    private final PullDown.Result pullResult = new PullDown.Result() {
        @Override
        public void opened() {
            openingBy = OPENING_NONE;
            pullFailures = 0;
            p.log("Bar top: pull-down open");
            evaluate("pull-down open");
        }

        @Override
        public void untouchable(boolean on) {
            if (cancelling) return;
            replayHold = on;
            evaluate(on ? "replaying the swipe to BYD's status bar" : "swipe replayed");
        }

        @Override
        public void failed() {
            openingBy = OPENING_NONE;
            replayHold = false;
            pullFailedAt = p.now();
            pullFailures++;
            if (pullFailures >= PULL_FAILURES_OFF) {
                fail(BarContract.TOP_PULLDOWN_FAILED, "BYD's pull-down didn't open from the band " + pullFailures
                        + " times in a row (status bar service, then a replayed swipe)");
                evaluate("pull-down failed");
                return;
            }
            // Once: aside a while, so BYD's own bar is there to swipe; the next failure in a row, no late landing between, turns the band off.
            pullAsideUntil = p.now() + PULL_FAILED_ASIDE_MS;
            p.cancel(failedAsideOver);
            p.post(failedAsideOver, PULL_FAILED_ASIDE_MS);
            p.log("Bar top: pull-down didn't open (" + pullFailures + " of " + PULL_FAILURES_OFF + "); aside "
                    + (PULL_FAILED_ASIDE_MS / 1000L) + " s for BYD's own bar");
            evaluate("pull-down failed");
        }
    };

    private final Runnable failedAsideOver = new Runnable() {
        @Override
        public void run() {
            pullAsideUntil = -1L;
            evaluate("aside after a failed pull-down over");
        }
    };
}
