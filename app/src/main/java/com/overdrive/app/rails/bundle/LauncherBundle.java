package com.overdrive.app.rails.bundle;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.ChangedPackages;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.rails.host.RailsExtensions;
import com.overdrive.app.util.ScratchRoot;
import com.overdrive.rails.RailsContract;
import com.overdrive.rails.RailsSigners;
import com.overdrive.rails.bundle.BundleContract;
import com.overdrive.rails.bundle.BundleStatus;
import com.overdrive.rails.bundle.IBundleListener;
import com.overdrive.rails.bundle.IRailsBundle;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Core's side of the launcher that ships inside the main app (rails extension {@link BundleContract#EXTENSION}).
 * <ul>
 *   <li><b>Install and update.</b> At daemon start, whenever the main app changes, and on request, it compares the
 *   installed launcher with the one the app carries (by the version code recorded next to it) and installs the
 *   bundled one when the launcher is missing or older: staged out of the app APK, checked against its recorded size
 *   and SHA-256, parsed and signature-verified, refused unless its signer is the main app's, then installed as the
 *   shell user. It never downgrades. Failures retry with backoff.</li>
 *   <li><b>Nothing changes for owners who never turn it on.</b> A launcher core installs fresh is turned off
 *   (pm disable-user) at once, so it has no icon and never runs until the owner turns it on in the main app. That
 *   holds for every install core makes by itself, a reinstall after a removal included; only the owner's own request
 *   to turn it on leaves a fresh install on. An update keeps the launcher as it was (pm keeps a disabled package
 *   disabled across an update for all users). While it is off, core does no periodic work for it (lv2-optin):
 *   package changes arrive as events ({@link PackageWatch}; the change counter is polled only where they can't be
 *   had) and the HOME watch sleeps.</li>
 *   <li><b>On, off and HOME.</b> Requests from the main app (or the launcher) turn it on or off, make it the default
 *   HOME, or restore the head unit as it came (its own home, the launcher off, so the bar host hands BYD's bar back).
 *   The head unit's home is never disabled, and turning the launcher off hands HOME back first, so the launcher is
 *   never the only HOME.</li>
 *   <li><b>The main app removed.</b> HOME goes back to the head unit's home and the launcher is turned off.</li>
 *   <li><b>A contributor's build (lv2-contribcore).</b> A main app that carries no launcher, signed with its own key,
 *   accepts the official launcher already installed ({@link BundleContract#SIGNER_OFFICIAL}): on, off and HOME as for
 *   its own, and nothing to install over it.</li>
 *   <li><b>Keeping HOME (lv2-fixcore).</b> Once the launcher is the default HOME, core reads the default every
 *   {@link #HOME_WATCH_MS} ms, for as long as the launcher is on, wanted as the home or a notice is out (a launcher
 *   that is off cannot be a home). When something takes HOME from it (BYD's software does, for one when a phone connects,
 *   and Android clears a third-party home that crashed) core tells the main app, which offers one tap to put it back.
 *   When the launcher keeps stopping while it is the home, the app offers its recovery screen. Core never moves HOME by
 *   itself for this: the owner chooses.</li>
 *   <li><b>After a restart (lv2-boothome).</b> The exception: the first daemon start after the head unit boots, with
 *   the launcher wanted as the home and not seen losing it before, looks at HOME at once and puts the launcher back
 *   when the head unit's own home (or nobody) has it, and the bar host holds our bar until that is done
 *   ({@link BootHome} has the rules, and what it leaves to the owner).</li>
 *   <li><b>Journal.</b> Every decision goes to {@code launcher-bundle/journal.log} in core's scratch directory.</li>
 *   <li><b>A hidden Service Mode visit.</b> HOME goes to the head unit's home and the launcher's entries off for the
 *   visit, with homeWanted kept, and come back after it ({@link LauncherVisit}); meanwhile the HOME watch, its notices,
 *   the restore windows and the requests here hold still, and core's bars are held.</li>
 * </ul>
 * One background thread does all the work, in order; binder threads only check the caller, read the package manager
 * for a status, and queue requests.
 */
public final class LauncherBundle extends IRailsBundle.Stub {
    private static final String APP = RailsContract.CORE_PACKAGE;
    private static final String LAUNCHER = BundleContract.LAUNCHER_PACKAGE;
    private static final ComponentName HOME_ALIAS = new ComponentName(LAUNCHER, BundleContract.LAUNCHER_HOME_ALIAS);
    /** The launcher's shell-only provider that turns its own HOME entry on and off. */
    private static final String HOME_ENTRY_URI = "content://" + BundleContract.LAUNCHER_HOME_AUTHORITY;

    /** The first check waits for the daemon's own start-up to settle. */
    private static final long START_DELAY_MS = 15_000;
    /** How often the package manager's change counter is read (one cheap call), where package events can't be had. */
    private static final long POLL_MS = 30_000;
    /** A package event waits this long for the rest of its burst (an update is a removal, an add and a change). */
    private static final long PACKAGE_SETTLE_MS = 1_000;
    /** After the main app changes, so a replace that is still settling reads whole. */
    private static final long APP_CHANGE_DELAY_MS = 3_000;
    /** A launcher someone else removed comes back after this, inert, rather than racing their next step. */
    private static final long REMOVED_GRACE_MS = 10 * 60_000;
    /** An update of the launcher in use as HOME waits while the car is driven. */
    private static final long DRIVING_RECHECK_MS = 2 * 60_000;
    private static final long RETRY_BASE_MS = 30_000;
    private static final long RETRY_MAX_MS = 60 * 60_000;
    /** The role controller sets the HOME preference asynchronously; wait this long for it to show. */
    private static final long HOME_SETTLE_MS = 5_000;
    /** After the head unit's home is brought forward, before the launcher behind it is turned off. */
    private static final long LEAVE_SETTLE_MS = 500;
    // lv2-fixcore: the HOME watch.
    /** How often the default HOME is read (one resolveActivity). */
    private static final long HOME_WATCH_MS = 10_000;
    /** The launcher dying this often within {@link #CRASH_WINDOW_MS} while it is the home: it keeps stopping. */
    private static final int CRASH_DEATHS = 3;
    private static final long CRASH_WINDOW_MS = 2 * 60_000;
    /** Alive this long after its last death, it is fine again. */
    private static final long CRASH_CLEAR_MS = 3 * 60_000;
    /** Deaths core causes itself (restart, reset, an install) don't count for this long. */
    private static final long OWN_STOP_GRACE_MS = 20_000;
    /** Another home must still be there this much later to count as taking HOME (a reinstall passes quicker). */
    private static final long TAKEN_CONFIRM_MS = 8_000;
    /** The launcher died: HOME is read again this soon (Android clears a crashed home's default at once). */
    private static final long DEATH_HOME_CHECK_MS = 1_500;
    /** Another home right after a death that wasn't an update: a crash cleared HOME; confirmed this much later. */
    private static final long DEATH_CONFIRM_MS = 2_000;
    /** An update of the launcher this recent makes a death and a missing HOME part of the update. */
    private static final long UPDATE_RECENT_MS = 60_000;
    private static final int NOTICE_MAX_TRIES = 6;
    // Service Mode: a hidden visit ("Hide OverDrive").
    /** This bundle's name among Service Mode's participants. */
    static final String VISIT_PARTICIPANT = "launcher";
    /** The hold a hidden visit puts on core's bar and top band. */
    static final String VISIT_HOLD = "service_visit";
    /** A visit's end heard only as core started is read again from Service Mode's saved state this often. */
    private static final long VISIT_RECHECK_MS = 10_000;
    private static final long VISIT_NO_CONTEXT_MS = 1_000;
    private static final String VISIT_REFUSAL = "paused while OverDrive is hidden by Service Mode";

    private static LauncherBundle instance;

    private final Supplier<Context> contexts;
    private final HandlerThread thread = com.overdrive.app.daemon.DaemonThreads.handlerThread("LauncherBundle",
            com.overdrive.app.daemon.DaemonThreads.Work.HOUSEKEEPING);
    private final Handler handler;
    private final BundleJournal journal = new BundleJournal(ScratchRoot.file("launcher-bundle"));
    private final BundleSource source = new BundleSource();
    private final RemoteCallbackList<IBundleListener> listeners = new RemoteCallbackList<>();

    private final Object lock = new Object();
    /** Guarded by lock; written on the bundle thread. */
    private final BundleJournal.State state;
    private int phase = BundleContract.PHASE_IDLE;
    private long nextRetryAtMs;

    // Bundle thread only.
    private Context shellContext;
    private int changeSeq = -1;
    private boolean lastInstalled;
    private boolean appGoneHandled;
    private String lastNote;
    private String lastPublished;
    private volatile boolean stopped;
    // lv2-optin: nothing periodic while the launcher is off.
    /** Package changes as events; null where they can't be had (then the change counter is polled). */
    private PackageWatch packageWatch;
    /** Packages an event named, handled together once the burst settles. */
    private boolean appEvent;
    private boolean launcherEvent;
    /** The HOME watch's next round is scheduled. */
    private boolean homeWatching;
    /** A check runs inside an owner's request to turn the launcher on: a fresh install of it may stay on. */
    private boolean installForRequest;

    // lv2-fixcore: the HOME watch (bundle thread, except homeFailing, which status() reads under lock).
    private final Runnable homeWatchTask = this::watchHome;
    /** One read of HOME between the watch's rounds: after a launcher death, and when another home awaits its confirm. */
    private final Runnable homeCheckTask = this::checkHomeSoon;
    private final long[] deaths = new long[CRASH_DEATHS];
    private int deathCount;
    private long lastDeathAt;
    private long ignoreDeathsUntil;
    /** Guarded by lock. */
    private boolean homeFailing;
    /** The notice the main app should be showing (BundleContract.NOTICE_*) and the one it last confirmed. */
    private int noticeWanted = BundleContract.NOTICE_CLEAR;
    private int noticeShown = -1;
    private String noticeWantedFor;
    /** Tries of the wanted notice the app hasn't confirmed; an app that never answers isn't asked forever. */
    private int noticeTries;
    /** When another home was first seen in the launcher's place; it counts as taken once it is still there later. */
    private long otherHomeSince;

    // lv2-boothome: putting HOME back after a restart (bundle thread, except bootPhase and homeOursSeen).
    private final long startedAt = SystemClock.elapsedRealtime();
    /** This start arms the restore ({@link BootHome#arm}). */
    private final boolean bootArmed;
    /** BootHome.NONE..FAILED; the bar host reads it through {@link #barHold}. */
    private volatile int bootPhase;
    /** The last read of HOME found the launcher (for the bar hold). */
    private volatile boolean homeOursSeen;
    private int bootRestores;
    private final Runnable bootLookTask = this::bootLook;
    // #home-key: the same window without a restart (the car woke, a Home press on our bar, P after the hand-over).
    /** When the window opened: the daemon's start for a restart, else the event's time. */
    private volatile long windowStartedAt = startedAt;
    /** Only a restart's window holds our bar; the others open with our bar already up. */
    private volatile boolean windowHoldsBar = true;
    /** What opened the window, for the journal: "after the restart", "after the car woke", … */
    private volatile String windowWhen = "after the restart";
    /** The journal's tag for the window's lines: boot-home for a restart's, home-restore for the others. */
    private volatile String windowTag = "boot-home";
    /** A home picker was on screen when another home first had HOME (bundle thread). */
    private boolean otherHomePicked;

    private final Runnable retryTask = () -> runCheck("retry", false);
    /** coldstart: the launcher and core compiled ahead of time ({@link LauncherAot}). */
    private final LauncherAot aot;
    private String aotWhy = "daemon start";
    private final Runnable aotTask = this::aotCheck;
    private final Runnable appChangedTask = () -> runCheck("main app changed", false);
    private final Runnable pollTask = this::poll;
    private final Runnable packagesSettledTask = this::packagesSettled;

    // Service Mode: a hidden visit (bundle thread, but for the participant's statics).
    private final VisitEnv visitEnv;
    private final LauncherVisit visit;
    private final Runnable visitTask = this::visitChanged;
    private final Runnable visitRecheckTask = this::visitRecheck;
    /** Service Mode's last word: a hidden visit is on or not; null before its first. */
    private static volatile Boolean visitHidden;
    /** Its words since the participant registered: the first says only what Service Mode had dispatched by then. */
    private static final AtomicInteger visitCalls = new AtomicInteger();
    /** Called on Service Mode's own thread, once at registration and then at every change. */
    private static final com.overdrive.app.server.ServiceModeParticipants.Participant VISIT =
            new com.overdrive.app.server.ServiceModeParticipants.Participant() {
                @Override
                public void onVisitChanged(boolean active, boolean hidden) {
                    onServiceVisit(hidden);
                }
            };

    private LauncherBundle(Supplier<Context> contexts) {
        this.contexts = contexts;
        this.state = journal.load();
        // Service Mode: a visit on record (core restarted mid-visit) holds from here on, before anything below runs.
        visitEnv = new VisitEnv();
        visit = new LauncherVisit(ScratchRoot.file(LauncherVisit.FILE_NAME), visitEnv);
        // lv2-fixcore: a notice from before this start may still be up; it is cleared when it no longer applies.
        noticeShown = state.homeTakenAtMs > 0 ? BundleContract.NOTICE_HOME_TAKEN : BundleContract.NOTICE_CLEAR;
        // lv2-boothome: the first start in a new boot, with the launcher wanted as the home and not seen taken, arms
        // the restore before anything else runs (the bar host asks at its first renderer).
        String boot = BootHome.bootId();
        long sinceBoot = SystemClock.elapsedRealtime();
        boolean newBoot = boot != null ? !boot.equals(state.lastBoot) : sinceBoot < BootHome.RECENT_BOOT_MS;
        bootArmed = !visit.mutes() && BootHome.arm(newBoot, sinceBoot, state.homeWanted, state.homeTakenAtMs);
        bootPhase = bootArmed ? BootHome.LOOKING : BootHome.NONE;
        aot = new LauncherAot(journal, newBoot); // coldstart
        if (boot != null && !boot.equals(state.lastBoot)) {
            state.lastBoot = boot;
            journal.save(state.copy());
        }
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    /** Starts the bundle; call after {@code RailsHost.start()}. Returns at once; never throws. */
    public static synchronized void start() {
        if (instance != null) return;
        try {
            LauncherBundle b = new LauncherBundle(com.overdrive.app.daemon.CameraDaemon::getAppContext);
            b.begin();
            instance = b;
            if (accOnBeforeStart) { // #home-key: the car's first ACC state came before the bundle was up
                accOnBeforeStart = false;
                onAccOn();
            }
        } catch (Throwable t) {
            com.overdrive.app.logging.DaemonLogger.getInstance("LauncherBundle").warn("bundle unavailable: " + t);
        }
        // Service Mode: told at once of a visit in progress, then of every change (even without the bundle, which
        // leaves the bars alone to hold).
        visitCalls.set(0);
        com.overdrive.app.server.ServiceModeParticipants.register(VISIT_PARTICIPANT, VISIT);
    }

    /** Withdraws the extension and ends the thread (daemon shutdown). An install in flight finishes or is dropped. */
    public static synchronized void stop() {
        com.overdrive.app.server.ServiceModeParticipants.unregister(VISIT_PARTICIPANT);
        LauncherBundle b = instance;
        instance = null;
        if (b == null) return;
        b.stopped = true;
        RailsExtensions.unregister(BundleContract.EXTENSION, b);
        PackageWatch w = b.packageWatch;
        if (w != null) w.stop();
        b.handler.removeCallbacksAndMessages(null);
        b.listeners.kill();
        b.thread.quitSafely();
    }

    private void begin() {
        // Load what the main-app-removed path runs now, while the app's APK is certainly still there.
        for (Class<?> c : new Class<?>[] {HomeRole.class, BundleInstaller.class, ShellCmd.class, BundleSource.class,
                Facts.class, Outcome.class}) {
            c.getName();
        }
        journal.write("start", "core " + com.overdrive.app.BuildConfig.VERSION_NAME + ", user " + userId());
        RailsExtensions.register(BundleContract.EXTENSION, this);
        if (bootArmed) {
            // lv2-boothome
            journal.write("boot-home", "first start since the head unit booted " + startedAt / 1000 + " s ago, with the "
                    + "launcher wanted as the home: HOME is read now (the bar waits for it) and kept for "
                    + BootHome.WINDOW_MS / 60_000 + " min");
            handler.postDelayed(bootLookTask, BootHome.FIRST_LOOK_MS);
        }
        handler.postDelayed(() -> runCheck("daemon start", false), START_DELAY_MS);
        handler.postDelayed(aotTask, LauncherAot.START_DELAY_MS); // coldstart: once the boot's rush is over
        handler.post(this::watchPackages); // lv2-optin: events, or the poll where there are none
        // lv2-fixcore; lv2-optin: its first round decides whether it keeps going (not while the launcher is off).
        homeWatching = true;
        handler.postDelayed(homeWatchTask, START_DELAY_MS);
    }

    /**
     * lv2-optin: package changes as they happen, through the shell's LauncherApps listener. Where that can't be had
     * (it is refused, or the head unit's front user isn't the daemon's), the change counter is polled as before.
     */
    private void watchPackages() {
        if (stopped) return;
        Context ctx = context();
        if (ctx == null) {
            handler.postDelayed(this::watchPackages, 10_000);
            return;
        }
        String why;
        if (userId() != myUserId()) {
            why = "the head unit's user " + userId() + " isn't core's " + myUserId();
        } else {
            PackageWatch w = new PackageWatch(handler, this::onPackage, APP, LAUNCHER);
            why = w.start(shell(ctx));
            if (why == null) packageWatch = w;
        }
        if (why == null) {
            journal.write("package-watch", "package changes arrive as events; nothing is polled");
            return;
        }
        journal.write("package-watch-unavailable", why + "; the change counter is read every " + POLL_MS / 1000 + " s");
        handler.postDelayed(pollTask, START_DELAY_MS + POLL_MS);
    }

    // ── Binder (any binder thread) ───────────────────────────────────────────────────────────────────────────────

    @Override
    public int version() {
        if (!RailsExtensions.callerAllowed("bundle.version")) return 0;
        return BundleContract.VERSION;
    }

    @Override
    public BundleStatus status() {
        if (!RailsExtensions.callerAllowed("bundle.status")) return null;
        Context ctx = context();
        return ctx == null ? unavailableStatus() : status(read(ctx));
    }

    @Override
    public void request(int action, IBundleListener listener) {
        if (!RailsExtensions.callerAllowed("bundle.request")) {
            answer(listener, action, BundleContract.RESULT_REFUSED, "caller not signed like the main app", null);
            return;
        }
        if (stopped) {
            answer(listener, action, BundleContract.RESULT_UNAVAILABLE, "core is stopping", null);
            return;
        }
        handler.post(() -> act(action, listener));
    }

    @Override
    public void addListener(IBundleListener listener) {
        if (listener == null || !RailsExtensions.callerAllowed("bundle.listen")) return;
        listeners.register(listener);
        handler.post(() -> {
            Context ctx = context();
            BundleStatus s = ctx == null ? unavailableStatus() : status(read(ctx));
            try {
                listener.onStatus(s);
            } catch (RemoteException gone) {
                listeners.unregister(listener);
            }
        });
    }

    @Override
    public void removeListener(IBundleListener listener) {
        if (listener == null || !RailsExtensions.callerAllowed("bundle.listen")) return;
        listeners.unregister(listener);
    }

    // ── Facts: one read of the package manager (any thread) ──────────────────────────────────────────────────────

    private static final class Facts {
        boolean appInstalled;
        String appApk;
        long appUpdatedAt;
        Signature[] appSigners;
        BundleSource.Info bundle;
        String bundleError;
        boolean installed;
        long versionCode;
        String versionName;
        /** The installed launcher's base APK, for telling a same-version rebuild apart. */
        String apkPath;
        Signature[] signers;
        int signer = BundleContract.SIGNER_UNKNOWN;
        boolean enabled;
        boolean homeEligible;
        ComponentName home;
        ComponentName stock;

        boolean launcherIsHome() {
            return home != null && LAUNCHER.equals(home.getPackageName());
        }
    }

    @SuppressWarnings("deprecation")
    private Facts read(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        Facts f = new Facts();
        try {
            ApplicationInfo ai = pm.getApplicationInfo(APP, 0);
            f.appInstalled = true;
            f.appApk = ai.sourceDir;
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            f.appInstalled = false;
        }
        if (f.appInstalled) {
            try {
                f.appUpdatedAt = pm.getPackageInfo(APP, 0).lastUpdateTime;
            } catch (PackageManager.NameNotFoundException | RuntimeException racing) {
                f.appUpdatedAt = 0;
            }
            f.appSigners = BundleSource.installedSigners(pm, APP);
            try {
                if (f.appApk != null) f.bundle = source.read(f.appApk);
            } catch (IOException | RuntimeException e) {
                f.bundleError = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
        }
        try {
            PackageInfo pi = pm.getPackageInfo(LAUNCHER, PackageManager.GET_SIGNATURES);
            f.installed = true;
            f.versionCode = pi.getLongVersionCode();
            f.versionName = pi.versionName;
            f.apkPath = pi.applicationInfo != null ? pi.applicationInfo.sourceDir : null;
            f.signers = pi.signatures;
            f.enabled = pi.applicationInfo != null && pi.applicationInfo.enabled;
            f.homeEligible = pm.getComponentEnabledSetting(HOME_ALIAS) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            f.installed = false;
        }
        if (f.installed && f.appSigners != null) {
            boolean same = BundleSource.sameSigners(f.signers, f.appSigners);
            // lv2-contribcore: only a main app that carries no launcher reads the official certificate.
            boolean carries = f.bundle != null || f.bundleError != null;
            f.signer = LauncherSigner.of(same, carries, !same && !carries
                    && RailsSigners.only(RailsSigners.current(pm, LAUNCHER), RailsSigners.OFFICIAL_SHA256));
        }
        f.home = HomeRole.current(pm);
        List<ComponentName> stock = HomeRole.stockHomes(pm, previousHome());
        f.stock = stock.isEmpty() ? null : stock.get(0);
        return f;
    }

    private BundleStatus status(Facts f) {
        BundleStatus s = new BundleStatus();
        s.coreVersion = BundleContract.VERSION;
        synchronized (lock) {
            s.phase = phase;
            s.everOn = state.everOn; // lv2-optin
            s.installedByCore = state.installedByCore;
            s.lastAction = state.lastAction;
            s.lastResult = state.lastResult;
            s.lastDetail = state.lastDetail;
            s.lastAtMs = state.lastAtMs;
            s.failures = state.failures;
            s.nextRetryAtMs = phase == BundleContract.PHASE_RETRY_WAIT ? nextRetryAtMs : 0;
            // lv2-fixcore: the HOME watch.
            s.homeWanted = Boolean.TRUE.equals(state.homeWanted);
            s.homeTaken = state.homeTakenAtMs > 0;
            s.homeTakenBy = state.homeTakenBy;
            s.homeTakenAtMs = state.homeTakenAtMs;
            s.homeFailing = homeFailing;
        }
        s.bundled = f.bundle != null;
        if (f.bundle != null) {
            s.bundledVersionCode = f.bundle.versionCode;
            s.bundledVersionName = f.bundle.versionName;
        }
        s.installed = f.installed;
        if (f.installed) {
            s.installedVersionCode = f.versionCode;
            s.installedVersionName = f.versionName;
            s.installedSigner = f.signer;
            s.enabled = f.enabled;
            s.homeEligible = f.homeEligible;
        }
        s.defaultHome = f.launcherIsHome();
        s.homePackage = f.home != null ? f.home.getPackageName() : null;
        s.stockHomePackage = f.stock != null ? f.stock.getPackageName() : null;
        s.driving = driving(); // lv2-optin: the main app's invitation waits while the car is driven
        return s;
    }

    private BundleStatus unavailableStatus() {
        BundleStatus s = new BundleStatus();
        s.coreVersion = BundleContract.VERSION;
        s.lastResult = BundleContract.RESULT_UNAVAILABLE;
        s.lastDetail = "core has no context yet";
        return s;
    }

    // ── Checks (bundle thread) ───────────────────────────────────────────────────────────────────────────────────

    /** A RESULT_* with its detail. */
    private static final class Outcome {
        final int result;
        final String detail;

        Outcome(int result, String detail) {
            this.result = result;
            this.detail = detail;
        }
    }

    private Outcome runCheck(String why, boolean forced) {
        if (stopped) return new Outcome(BundleContract.RESULT_UNAVAILABLE, "core is stopping");
        handler.removeCallbacks(retryTask);
        Context ctx = context();
        if (ctx == null) {
            handler.postDelayed(() -> runCheck(why, forced), 10_000);
            return new Outcome(BundleContract.RESULT_UNAVAILABLE, "core has no context yet");
        }
        journal.write("check", why + (forced ? " (forced)" : ""));
        int before;
        synchronized (lock) {
            before = phase;
            phase = BundleContract.PHASE_CHECKING;
        }
        Outcome o;
        try {
            o = reconcile(ctx, read(ctx), why, forced);
        } catch (Throwable t) {
            o = new Outcome(BundleContract.RESULT_FAILED, "check crashed: " + t);
            journal.write("check-crashed", t.toString());
        }
        synchronized (lock) {
            // A check inside a request (turning on a launcher not installed yet) leaves the request working.
            if (phase != BundleContract.PHASE_RETRY_WAIT) {
                phase = before == BundleContract.PHASE_WORKING ? BundleContract.PHASE_WORKING : BundleContract.PHASE_IDLE;
            }
        }
        publish(ctx);
        return o;
    }

    private Outcome reconcile(Context ctx, Facts f, String why, boolean forced) {
        lastInstalled = f.installed;
        if (!f.appInstalled) {
            onAppGone(ctx, f);
            return new Outcome(BundleContract.RESULT_NO_BUNDLE, "the main app is not installed");
        }
        appGoneHandled = false;
        if (f.bundle == null) {
            // lv2-contribcore: nothing to install, and an official launcher already there is managed as ours.
            if (f.installed) setSignerOk(LauncherSigner.accepted(f.signer));
            note("no-bundle", f.bundleError != null ? "the bundle is unreadable: " + f.bundleError
                    : "the main app carries no launcher (" + why + ")"
                    + (f.installed && f.signer == BundleContract.SIGNER_OFFICIAL
                    ? "; the official launcher " + f.versionCode + " is installed and accepted" : ""));
            return new Outcome(BundleContract.RESULT_NO_BUNDLE, "the main app carries no launcher");
        }
        if (f.installed) {
            if (f.signer == BundleContract.SIGNER_FOREIGN) {
                setSignerOk(false);
                note("refused-installed", "the installed launcher " + f.versionCode + " is signed "
                        + BundleSource.fingerprint(f.signers) + ", the main app " + BundleSource.fingerprint(f.appSigners)
                        + "; core leaves it alone");
                return new Outcome(BundleContract.RESULT_FOREIGN, "the installed launcher is signed by someone else");
            }
            setSignerOk(f.signer == BundleContract.SIGNER_MATCH);
            if (f.versionCode >= f.bundle.versionCode) {
                clearFailures();
                if (f.versionCode > f.bundle.versionCode) {
                    note("newer-installed", "installed " + f.versionCode + ", bundled " + f.bundle.versionCode
                            + "; core never downgrades");
                    return new Outcome(BundleContract.RESULT_NEWER_INSTALLED, "the installed launcher is newer");
                }
                // Same version code: still a different build when the bytes differ (development builds and a
                // forgotten version bump). Reinstalling the same version code is not a downgrade.
                String installedSha = BundleSource.sha256OfFile(f.apkPath);
                if (installedSha == null || installedSha.equals(f.bundle.sha256)) {
                    note("up-to-date", "launcher " + f.versionCode + " (" + f.versionName + ") as bundled");
                    return new Outcome(BundleContract.RESULT_OK, "up to date");
                }
                note("same-version-rebuild", "installed and bundled are both " + f.versionCode + " but differ (sha256 "
                        + installedSha.substring(0, 12) + "… vs " + f.bundle.sha256.substring(0, 12) + "…); reinstalling");
            }
        }
        if (!forced && refusedBefore(f)) {
            return new Outcome(BundleContract.RESULT_FAILED, "this bundle was refused before; see the journal");
        }
        long removedAt = removedAtMs();
        if (!forced && !f.installed && removedAt > 0) {
            long wait = removedAt + REMOVED_GRACE_MS - System.currentTimeMillis();
            if (wait > 0) {
                handler.removeCallbacks(retryTask);
                handler.postDelayed(retryTask, Math.min(wait, REMOVED_GRACE_MS));
                note("reinstall-waits", "the launcher was removed; reinstalling in " + (wait / 1000) + " s");
                return new Outcome(BundleContract.RESULT_NOT_INSTALLED, "reinstalling shortly");
            }
        }
        if (!forced && f.installed && f.launcherIsHome() && driving()) {
            handler.removeCallbacks(retryTask);
            handler.postDelayed(retryTask, DRIVING_RECHECK_MS);
            note("update-waits", "the launcher is the home and the car is being driven; checking again in "
                    + DRIVING_RECHECK_MS / 1000 + " s");
            return new Outcome(BundleContract.RESULT_OK, "update waits until the car is parked");
        }
        return install(ctx, f, why);
    }

    /** Installs or updates from the bundle; the outcome is kept as the last action's, so the app can show it. */
    private Outcome install(Context ctx, Facts f, String why) {
        Outcome o = installOnce(ctx, f, why);
        record(BundleContract.ACTION_CHECK, o);
        return o;
    }

    @SuppressWarnings("deprecation")
    private Outcome installOnce(Context ctx, Facts f, String why) {
        BundleSource.Info b = f.bundle;
        boolean fresh = !f.installed;
        setPhase(BundleContract.PHASE_INSTALLING);
        publish(ctx);
        journal.write("install-begin", (fresh ? "installing " : "updating " + f.versionCode + " to ") + b
                + " (" + why + ")");
        File staged = new File(journal.dir(), "staged.apk");
        long t0 = SystemClock.elapsedRealtime();
        try {
            BundleSource.stage(f.appApk, b, staged);
            PackageInfo archive = BundleSource.archive(ctx.getPackageManager(), staged);
            if (archive == null) {
                return refuse(f, BundleContract.RESULT_FAILED, "the bundled APK does not parse or its signature does not verify");
            }
            if (!LAUNCHER.equals(archive.packageName)) {
                return refuse(f, BundleContract.RESULT_FAILED, "the bundled APK is " + archive.packageName + ", not the launcher");
            }
            if (archive.getLongVersionCode() != b.versionCode) {
                return refuse(f, BundleContract.RESULT_FAILED, "the bundled APK is version " + archive.getLongVersionCode()
                        + ", described as " + b.versionCode);
            }
            if (!BundleSource.sameSigners(archive.signatures, f.appSigners)) {
                return refuse(f, BundleContract.RESULT_FOREIGN, "the bundled APK is signed "
                        + BundleSource.fingerprint(archive.signatures) + ", the main app "
                        + BundleSource.fingerprint(f.appSigners));
            }
            journal.write("verified", "SHA-256 and size as described; signer "
                    + BundleSource.fingerprint(archive.signatures) + " is the main app's ("
                    + (SystemClock.elapsedRealtime() - t0) + " ms)");
            BundleInstaller.Outcome o = BundleInstaller.install(shell(ctx), staged, b.size);
            Facts after = read(ctx);
            boolean landed = after.installed && after.versionCode >= b.versionCode
                    && after.signer == BundleContract.SIGNER_MATCH;
            if (o.ok || landed) {
                synchronized (lock) {
                    state.failures = 0;
                    state.removedAtMs = 0;
                    state.signerOk = true;
                    state.refusedSha = null;
                    state.refusedAppUpdate = 0;
                    if (fresh) state.installedByCore = true;
                }
                saveState();
                journal.write("installed", "launcher " + b.versionCode + " (" + b.versionName + ") via " + o.how
                        + " in " + (SystemClock.elapsedRealtime() - t0) + " ms: " + o.detail);
                ignoreOwnStops(); // lv2-fixcore: the update ended the launcher's process
                settleEnabled(ctx, fresh, f.enabled, after);
                lastInstalled = true;
                aotSoon(fresh ? "launcher installed" : "launcher updated"); // coldstart
                return new Outcome(BundleContract.RESULT_OK, (fresh ? "installed " : "updated to ") + b.versionName);
            }
            if (o.permanent) return refuse(f, BundleContract.RESULT_FAILED, o.how + ": " + o.detail);
            return retryLater(o.how + ": " + o.detail);
        } catch (BundleSource.Mismatch m) {
            return refuse(f, BundleContract.RESULT_FAILED, m.getMessage());
        } catch (IOException | RuntimeException e) {
            return retryLater("staging failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            //noinspection ResultOfMethodCallIgnored
            staged.delete();
            synchronized (lock) {
                if (phase == BundleContract.PHASE_INSTALLING) phase = BundleContract.PHASE_IDLE;
            }
        }
    }

    /**
     * After an install: a launcher core installed fresh stays off until the owner turns it on; an update leaves the
     * enabled state as it was (an install for one user would re-enable a disabled package).
     *
     * <p>lv2-optin: every fresh install core makes by itself stays off, a reinstall after a removal too, whatever was
     * wanted before it went: only the owner's request that needed the install (turning it on) leaves it on. Nothing
     * from before such an install applies, so it is not wanted as the home either. Off is verified, and tried once more
     * through pm itself.
     */
    private void settleEnabled(Context ctx, boolean fresh, boolean wasEnabled, Facts after) {
        Boolean want = wantOn();
        boolean keepOff = fresh ? !(installForRequest && Boolean.TRUE.equals(want)) : !wasEnabled;
        if (keepOff && after.enabled) {
            String how = setPackageEnabled(ctx, false);
            boolean off = !launcherOn(ctx.getPackageManager());
            if (!off) {
                ShellCmd.Result r = ShellCmd.run(30_000, "/system/bin/pm", "disable-user", "--user", "" + userId(),
                        LAUNCHER);
                how += "; pm again: " + r.brief();
                off = !launcherOn(ctx.getPackageManager());
            }
            journal.write(off ? "kept-off" : "keep-off-failed", (fresh ? "a fresh install stays off until it is "
                    + "turned on in the main app" : "it was off before the update") + " (" + how + ")");
        } else if (!keepOff && !after.enabled) {
            String how = setPackageEnabled(ctx, true);
            journal.write("kept-on", "turned on in the main app before (" + how + ")");
        }
        if (fresh && keepOff) {
            if (Boolean.TRUE.equals(want)) setWantOn(false);
            if (Boolean.TRUE.equals(homeWanted())) setHomeWanted(false, "a fresh install of the launcher stays off");
        }
    }

    private Outcome refuse(Facts f, int result, String why) {
        BundleSource.Info b = f.bundle;
        synchronized (lock) {
            state.refusedSha = b.sha256;
            state.refusedAppUpdate = f.appUpdatedAt;
            state.failures = 0;
            phase = BundleContract.PHASE_IDLE;
        }
        saveState();
        journal.write("refused-bundle", why + "; not installed, and not tried again until the main app changes");
        return new Outcome(result, why);
    }

    private Outcome retryLater(String why) {
        long delay;
        int failures;
        synchronized (lock) {
            failures = ++state.failures;
            delay = Math.min(RETRY_MAX_MS, RETRY_BASE_MS << Math.min(failures - 1, 7));
            nextRetryAtMs = System.currentTimeMillis() + delay;
            phase = BundleContract.PHASE_RETRY_WAIT;
        }
        saveState();
        handler.removeCallbacks(retryTask);
        handler.postDelayed(retryTask, delay);
        journal.write("install-failed", why + "; try " + (failures + 1) + " in " + delay / 1000 + " s");
        return new Outcome(BundleContract.RESULT_FAILED, why);
    }

    // ── Requests (bundle thread) ─────────────────────────────────────────────────────────────────────────────────

    private void act(int action, IBundleListener listener) {
        if (stopped) return;
        if (action != BundleContract.ACTION_CHECK && visit.refuses()) {
            // Service Mode: HOME and the launcher stay as a hidden visit set them until it is over (homeWanted too).
            journal.write("request-paused", BundleContract.actionName(action) + ": " + VISIT_REFUSAL);
            Context c = context();
            answer(listener, action, BundleContract.RESULT_UNAVAILABLE, VISIT_REFUSAL,
                    c == null ? unavailableStatus() : status(read(c)));
            return;
        }
        Context ctx = context();
        Outcome o;
        if (ctx == null) {
            o = new Outcome(BundleContract.RESULT_UNAVAILABLE, "core has no context yet");
        } else {
            journal.write("request", BundleContract.actionName(action));
            if (action != BundleContract.ACTION_CHECK) setPhase(BundleContract.PHASE_WORKING);
            try {
                switch (action) {
                    case BundleContract.ACTION_CHECK: o = runCheck("requested", true); break;
                    case BundleContract.ACTION_ENABLE: o = enable(ctx); break;
                    case BundleContract.ACTION_DISABLE: o = disable(ctx); break;
                    case BundleContract.ACTION_MAKE_DEFAULT: o = makeDefault(ctx); break;
                    case BundleContract.ACTION_RESTORE_HOME: o = restoreStock(ctx); break;
                    // lv2-fixcore: keeping HOME, and recovery.
                    case BundleContract.ACTION_PREPARE_DEFAULT: o = prepareDefault(ctx); break;
                    case BundleContract.ACTION_RESTART_LAUNCHER: o = restartLauncher(ctx); break;
                    case BundleContract.ACTION_RESET_LAUNCHER: o = resetLauncher(ctx); break;
                    case BundleContract.ACTION_KEEP_CURRENT_HOME: o = keepCurrentHome(ctx); break;
                    default: o = new Outcome(BundleContract.RESULT_INVALID, "unknown action " + action);
                }
            } catch (Throwable t) {
                o = new Outcome(BundleContract.RESULT_FAILED, t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            synchronized (lock) {
                if (phase == BundleContract.PHASE_WORKING) phase = BundleContract.PHASE_IDLE;
            }
        }
        record(action, o);
        journal.write("result", BundleContract.actionName(action) + ": " + BundleContract.resultName(o.result)
                + " (" + o.detail + ")");
        if (ctx != null) {
            watchHomeNow(ctx); // lv2-fixcore: what the action did to HOME, at once
            ensureHomeWatch(ctx); // lv2-optin: turned on, the watch runs again
        }
        // lv2-optin: the bar host follows the launcher being turned on or off (its package events can't reach it).
        com.overdrive.app.rails.bar.BarHost.onLauncherPackageChanged();
        BundleStatus s = ctx == null ? unavailableStatus() : status(read(ctx));
        answer(listener, action, o.result, o.detail, s);
        publish(s);
    }

    /** Makes sure the launcher is installed for a request that needs it; null when it is (or now is). */
    private Outcome needInstalled(Context ctx) {
        Facts f = read(ctx);
        if (f.installed) return null;
        Outcome c;
        installForRequest = true; // lv2-optin: the owner is turning it on; the install may stay on
        try {
            c = runCheck("needed for a request", true);
        } finally {
            installForRequest = false;
        }
        return read(ctx).installed ? null
                : new Outcome(c.result == BundleContract.RESULT_OK ? BundleContract.RESULT_NOT_INSTALLED : c.result,
                        "the launcher is not installed: " + c.detail);
    }

    private Outcome enable(Context ctx) {
        setWantOn(true);
        Outcome missing = needInstalled(ctx);
        if (missing != null) return missing;
        Facts f = read(ctx);
        if (!LauncherSigner.accepted(f.signer)) return foreign();
        if (f.enabled) {
            markOn("turned on in the main app");
            return new Outcome(BundleContract.RESULT_OK, "already on");
        }
        String how = setPackageEnabled(ctx, true);
        boolean on = read(ctx).enabled;
        if (on) markOn("turned on in the main app");
        journal.write(on ? "enabled" : "enable-failed", how);
        if (on) aotSoon("turned on"); // coldstart
        return on ? new Outcome(BundleContract.RESULT_OK, "turned on")
                : new Outcome(BundleContract.RESULT_FAILED, "still off: " + how);
    }

    /**
     * Turns the launcher off: HOME goes back to the head unit's home first, then pm disable-user, which also ends the
     * launcher's process, so the bar host hands BYD's bar back (it brings our bar down when the launcher is disabled).
     */
    private Outcome disable(Context ctx) {
        Facts f = read(ctx);
        if (!f.installed) {
            setWantOn(false);
            return new Outcome(BundleContract.RESULT_OK, "not installed");
        }
        if (!LauncherSigner.accepted(f.signer)) return foreign();
        setHomeWanted(false, "the launcher is turned off"); // lv2-fixcore
        String home = "";
        if (f.launcherIsHome() || f.homeEligible) {
            Outcome h = handBackHome(ctx, f, "turning the launcher off");
            if (h.result != BundleContract.RESULT_OK) return h;
            home = h.detail + "; ";
        }
        setWantOn(false);
        if (!read(ctx).enabled) return new Outcome(BundleContract.RESULT_OK, home + "already off");
        leaveLauncher(ctx);
        String how = setPackageEnabled(ctx, false);
        boolean off = !read(ctx).enabled;
        journal.write(off ? "disabled" : "disable-failed", how);
        return off ? new Outcome(BundleContract.RESULT_OK, home + "turned off")
                : new Outcome(BundleContract.RESULT_FAILED, "still on: " + how);
    }

    /**
     * Restore BYD home: the head unit as it came. HOME goes to its own home and the launcher is turned off. The
     * launcher's system bar is the launcher's for as long as it runs, so the car only has BYD's own bar back once the
     * launcher is off; the bar host restores it then. Make default home turns the launcher on again.
     */
    private Outcome restoreStock(Context ctx) {
        Facts f = read(ctx);
        setHomeWanted(false, "BYD home restored"); // lv2-fixcore
        clearFailing("BYD home restored");
        Outcome home = handBackHome(ctx, f, "restore requested");
        if (home.result != BundleContract.RESULT_OK) return home;
        if (!f.installed || !LauncherSigner.accepted(f.signer)) return home;
        Outcome off = disable(ctx);
        return off.result == BundleContract.RESULT_OK
                ? new Outcome(BundleContract.RESULT_OK, home.detail + "; " + off.detail) : off;
    }

    private Outcome makeDefault(Context ctx) {
        setWantOn(true);
        Outcome missing = needInstalled(ctx);
        if (missing != null) return missing;
        Facts f = read(ctx);
        if (!LauncherSigner.accepted(f.signer)) return foreign();
        if (f.launcherIsHome() && f.enabled && f.homeEligible) return new Outcome(BundleContract.RESULT_OK, "already the home");
        StringBuilder how = new StringBuilder();
        if (!f.enabled) how.append("on: ").append(setPackageEnabled(ctx, true)).append("; ");
        if (!f.homeEligible) how.append("home entry: ").append(setAliasEnabled(ctx, true)).append("; ");
        ComponentName before = f.home != null && !f.launcherIsHome() ? f.home : f.stock;
        if (before != null) setPreviousHome(before.flattenToString());
        try {
            how.append(HomeRole.set(ctx, userId(), HOME_ALIAS));
        } catch (Exception e) {
            journal.write("make-default-failed", how + e.getMessage());
            return new Outcome(BundleContract.RESULT_FAILED, e.getMessage());
        }
        boolean home = awaitHome(ctx, true);
        if (home) setHomeWanted(true, "made the default home"); // lv2-fixcore
        if (home || read(ctx).enabled) markOn("made the default home in the main app");
        journal.write(home ? "made-default" : "make-default-unconfirmed", how + "; replaced "
                + (before == null ? "nothing" : before.flattenToString()) + "; role holders "
                + HomeRole.roleHolders(ctx, userId()));
        return home ? new Outcome(BundleContract.RESULT_OK, "the launcher is the home (" + how + ")")
                : new Outcome(BundleContract.RESULT_FAILED, "Android did not take the launcher as the home (" + how + ")");
    }

    /** Hands HOME to the head unit's home and takes the launcher out of the HOME candidates. */
    private Outcome handBackHome(Context ctx, Facts f, String why) {
        ComponentName target = f.stock;
        // With the main app gone its signer cannot be read; the last verdict on the launcher stands.
        boolean ours = f.installed && (LauncherSigner.accepted(f.signer)
                || f.signer == BundleContract.SIGNER_UNKNOWN && signerOk());
        if (target == null) {
            if (f.installed && (f.homeEligible || f.launcherIsHome())) {
                journal.write("restore-refused", "no other home is installed, so the launcher stays the home (" + why + ")");
                return new Outcome(BundleContract.RESULT_NO_STOCK_HOME, "no other home is installed");
            }
            return new Outcome(BundleContract.RESULT_OK, "nothing to restore");
        }
        StringBuilder how = new StringBuilder();
        boolean already = f.home != null && f.home.getPackageName().equals(target.getPackageName());
        if (!already) {
            try {
                how.append(HomeRole.set(ctx, userId(), target));
            } catch (Exception e) {
                how.append(e.getMessage());
            }
        }
        if (ours && f.homeEligible) how.append(how.length() > 0 ? "; " : "").append("home entry off: ").append(setAliasEnabled(ctx, false));
        boolean back = awaitHome(ctx, false);
        Facts now = read(ctx);
        journal.write(back ? "home-restored" : "restore-unconfirmed", target.flattenToString() + " (" + why + "): " + how
                + "; home now " + (now.home == null ? "unset" : now.home.flattenToString()));
        return back ? new Outcome(BundleContract.RESULT_OK, "home is " + target.getPackageName())
                : new Outcome(BundleContract.RESULT_FAILED, "the launcher is still the home (" + how + ")");
    }

    /** The main app is gone: leave the car on its own home, with the launcher off. Once per removal. */
    private void onAppGone(Context ctx, Facts f) {
        if (appGoneHandled) return;
        appGoneHandled = true;
        boolean ours = f.installed && signerOk();
        journal.write("main-app-removed", f.installed ? "launcher " + f.versionCode + (ours ? "" : " (not ours)") : "no launcher");
        setHomeWanted(false, "the main app was removed"); // lv2-fixcore
        if (!ours) return;
        if (f.launcherIsHome() || f.homeEligible) {
            Outcome home = handBackHome(ctx, f, "the main app was removed");
            if (home.result == BundleContract.RESULT_NO_STOCK_HOME) return;
        }
        setWantOn(false);
        if (read(ctx).enabled) {
            leaveLauncher(ctx);
            journal.write("disabled", "the main app was removed: " + setPackageEnabled(ctx, false));
        }
    }

    private Outcome foreign() {
        return new Outcome(BundleContract.RESULT_FOREIGN, "the installed launcher is signed by someone else");
    }

    // ── lv2-fixcore: keeping HOME, and recovery (bundle thread) ──────────────────────────────────────────────────

    /**
     * Turns the launcher and its HOME entry on, without moving HOME: the launcher may then ask Android for the HOME role
     * (Android's own dialog); ACTION_MAKE_DEFAULT stays the fallback.
     */
    private Outcome prepareDefault(Context ctx) {
        setWantOn(true);
        Outcome missing = needInstalled(ctx);
        if (missing != null) return missing;
        Facts f = read(ctx);
        if (!LauncherSigner.accepted(f.signer)) return foreign();
        StringBuilder how = new StringBuilder();
        if (!f.enabled) how.append("on: ").append(setPackageEnabled(ctx, true)).append("; ");
        if (!f.homeEligible) how.append("home entry: ").append(setAliasEnabled(ctx, true)).append("; ");
        Facts now = read(ctx);
        ComponentName before = f.home != null && !f.launcherIsHome() ? f.home : f.stock;
        if (before != null && !f.launcherIsHome()) setPreviousHome(before.flattenToString());
        boolean ready = now.enabled && now.homeEligible;
        if (now.enabled) markOn("turned on to be the home in the main app");
        journal.write(ready ? "prepared-default" : "prepare-default-failed", how.length() == 0 ? "already ready" : how.toString());
        return ready ? new Outcome(BundleContract.RESULT_OK, "the launcher can be picked as the home")
                : new Outcome(BundleContract.RESULT_FAILED, "the launcher is not ready to be the home (" + how + ")");
    }

    /** Stops the launcher and presses Home: whatever the default home is comes up again, the launcher when it is. */
    private Outcome restartLauncher(Context ctx) {
        Facts f = read(ctx);
        if (!f.installed) return new Outcome(BundleContract.RESULT_NOT_INSTALLED, "the launcher is not installed");
        if (!LauncherSigner.accepted(f.signer)) return foreign();
        ignoreOwnStops();
        clearFailing("restart requested");
        ShellCmd.Result stop = ShellCmd.run(15_000, "/system/bin/am", "force-stop", "--user", "" + userId(), LAUNCHER);
        SystemClock.sleep(LEAVE_SETTLE_MS);
        ShellCmd.Result start = pressHome();
        journal.write("restarted", "force-stop: " + stop.brief() + "; home: " + start.brief());
        return stop.ok() ? new Outcome(BundleContract.RESULT_OK, "restarted")
                : new Outcome(BundleContract.RESULT_FAILED, "force-stop: " + stop.brief());
    }

    /**
     * Clears the launcher's data (its layouts, settings and runtime permissions) and starts it fresh: what core manages
     * (on, the HOME entry, the default HOME when it had it) is put back, then Home is pressed.
     */
    private Outcome resetLauncher(Context ctx) {
        Facts f = read(ctx);
        if (!f.installed) return new Outcome(BundleContract.RESULT_NOT_INSTALLED, "the launcher is not installed");
        if (!LauncherSigner.accepted(f.signer)) return foreign();
        boolean wasHome = f.launcherIsHome() || Boolean.TRUE.equals(homeWanted());
        ignoreOwnStops();
        clearFailing("reset requested");
        ShellCmd.Result clear = ShellCmd.run(60_000, "/system/bin/pm", "clear", "--user", "" + userId(), LAUNCHER);
        boolean cleared = clear.ok() && clear.out.contains("Success");
        StringBuilder how = new StringBuilder("pm clear: ").append(clear.brief());
        Facts after = read(ctx);
        if (f.enabled && !after.enabled) how.append("; on: ").append(setPackageEnabled(ctx, true));
        if (f.homeEligible && !after.homeEligible) how.append("; home entry: ").append(setAliasEnabled(ctx, true));
        if (wasHome && !read(ctx).launcherIsHome()) {
            try {
                how.append("; home: ").append(HomeRole.set(ctx, userId(), HOME_ALIAS));
                how.append(awaitHome(ctx, true) ? " (confirmed)" : " (not confirmed)");
            } catch (Exception e) {
                how.append("; home: ").append(e.getMessage());
            }
        }
        ShellCmd.Result start = pressHome();
        how.append("; home pressed: ").append(start.brief());
        journal.write(cleared ? "reset" : "reset-failed", how.toString());
        return cleared ? new Outcome(BundleContract.RESULT_OK, "reset")
                : new Outcome(BundleContract.RESULT_FAILED, how.toString());
    }

    /** The owner keeps the home that took over: no more offers to put the launcher back until it is the home again. */
    private Outcome keepCurrentHome(Context ctx) {
        setHomeWanted(false, "the owner keeps the current home");
        clearFailing("the owner keeps the current home");
        return new Outcome(BundleContract.RESULT_OK, "kept the current home");
    }

    /** {@code am start} of the HOME intent, as the shell: a Home press. */
    private ShellCmd.Result pressHome() {
        return ShellCmd.run(15_000, "/system/bin/am", "start", "--user", "" + userId(),
                "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME");
    }

    /**
     * The rails' notice that one of their clients (the launcher's among them) went: {@code why} "died" is its binder's
     * death; "send failed" usually comes first for a client at feed rates, and is a death when its process is gone.
     * Any thread.
     */
    public static void onRailsClientGone(int uid, int pid, String why) {
        LauncherBundle b = instance;
        if (b == null || b.stopped) return;
        boolean died = "died".equals(why);
        if (!died && !"send failed".equals(why)) return;
        long at = SystemClock.elapsedRealtime();
        // A process that just died can linger a moment as a zombie: look once it has been reaped.
        b.handler.postDelayed(() -> {
            if (died || !processAlive(pid)) b.onClientDied(uid, at);
        }, died ? 0L : 500L);
    }

    /** Whether process {@code pid} runs (and isn't a zombie). Core, as the shell, reads other apps' /proc entries. */
    private static boolean processAlive(int pid) {
        if (pid <= 0) return false;
        java.io.File status = new java.io.File("/proc/" + pid + "/status");
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(status))) {
            for (String line; (line = r.readLine()) != null; ) {
                if (line.startsWith("State:")) return !line.contains("Z") && !line.contains("X");
            }
            return true;
        } catch (java.io.IOException gone) {
            return false;
        }
    }

    private void onClientDied(int uid, long at) {
        Context ctx = context();
        if (ctx == null || at < ignoreDeathsUntil) return;
        int launcherUid;
        try {
            launcherUid = ctx.getPackageManager().getApplicationInfo(LAUNCHER, 0).uid;
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            return;
        }
        if (uid != launcherUid) return;
        deaths[deathCount % CRASH_DEATHS] = at;
        deathCount++;
        lastDeathAt = at;
        // Android clears the default HOME of a home that crashed: tell the owner within seconds, not a watch round or two.
        handler.removeCallbacks(homeCheckTask);
        handler.postDelayed(homeCheckTask, DEATH_HOME_CHECK_MS);
        if (deathCount < CRASH_DEATHS) return;
        long oldest = deaths[deathCount % CRASH_DEATHS];
        if (at - oldest > CRASH_WINDOW_MS) return;
        Facts f = read(ctx);
        // HOME already moved off it (Android clears a crashing third-party home): the taken notice covers that.
        if (!f.launcherIsHome()) return;
        boolean was;
        synchronized (lock) {
            was = homeFailing;
            homeFailing = true;
        }
        if (was) return;
        journal.write("home-failing", "the launcher stopped " + CRASH_DEATHS + " times in "
                + (at - oldest) / 1000 + " s while it is the home");
        watchHomeNow(ctx);
        publish(ctx);
    }

    /** Deaths of the launcher core causes itself don't count as it stopping by itself. */
    private void ignoreOwnStops() {
        ignoreDeathsUntil = SystemClock.elapsedRealtime() + OWN_STOP_GRACE_MS;
        deathCount = 0;
    }

    private void clearFailing(String why) {
        boolean was;
        synchronized (lock) {
            was = homeFailing;
            homeFailing = false;
        }
        deathCount = 0;
        if (was) journal.write("home-failing-cleared", why);
    }

    private void checkHomeSoon() {
        if (stopped) return;
        Context ctx = context();
        if (ctx != null && watchHomeNow(ctx)) publish(ctx);
    }

    private void watchHome() {
        homeWatching = false;
        if (stopped) return;
        Context ctx = context();
        if (ctx == null) {
            keepWatchingHome();
            return;
        }
        watchHomeRound(ctx);
        // lv2-optin: a launcher that is off is no home and needs no watch; it starts again when the launcher is on.
        if (homeWatchNeeded(ctx)) {
            keepWatchingHome();
        } else {
            note("home-watch-idle", "the launcher is off and not wanted as the home; the HOME watch sleeps");
        }
    }

    private void keepWatchingHome() {
        homeWatching = true;
        handler.removeCallbacks(homeWatchTask);
        handler.postDelayed(homeWatchTask, HOME_WATCH_MS);
    }

    /** lv2-optin: starts the HOME watch again when it sleeps and has something to watch now. Bundle thread. */
    private void ensureHomeWatch(Context ctx) {
        if (homeWatching || stopped || !homeWatchNeeded(ctx)) return;
        homeWatching = true;
        handler.removeCallbacks(homeWatchTask);
        handler.post(homeWatchTask);
        journal.write("home-watch", "the launcher is on or wanted as the home; the HOME watch runs again");
    }

    /**
     * lv2-optin: whether the HOME watch has anything to do: the launcher is on (it may be or become the home), is
     * wanted as the home, was seen failing or having HOME taken, or a notice is out that the main app hasn't confirmed.
     */
    private boolean homeWatchNeeded(Context ctx) {
        boolean failing;
        long takenAt;
        Boolean wanted;
        synchronized (lock) {
            failing = homeFailing;
            takenAt = state.homeTakenAtMs;
            wanted = state.homeWanted;
        }
        if (failing || takenAt > 0 || Boolean.TRUE.equals(wanted)) return true;
        if (noticeShown != BundleContract.NOTICE_CLEAR && noticeTries < NOTICE_MAX_TRIES) return true;
        return launcherOn(ctx.getPackageManager());
    }

    /** Whether the launcher is installed and enabled: one package manager call. Any thread. */
    private static boolean launcherOn(PackageManager pm) {
        try {
            int s = pm.getApplicationEnabledSetting(LAUNCHER);
            return s == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    || s == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (RuntimeException missing) {
            return false;
        }
    }

    private void watchHomeRound(Context ctx) {
        boolean failing;
        synchronized (lock) {
            failing = homeFailing;
        }
        boolean cleared = failing && SystemClock.elapsedRealtime() - lastDeathAt > CRASH_CLEAR_MS;
        if (cleared) clearFailing("alive again");
        // Android's own "keeps stopping" dialog over the launcher while it is the home: it crashes as it starts (before
        // it reaches the rails, so no death above counted).
        ComponentName home = failing ? null : HomeRole.current(ctx.getPackageManager());
        boolean crashing = home != null && LAUNCHER.equals(home.getPackageName()) && launcherCrashDialog(ctx);
        if (crashing) {
            synchronized (lock) {
                homeFailing = true;
            }
            lastDeathAt = SystemClock.elapsedRealtime();
            journal.write("home-failing", "Android shows the launcher's crash dialog while it is the home");
        }
        if (watchHomeNow(ctx) || cleared || crashing) publish(ctx);
    }

    /** Whether Android shows a crash dialog for the launcher now (ActivityManager.getProcessesInErrorState). */
    private static boolean launcherCrashDialog(Context ctx) {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<android.app.ActivityManager.ProcessErrorStateInfo> errors = am != null ? am.getProcessesInErrorState() : null;
            if (errors == null) return false;
            for (android.app.ActivityManager.ProcessErrorStateInfo e : errors) {
                if (e != null && e.condition == android.app.ActivityManager.ProcessErrorStateInfo.CRASHED
                        && e.processName != null && e.processName.startsWith(LAUNCHER)) {
                    return true;
                }
            }
        } catch (Throwable unknown) {
            // No answer: the rails' death count still watches.
        }
        return false;
    }

    /**
     * Compares the default HOME with what the owner wants, records HOME taken (or back), and makes sure the main app
     * shows the matching notice. Returns whether the watch's state changed.
     */
    private boolean watchHomeNow(Context ctx) {
        // Service Mode: a hidden visit keeps HOME and the launcher's entries as it set them (its own round), and this
        // watch still: the HOME entry off would read as the owner's "Use as home" off, BYD's home as HOME taken.
        if (visit.active()) {
            visit.tick();
            if (visit.mutes()) {
                HomeDrivingYield.watch(ctx);
                // A HOME notice still up from before the visit (or before a restart mid-visit) goes, tried again each
                // round until the main app takes the clear: a no-op once it has, NOTICE_MAX_TRIES caps it.
                notice(BundleContract.NOTICE_CLEAR, null);
                return false;
            }
        }
        PackageManager pm = ctx.getPackageManager();
        ComponentName home = HomeRole.current(pm);
        boolean ours = home != null && LAUNCHER.equals(home.getPackageName());
        boolean installed;
        boolean enabled;
        try {
            enabled = pm.getApplicationInfo(LAUNCHER, 0).enabled;
            installed = true;
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            installed = false;
            enabled = false;
        }
        boolean changed = false;
        Boolean wanted = homeWanted();
        homeOursSeen = ours; // lv2-boothome
        HomeDrivingYield.watch(ctx); // #2193: the car's block screen over the launcher while driving
        if (ours) {
            // A role request, Android's picker or core made it the home: from now on it is wanted as the home.
            if (!Boolean.TRUE.equals(wanted)) {
                setHomeWanted(true, "the launcher is the home");
                changed = true;
            }
            markOn("the launcher is the home"); // lv2-optin
            changed |= setTaken(0, null);
            if (bootPhase == BootHome.FAILED) setBootPhase(BootHome.NONE, "the launcher is the home again"); // lv2-boothome
        } else if (Boolean.TRUE.equals(wanted) && installed && !enabled) {
            // lv2-optin: turned off outside OverDrive (Android's app settings): no longer wanted as the home, nothing
            // to offer back, and nothing left to watch.
            setHomeWanted(false, "the launcher was turned off outside OverDrive");
            changed = true;
        } else if (Boolean.TRUE.equals(wanted) && installed && signerOk() && !aliasOn(pm)) {
            // lv2-boothome: the launcher's own "Use as home" switch turned its HOME entry off (core only does after HOME
            // stopped being wanted): the owner's choice, so nothing to offer back.
            setHomeWanted(false, "the launcher's own Use as home is off");
            changed = true;
        } else if (Boolean.TRUE.equals(wanted) && installed && signerOk()
                && (bootPhase == BootHome.LOOKING || bootPhase == BootHome.RESTORING)) {
            // lv2-boothome: the restore after the restart decides first; the notice waits for it.
            otherHomeSince = 0;
        } else if (Boolean.TRUE.equals(wanted) && installed && signerOk()) {
            String by = home != null ? home.getPackageName() : null;
            long now = SystemClock.elapsedRealtime();
            long confirmMs = confirmMs(ctx);
            if (takenAtMs() > 0) {
                changed |= setTaken(takenAtMs(), by, takenPicked());
            } else if (otherHomeSince == 0) {
                otherHomeSince = now;
                otherHomePicked = pickerInFront(ctx, pm); // #home-key: the owner choosing is never undone
                // The confirm reads HOME again when it is due, not at the watch's next round.
                handler.removeCallbacks(homeCheckTask);
                handler.postDelayed(homeCheckTask, confirmMs + 50);
            } else if (now - otherHomeSince >= confirmMs) {
                boolean picked = otherHomePicked || pickerInFront(ctx, pm);
                journal.write("home-taken", (by == null ? "nobody (Android asks)" : by)
                        + " has HOME now; the main app offers to put the launcher back"
                        + (picked ? " (chosen in a home picker: never put back by itself)" : ""));
                changed |= setTaken(System.currentTimeMillis(), by, picked);
            }
        } else {
            changed |= setTaken(0, null);
        }
        if (ours || takenAtMs() > 0 || !Boolean.TRUE.equals(homeWanted())) otherHomeSince = 0;
        boolean failing;
        long takenAt;
        String takenBy;
        synchronized (lock) {
            failing = homeFailing;
            takenAt = state.homeTakenAtMs;
            takenBy = state.homeTakenBy;
        }
        int want = takenAt > 0 ? BundleContract.NOTICE_HOME_TAKEN
                : failing ? BundleContract.NOTICE_HOME_FAILING : BundleContract.NOTICE_CLEAR;
        notice(want, takenAt > 0 ? takenBy : null);
        return changed;
    }

    /**
     * How long another home must stay to count as taking HOME: short when it came right after the launcher died and the
     * launcher wasn't just updated (a crash; Android cleared the default), else {@link #TAKEN_CONFIRM_MS}.
     */
    private long confirmMs(Context ctx) {
        long sinceDeath = SystemClock.elapsedRealtime() - lastDeathAt;
        if (lastDeathAt == 0 || sinceDeath > DEATH_HOME_CHECK_MS + TAKEN_CONFIRM_MS) return TAKEN_CONFIRM_MS;
        try {
            long updated = ctx.getPackageManager().getPackageInfo(LAUNCHER, 0).lastUpdateTime;
            if (System.currentTimeMillis() - updated < UPDATE_RECENT_MS) return TAKEN_CONFIRM_MS;
        } catch (PackageManager.NameNotFoundException | RuntimeException unknown) {
            return TAKEN_CONFIRM_MS;
        }
        return DEATH_CONFIRM_MS;
    }

    /** Tells the main app which HOME notice to show, until it confirms; a clear is only sent after a notice. */
    private void notice(int which, String pkg) {
        // Service Mode: no HOME notice during a hidden visit (a clear still goes: one already up is taken down).
        if (which != BundleContract.NOTICE_CLEAR && visit.mutes()) return;
        boolean same = which == noticeWanted && java.util.Objects.equals(pkg, noticeWantedFor);
        if (!same) noticeTries = 0;
        noticeWanted = which;
        noticeWantedFor = pkg;
        if (same && noticeShown == which) return;
        if (noticeTries >= NOTICE_MAX_TRIES) return;
        noticeTries++;
        if (which == BundleContract.NOTICE_CLEAR && noticeShown <= BundleContract.NOTICE_CLEAR) {
            noticeShown = which;
            return;
        }
        android.os.Bundle extras = new android.os.Bundle();
        extras.putInt(BundleContract.EXTRA_NOTICE, which);
        extras.putString(BundleContract.EXTRA_HOME_PACKAGE, pkg);
        try {
            android.os.Bundle reply = com.overdrive.app.rails.host.RailsHost.callApp(BundleContract.METHOD_HOME_NOTICE,
                    extras, userId());
            if (reply != null) {
                noticeShown = which;
                journal.write("notice", "the main app shows " + noticeName(which));
            } else {
                note("notice-unanswered", "the main app didn't take the " + noticeName(which) + " notice; tries again");
            }
        } catch (Throwable t) {
            note("notice-failed", noticeName(which) + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static String noticeName(int which) {
        switch (which) {
            case BundleContract.NOTICE_HOME_TAKEN: return "home-taken";
            case BundleContract.NOTICE_HOME_FAILING: return "home-failing";
            default: return "clear";
        }
    }

    private Boolean homeWanted() {
        synchronized (lock) {
            return state.homeWanted;
        }
    }

    private void setHomeWanted(boolean on, String why) {
        boolean changed;
        synchronized (lock) {
            changed = !Boolean.valueOf(on).equals(state.homeWanted);
            state.homeWanted = on;
            if (!on) {
                state.homeTakenAtMs = 0;
                state.homeTakenBy = null;
            }
        }
        if (!on && bootPhase != BootHome.NONE && bootPhase != BootHome.WATCHING) {
            setBootPhase(BootHome.NONE, "the launcher is no longer wanted as the home"); // lv2-boothome
        }
        if (!changed) return;
        saveState();
        journal.write(on ? "home-wanted" : "home-not-wanted", why);
    }

    private long takenAtMs() {
        synchronized (lock) {
            return state.homeTakenAtMs;
        }
    }

    /** Records HOME taken at {@code atMs} by {@code by} (0: not taken). Returns whether that changed anything. */
    private boolean setTaken(long atMs, String by) {
        return setTaken(atMs, by, false);
    }

    /** {@link #setTaken(long, String)}; {@code picked}: a home picker was on screen as it was taken. */
    private boolean setTaken(long atMs, String by, boolean picked) {
        boolean changed;
        boolean back;
        boolean pickedNow = atMs > 0 && picked;
        synchronized (lock) {
            changed = state.homeTakenAtMs != atMs || !java.util.Objects.equals(state.homeTakenBy, by)
                    || state.homeTakenPicked != pickedNow;
            back = state.homeTakenAtMs > 0 && atMs == 0;
            state.homeTakenAtMs = atMs;
            state.homeTakenBy = atMs > 0 ? by : null;
            state.homeTakenPicked = pickedNow;
        }
        if (!changed) return false;
        saveState();
        if (back) journal.write("home-back", "the launcher is the home again, or HOME isn't wanted any more");
        return true;
    }

    // ── lv2-boothome: HOME after a restart (bundle thread) ───────────────────────────────────────────────────────

    /** Why the bar host holds our bar now (the launcher wanted as the home, a restart's restore not done), or null. */
    public static String barHold() {
        LauncherBundle b = instance;
        if (b == null || b.stopped) return null;
        int p = b.bootPhase;
        Boolean wanted = b.homeWanted();
        if (!BootHome.holds(p, Boolean.TRUE.equals(wanted), b.homeOursSeen, b.windowHoldsBar)) return null;
        switch (p) {
            case BootHome.LOOKING: return "waiting for HOME after the restart";
            case BootHome.RESTORING: return "putting OverDrive Launcher back as the home";
            default: return "OverDrive Launcher is wanted as the home but isn't it";
        }
    }

    /** One look at HOME during the window after a restart ({@link BootHome#step}). */
    private void bootLook() {
        if (stopped) return;
        int was = bootPhase;
        if (was == BootHome.NONE || was == BootHome.FAILED) return;
        if (visit.mutes()) {
            // Service Mode: HOME stays the head unit's for a hidden visit; the launcher is put back after it.
            setBootPhase(BootHome.NONE, "Service Mode hides OverDrive: not put back during the visit");
            return;
        }
        long since = SystemClock.elapsedRealtime() - windowStartedAt;
        Context ctx = context();
        if (ctx == null) {
            if (was == BootHome.LOOKING && since > BootHome.LOOK_GIVE_UP_MS) {
                setBootPhase(BootHome.NONE, "no context to read HOME with after " + since / 1000 + " s; the bar stops waiting");
            } else {
                handler.postDelayed(bootLookTask, 1_000);
            }
            return;
        }
        PackageManager pm = ctx.getPackageManager();
        android.content.pm.ResolveInfo resolved = resolveHome(pm);
        ComponentName home = HomeRole.current(pm);
        BootHome.Look l = new BootHome.Look();
        l.sinceStartMs = since;
        l.wanted = Boolean.TRUE.equals(homeWanted());
        l.ours = home != null && LAUNCHER.equals(home.getPackageName());
        l.launcherOn = launcherOn(pm);
        l.signerOk = signerOk();
        l.aliasOn = aliasOn(pm);
        l.homePackage = home != null ? home.getPackageName() : null;
        l.homeSystem = home != null && systemApp(pm, l.homePackage);
        l.homeBootFallback = home != null && resolved != null && resolved.priority < 0;
        ComponentName frontActivity = frontActivity(ctx);
        String front = frontActivity != null ? frontActivity.getPackageName() : null;
        l.pickerInFront = BootHome.picker(front, isHomeActivity(frontActivity, homeActivities(pm)));
        l.restores = bootRestores;
        homeOursSeen = l.ours;
        String who = l.homePackage != null ? l.homePackage : "nobody (Android would ask)";
        switch (BootHome.step(l)) {
            case OURS:
                if (was != BootHome.WATCHING) setBootPhase(BootHome.WATCHING, "the launcher is the home " + windowWhen);
                break;
            case RESTORE:
                restoreAtBoot(ctx, who);
                if (bootPhase == BootHome.FAILED || bootPhase == BootHome.NONE) return;
                break;
            case NOT_WANTED:
                setHomeWanted(false, "the launcher's own Use as home is off");
                setBootPhase(BootHome.NONE, null);
                return;
            case GIVE_UP:
                setBootPhase(BootHome.FAILED, who + " keeps HOME after " + bootRestores + " tries; the main app offers the "
                        + "launcher back" + (windowHoldsBar ? ", and the bar waits for it" : ""));
                watchHomeNow(ctx);
                return;
            case LEAVE:
                setBootPhase(BootHome.NONE, l.wanted ? who + " has HOME " + windowWhen + "; left to the owner ("
                        + leaveReason(l, front) + ")" : null);
                watchHomeNow(ctx);
                return;
            case DONE:
                setBootPhase(BootHome.NONE, "the " + BootHome.WINDOW_MS / 60_000 + " min " + windowWhen + " are over; the "
                        + "HOME watch carries on as always");
                return;
            case WAIT:
                if (was == BootHome.LOOKING && since > BootHome.LOOK_GIVE_UP_MS) {
                    setBootPhase(BootHome.NONE, "Android's boot-time home is still up after " + since / 1000
                            + " s (the head unit is locked); the bar stops waiting");
                    return;
                }
                handler.postDelayed(bootLookTask, 1_000);
                return;
        }
        handler.postDelayed(bootLookTask, BootHome.LOOK_MS);
    }

    private static String leaveReason(BootHome.Look l, String front) {
        if (!l.launcherOn) return "the launcher is off";
        if (!l.signerOk) return "the launcher isn't signed like OverDrive";
        if (l.pickerInFront) return front + " is on screen, choosing a home";
        return "another app the owner installed";
    }

    /** Puts the launcher back as the home; the bar waits for it unless it is already up over the launcher. */
    private void restoreAtBoot(Context ctx, String who) {
        if (bootPhase != BootHome.WATCHING) setBootPhase(BootHome.RESTORING, null);
        bootRestores++;
        String how;
        boolean back;
        try {
            how = HomeRole.set(ctx, userId(), HOME_ALIAS);
            back = awaitHome(ctx, true);
        } catch (Exception e) {
            how = e.getMessage();
            back = false;
        }
        if (!back) {
            journal.write(windowTag + "-failed", who + " has HOME " + windowWhen + "; putting the launcher back failed (try "
                    + bootRestores + " of " + BootHome.MAX_RESTORES + "): " + how);
            if (bootRestores >= BootHome.MAX_RESTORES) {
                setBootPhase(BootHome.FAILED, "the main app offers the launcher back"
                        + (windowHoldsBar ? ", and the bar waits for it" : ""));
                watchHomeNow(ctx);
            }
            return;
        }
        homeOursSeen = true;
        otherHomeSince = 0;
        setTaken(0, null);
        // The head unit's home (or Android's chooser) on screen: the launcher comes forward before our bar does.
        String pressed = "";
        ComponentName front = frontActivity(ctx);
        if (front != null && BootHome.homeInFront(front.getPackageName(), front.getClassName(),
                homeActivities(ctx.getPackageManager()))) {
            pressed = "; " + front.flattenToShortString() + " was on screen, Home pressed (" + pressHome().brief() + ")";
        }
        journal.write(windowTag + "-restored", who + " had HOME " + windowWhen + "; the launcher is the home again (" + how
                + ", try " + bootRestores + ")" + pressed);
        setBootPhase(BootHome.WATCHING, null);
        publish(ctx);
    }

    // ── #home-key: the window without a restart (bundle thread unless noted) ──────────────────────────────────────

    /** An ACC-on edge that came before the bundle started (the first ACC state after a daemon start). */
    private static volatile boolean accOnBeforeStart;

    /**
     * The car woke (an ACC-on edge; also the first ACC state after core starts with the car on): HOME is read now and
     * kept a while, as after a restart. BYD's launcher takes HOME back as the car wakes, without the head unit
     * restarting. Any thread; returns at once.
     */
    public static void onAccOn() {
        LauncherBundle b = instance;
        if (b == null) {
            accOnBeforeStart = true;
            return;
        }
        if (b.stopped) return;
        b.handler.post(() -> b.armWindow("after the car woke (ACC on)", BootHome.FIRST_LOOK_MS));
    }

    /**
     * Our bar's Home press: who has HOME (a package, or "nobody (Android would ask)") when the press should open the
     * launcher itself ({@link BootHome#barHomeOpensLauncher}); null when Android's HOME should go as always. Any thread:
     * a few package manager reads; never throws.
     */
    public static String homeKeyTarget() {
        LauncherBundle b = instance;
        // Service Mode: during a hidden visit Home goes to whoever has HOME (the head unit's home).
        if (b == null || b.stopped || b.visit.mutes()) return null;
        try {
            Context ctx = b.context();
            if (ctx == null) return null;
            PackageManager pm = ctx.getPackageManager();
            ComponentName home = HomeRole.current(pm);
            boolean ours = home != null && LAUNCHER.equals(home.getPackageName());
            boolean wanted = Boolean.TRUE.equals(b.homeWanted());
            if (!BootHome.barHomeOpensLauncher(wanted, ours, launcherOn(pm), b.signerOk(), aliasOn(pm),
                    HomeDrivingYield.blocksAppsNow())) {
                return null;
            }
            return home != null ? home.getPackageName() : "nobody (Android would ask)";
        } catch (Throwable unknown) {
            return null;
        }
    }

    /** What a hidden Service Mode visit has done with HOME, for Service Mode's status (its page and Telegram). */
    public static final class VisitHome {
        /** Nothing of the launcher in hand: no visit, or the launcher isn't installed or OverDrive's, or all is back. */
        public static final String NONE = LauncherVisit.HOME_NONE;
        /** HOME is still the launcher's: being handed to the head unit's own home, tried again each round. */
        public static final String HANDING = LauncherVisit.HOME_HANDING;
        /** The head unit's own home (BYD's) has HOME for the visit. */
        public static final String HANDED = LauncherVisit.HOME_HANDED;
        /** No other home is installed: the launcher stays the home for the visit. */
        public static final String KEPT = LauncherVisit.HOME_KEPT;
        /** The visit is over and the launcher's entries or HOME are not back yet: tried again each round. */
        public static final String RESTORING = LauncherVisit.HOME_RESTORING;
        /** The visit is over with the launcher off: its entries come back once it is on again. */
        public static final String DEFERRED = LauncherVisit.HOME_DEFERRED;

        /** One of the codes above. */
        @NonNull public final String code;
        /** The head unit's own home has HOME now (true), the launcher has it (false); null: nobody, or unreadable. */
        @Nullable public final Boolean stockHome;

        VisitHome(@NonNull String code, @Nullable Boolean stockHome) {
            this.code = code;
            this.stockHome = stockHome;
        }
    }

    /** What a hidden Service Mode visit has done with HOME now, and whether the head unit's own home has it. Any thread. */
    @NonNull
    public static VisitHome visitHomeStatus() {
        LauncherBundle b = instance;
        Boolean stockHome = null;
        try {
            Context ctx = b != null ? b.context() : com.overdrive.app.daemon.CameraDaemon.getAppContext();
            // In the visit's user, as the visit moves HOME (VisitEnv).
            String home = ctx == null ? null : HomeRole.current(ctx, userId());
            if (home != null) stockHome = !LauncherVisit.isLauncher(home);
        } catch (Throwable unknown) {
            stockHome = null;
        }
        if (b == null || b.stopped) return new VisitHome(VisitHome.NONE, stockHome);
        return new VisitHome(b.visit.homeCode(stockHome), stockHome);
    }

    /** Our bar's Home opened the launcher while {@code who} had HOME: HOME is put back (a window). Any thread. */
    public static void onBarHomeWhileLost(String who) {
        LauncherBundle b = instance;
        if (b == null || b.stopped) return;
        b.handler.post(() -> b.armWindow("after a Home press on the bar (" + who + " had HOME)", 0));
    }

    /**
     * Back in P after the driving hand-over (#2193), the head unit's home it brought forward has HOME: it is put back,
     * and Home is pressed when that home is still on screen. Any thread.
     */
    public static void onYieldEndedWithoutHome(String front) {
        LauncherBundle b = instance;
        if (b == null || b.stopped) return;
        b.handler.post(() -> b.armWindow("back in P after the driving hand-over (" + front + " in front)", 0));
    }

    /**
     * Opens the window {@code when} (no restart) when the launcher is wanted as the home and nothing the owner chose is
     * in the way ({@link BootHome#armAgain}); its first look runs after {@code firstLookMs}. A window already open
     * starts over, its tries back to none, and keeps whether it holds the bar.
     */
    private void armWindow(String when, long firstLookMs) {
        if (stopped) return;
        if (visit.mutes()) {
            // Service Mode: HOME stays the head unit's for a hidden visit; the launcher is put back after it.
            journal.write("home-restore", "not put back " + when + ": Service Mode hides OverDrive");
            return;
        }
        Boolean wanted = homeWanted();
        if (!Boolean.TRUE.equals(wanted)) return;
        long takenAt;
        String takenBy;
        boolean picked;
        synchronized (lock) {
            takenAt = state.homeTakenAtMs;
            takenBy = state.homeTakenBy;
            picked = state.homeTakenPicked;
        }
        Context ctx = context();
        boolean bySystem = takenBy != null && ctx != null && systemApp(ctx.getPackageManager(), takenBy);
        if (!BootHome.armAgain(wanted, takenAt, BootHome.takenRestorable(takenBy, bySystem, picked))) {
            journal.write("home-restore", "not put back " + when + ": " + (takenBy != null ? takenBy : "nobody")
                    + " took HOME " + (picked ? "while a home picker was on screen" : "and is an app the owner installed")
                    + "; the main app offers the launcher back");
            return;
        }
        int was = bootPhase;
        boolean open = was == BootHome.LOOKING || was == BootHome.RESTORING || was == BootHome.WATCHING;
        windowStartedAt = SystemClock.elapsedRealtime();
        bootRestores = 0;
        windowWhen = when;
        if (!open) {
            windowHoldsBar = false;
            windowTag = "home-restore";
        }
        journal.write(windowTag, "window opened " + when + " with the launcher wanted as the home: HOME is read now and"
                + " kept for " + BootHome.WINDOW_MS / 60_000 + " min");
        if (!open) setBootPhase(BootHome.LOOKING, null);
        handler.removeCallbacks(bootLookTask);
        handler.postDelayed(bootLookTask, firstLookMs);
    }

    /** Whether a home picker (Android's settings or role dialog) is on the head unit's screen now. */
    private static boolean pickerInFront(Context ctx, PackageManager pm) {
        ComponentName front = frontActivity(ctx);
        return front != null && BootHome.picker(front.getPackageName(), isHomeActivity(front, homeActivities(pm)));
    }

    private boolean takenPicked() {
        synchronized (lock) {
            return state.homeTakenPicked;
        }
    }

    /** Moves the restart's restore to {@code p}; the bar host hears when its hold may have changed. */
    private void setBootPhase(int p, String why) {
        int was = bootPhase;
        if (was == p) return;
        bootPhase = p;
        if (why != null) journal.write(windowTag, why + " (" + BootHome.phaseName(was) + " to " + BootHome.phaseName(p) + ")");
        com.overdrive.app.rails.bar.BarHost.onHomeHoldChanged();
    }

    /** The launcher's HOME entry (its HomeAlias) is on; true when that can't be read. */
    private static boolean aliasOn(PackageManager pm) {
        try {
            return pm.getComponentEnabledSetting(HOME_ALIAS) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (RuntimeException unknown) {
            return true;
        }
    }

    private static boolean systemApp(PackageManager pm, String pkg) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        } catch (PackageManager.NameNotFoundException | RuntimeException unknown) {
            return false;
        }
    }

    /** The default HOME as Android resolves it (the chooser, a boot-time fallback), or null. */
    private static android.content.pm.ResolveInfo resolveHome(PackageManager pm) {
        try {
            return pm.resolveActivity(HomeRole.homeIntent(), PackageManager.MATCH_DEFAULT_ONLY);
        } catch (RuntimeException unknown) {
            return null;
        }
    }

    /** "package/class" of every HOME activity (an alias as itself and as its target), the launcher's included. */
    private static java.util.Set<String> homeActivities(PackageManager pm) {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(HomeRole.homeIntent(), 0)) {
                if (ri.activityInfo == null) continue;
                out.add(ri.activityInfo.packageName + "/" + ri.activityInfo.name);
                if (ri.activityInfo.targetActivity != null) {
                    out.add(ri.activityInfo.packageName + "/" + ri.activityInfo.targetActivity);
                }
            }
        } catch (RuntimeException unknown) {
            // None known: no Home press.
        }
        return out;
    }

    private static boolean isHomeActivity(ComponentName c, java.util.Set<String> homes) {
        return c != null && homes.contains(c.getPackageName() + "/" + c.getClassName());
    }

    /** The activity on the head unit's screen (display 0; the panes' displays aside), or null. */
    @SuppressWarnings("deprecation")
    private static ComponentName frontActivity(Context ctx) {
        try {
            com.overdrive.app.shell.HiddenApiBypass.INSTANCE.bypass();
        } catch (Throwable ignored) {
            // displayId may stay unreadable: the first task counts.
        }
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<android.app.ActivityManager.RunningTaskInfo> tasks = am != null ? am.getRunningTasks(8) : null;
            if (tasks == null) return null;
            for (android.app.ActivityManager.RunningTaskInfo t : tasks) {
                if (t == null || t.topActivity == null) continue;
                int display = 0;
                try {
                    display = t.getClass().getField("displayId").getInt(t);
                } catch (Throwable unreadable) {
                    // Display 0 then.
                }
                if (display == 0) return t.topActivity;
            }
        } catch (Throwable unknown) {
            // Unknown: no Home press, no picker.
        }
        return null;
    }

    // ── Service Mode: a hidden visit (bundle thread unless noted) ────────────────────────────────────────────────

    /**
     * Service Mode's word (its participants' thread): core's bars are held at once for a hidden visit, whatever the
     * bundle thread is busy with; HOME and the launcher's entries follow there, on the latest word.
     */
    private static void onServiceVisit(boolean hidden) {
        visitHidden = hidden;
        visitCalls.incrementAndGet();
        LauncherBundle b = instance;
        if (b == null || b.stopped) {
            holdBars(hidden ? LauncherVisit.BAR_REASON : null); // no bundle: the bars alone
            return;
        }
        if (hidden) holdBars(LauncherVisit.BAR_REASON);
        b.handler.removeCallbacks(b.visitTask);
        b.handler.post(b.visitTask);
    }

    /** Core's bar and top band, held for {@code reason} or released. Any thread. */
    private static void holdBars(@Nullable String reason) {
        com.overdrive.app.rails.bar.BarHost.setHold(VISIT_HOLD, reason);
        com.overdrive.app.rails.bar.BarHost.setTopHold(VISIT_HOLD, reason);
    }

    private void visitChanged() {
        if (stopped) return;
        Boolean hidden = visitHidden;
        if (hidden == null) return;
        if (!hidden && !visit.active()) {
            // Nothing in hand (no visit, as for every owner at start): only the bars released, a no-op if never held.
            visit.onVisit(false, visitCalls.get() <= 1);
            return;
        }
        if (context() == null) {
            // The launcher's state can't be read yet; the bars already hold.
            handler.removeCallbacks(visitTask);
            handler.postDelayed(visitTask, VISIT_NO_CONTEXT_MS);
            return;
        }
        boolean muted = visit.mutes();
        visit.onVisit(hidden, visitCalls.get() <= 1);
        afterVisitStep(muted);
    }

    private void visitRecheck() {
        if (stopped) return;
        if (context() == null) {
            handler.postDelayed(visitRecheckTask, VISIT_RECHECK_MS);
            return;
        }
        boolean muted = visit.mutes();
        visit.recheck();
        afterVisitStep(muted);
    }

    /**
     * Around each step of a visit: while it mutes, the restart's restore window is closed; an end heard only as core
     * started is read again later; and once it is over, the HOME watch looks at once, as always after.
     */
    private void afterVisitStep(boolean mutedBefore) {
        handler.removeCallbacks(visitRecheckTask);
        if (visit.unconfirmed()) handler.postDelayed(visitRecheckTask, VISIT_RECHECK_MS);
        if (visit.mutes()) {
            handler.removeCallbacks(bootLookTask);
            if (bootPhase != BootHome.NONE) {
                setBootPhase(BootHome.NONE, "Service Mode hides OverDrive: HOME stays the head unit's until the visit"
                        + " is over");
            }
            return;
        }
        Context ctx = mutedBefore ? context() : null;
        if (ctx == null) return;
        watchHomeNow(ctx);
        ensureHomeWatch(ctx);
        publish(ctx);
    }

    // The launcher's package in the visit's user as the shell reads it (VisitEnv.launcherByShell), besides its
    // COMPONENT_ENABLED_STATE_*:
    /** Core's package manager answers for that user (its own, or one Android 11 makes for it): its reads stand. */
    static final int LAUNCHER_BY_CONTEXT = -3;
    /** Not installed for that user. */
    static final int LAUNCHER_NOT_INSTALLED = -2;
    /** The shell can't tell: the reads as before. */
    static final int LAUNCHER_UNKNOWN = -1;
    /** A shell read of it stands this long, or until a package change. */
    private static final long VISIT_PACKAGE_READ_MS = 60_000L;

    /**
     * A shell read made at {@code atMs} (MIN_VALUE: none yet, or a package change since) still stands at
     * {@code nowMs}, whatever it said.
     */
    static boolean shellReadStands(long atMs, long nowMs) {
        return atMs != Long.MIN_VALUE && nowMs >= atMs && nowMs - atMs < VISIT_PACKAGE_READ_MS;
    }

    /** The launcher's state in [user] from `dumpsys package com.overdrive.launcher` ([PackageDump]), or a code above. */
    static int launcherStateFromDump(String dump, int user) {
        try {
            return com.overdrive.app.util.PackageDump.enabledState(dump, LAUNCHER, user);
        } catch (IllegalArgumentException notInstalled) {
            return LAUNCHER_NOT_INSTALLED;
        } catch (RuntimeException unreadable) {
            return LAUNCHER_UNKNOWN;
        }
    }

    /**
     * {@link LauncherVisit}'s head unit: this bundle's reads and the shell, all in the user the launcher's entries
     * change in and HOME is set for ({@link #userId()}: the driver's on a head unit whose system user runs headless,
     * while core runs in user 0). The entries are the launcher's own answer, through its provider; who has HOME is
     * that user's HOME role holder ({@link HomeRole#current(Context, int)}). Whether the launcher is installed and
     * on there comes from that user's package manager where core may have it (11 on), else from the shell's dumpsys
     * there: core keeps the launcher off for that user only, so its own user's copy says nothing. Bundle thread.
     */
    private final class VisitEnv implements LauncherVisit.Env {
        // launcherByShell's last answer and when it was read (elapsed, ms; MIN_VALUE: read again).
        private int shellState = LAUNCHER_UNKNOWN;
        private long shellStateAtMs = Long.MIN_VALUE;

        @Override
        public boolean installed() {
            Context ctx = context();
            if (ctx == null) return false;
            int byShell = launcherByShell(ctx);
            if (byShell == LAUNCHER_NOT_INSTALLED) return false;
            if (byShell >= 0) return true;
            try {
                visitPackages(ctx).getApplicationInfo(LAUNCHER, 0);
                return true;
            } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
                return false;
            }
        }

        @Override
        public boolean ours() {
            if (signerOk()) return true;
            Context ctx = context();
            return ctx != null && LauncherSigner.accepted(read(ctx).signer);
        }

        @Override
        public boolean on() {
            Context ctx = context();
            if (ctx == null) return false;
            int byShell = launcherByShell(ctx);
            if (byShell >= 0) return byShell == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    || byShell == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
            if (byShell == LAUNCHER_NOT_INSTALLED) return false;
            return installed() && launcherOn(visitPackages(ctx));
        }

        /**
         * The launcher's package in the visit's user when core has no package manager for that user (another user
         * below Android 11): the shell's `dumpsys package` there, read again after a minute or a package change, an
         * answer it couldn't tell ({@link #LAUNCHER_UNKNOWN}) as well. {@link #LAUNCHER_BY_CONTEXT} when core's own
         * reads stand.
         */
        private int launcherByShell(Context ctx) {
            int user = userId();
            if (user == myUserId() || visitsByContext(ctx)) return LAUNCHER_BY_CONTEXT;
            long now = SystemClock.elapsedRealtime();
            // One the shell couldn't tell stands too (core's own reads meanwhile): a dumpsys a minute at most.
            if (shellReadStands(shellStateAtMs, now)) return shellState;
            ShellCmd.Result dump = ShellCmd.run(15_000, "/system/bin/dumpsys", "package", LAUNCHER);
            shellState = dump.ok() ? launcherStateFromDump(dump.out, user) : LAUNCHER_UNKNOWN;
            shellStateAtMs = now;
            return shellState;
        }

        /** The launcher's package changed: the next read asks the shell again. */
        void forgetPackage() {
            shellStateAtMs = Long.MIN_VALUE;
        }

        @Override
        public Boolean homeWanted() {
            return LauncherBundle.this.homeWanted();
        }

        @Override
        public String home() {
            Context ctx = context();
            return ctx == null ? null : HomeRole.current(ctx, userId());
        }

        @Override
        public String stockHome() {
            Context ctx = context();
            if (ctx == null) return null;
            List<ComponentName> stock = HomeRole.stockHomes(visitPackages(ctx), previousHome());
            return stock.isEmpty() ? null : stock.get(0).flattenToString();
        }

        @Override
        public int homeEntryState() {
            return entryRead(LauncherVisit.HOME_ENTRY);
        }

        @Override
        public int iconEntryState() {
            return entryRead(LauncherVisit.ICON_ENTRY);
        }

        /** The launcher's own answer for one of its entries, asked in the user its changes go to (as entry()). */
        private int entryRead(String method) {
            return LauncherVisit.entryState(ShellCmd.run(20_000, "/system/bin/content", "call", "--user",
                    "" + userId(), "--uri", HOME_ENTRY_URI, "--method", method));
        }

        @Override
        public long elapsedMs() {
            return SystemClock.elapsedRealtime();
        }

        @Override
        public boolean launcherInFront() {
            Context ctx = context();
            ComponentName front = ctx == null ? null : frontActivity(ctx);
            return front != null && LAUNCHER.equals(front.getPackageName());
        }

        @Override
        public boolean homeInFront() {
            Context ctx = context();
            ComponentName front = ctx == null ? null : frontActivity(ctx);
            return front != null && BootHome.homeInFront(front.getPackageName(), front.getClassName(),
                    homeActivities(visitPackages(ctx)));
        }

        @Override
        public boolean driving() {
            return LauncherBundle.driving();
        }

        @Override
        public Boolean hiddenInConfig() {
            try {
                org.json.JSONObject section = com.overdrive.app.config.UnifiedConfigManager.loadConfig()
                        .optJSONObject("serviceMode");
                return LauncherVisit.hiddenIn(section, System.currentTimeMillis());
            } catch (Throwable unreadable) {
                return null;
            }
        }

        @Override
        public String setHome(@NonNull String component) throws Exception {
            Context ctx = context();
            ComponentName target = ComponentName.unflattenFromString(component);
            if (ctx == null || target == null) throw new IllegalStateException("no context or no home " + component);
            return HomeRole.set(ctx, userId(), target);
        }

        @Override
        public boolean awaitHome(boolean launcher) {
            Context ctx = context();
            return ctx != null && awaitVisitHome(ctx, launcher);
        }

        @NonNull
        @Override
        public ShellCmd.Result entry(@NonNull String method, @NonNull String arg) {
            // As setAliasEnabled: the launcher flips its own alias for core through its shell-only provider.
            return ShellCmd.run(20_000, "/system/bin/content", "call", "--user", "" + userId(),
                    "--uri", HOME_ENTRY_URI, "--method", method, "--arg", arg);
        }

        @NonNull
        @Override
        public ShellCmd.Result pressHome() {
            return LauncherBundle.this.pressHome();
        }

        @Override
        public void homeAtPark(@Nullable String stockHome) {
            HomeDrivingYield.homeAtPark(context(), stockHome);
        }

        @Override
        public void holdBars(@Nullable String reason) {
            LauncherBundle.holdBars(reason);
        }

        @Override
        public void clearNotice() {
            notice(BundleContract.NOTICE_CLEAR, null);
        }

        @Override
        public void journal(@NonNull String event, @NonNull String detail) {
            journal.write(event, detail);
        }
    }

    // ── Package changes (bundle thread) ──────────────────────────────────────────────────────────────────────────

    private void poll() {
        if (stopped) return;
        handler.postDelayed(pollTask, POLL_MS);
        Context ctx = context();
        if (ctx == null) return;
        ChangedPackages changed;
        try {
            changed = ctx.getPackageManager().getChangedPackages(Math.max(0, changeSeq));
        } catch (RuntimeException unavailable) {
            return;
        }
        if (changeSeq < 0) {
            // The first read only finds where the counter is; the start check covered everything before it.
            changeSeq = changed != null ? changed.getSequenceNumber() : 0;
            return;
        }
        if (changed == null) return;
        changeSeq = changed.getSequenceNumber();
        List<String> names = changed.getPackageNames();
        boolean app = names.contains(APP);
        boolean launcher = names.contains(LAUNCHER);
        if (!app && !launcher) return;
        packagesChanged(ctx, app, launcher);
    }

    /** lv2-optin: a package event; handled with the rest of its burst. Bundle thread. */
    private void onPackage(String pkg, String what) {
        if (stopped) return;
        if (APP.equals(pkg)) appEvent = true;
        if (LAUNCHER.equals(pkg)) launcherEvent = true;
        journal.write("package", pkg + " " + what);
        handler.removeCallbacks(packagesSettledTask);
        handler.postDelayed(packagesSettledTask, PACKAGE_SETTLE_MS);
    }

    private void packagesSettled() {
        boolean app = appEvent;
        boolean launcher = launcherEvent;
        appEvent = false;
        launcherEvent = false;
        Context ctx = context();
        if (stopped || ctx == null || (!app && !launcher)) return;
        packagesChanged(ctx, app, launcher);
    }

    /** The main app or the launcher changed (an event, or the change counter where there are none). Bundle thread. */
    private void packagesChanged(Context ctx, boolean app, boolean launcher) {
        if (launcher) visitEnv.forgetPackage();
        Facts f = read(ctx);
        if (app) {
            if (!f.appInstalled) {
                onAppGone(ctx, f);
            } else {
                handler.removeCallbacks(appChangedTask);
                handler.postDelayed(appChangedTask, APP_CHANGE_DELAY_MS);
            }
        }
        if (launcher && f.appInstalled) {
            if (lastInstalled && !f.installed) {
                // lv2-optin: what was wanted of it went with it; it comes back off and not the home.
                boolean wasOn;
                synchronized (lock) {
                    state.removedAtMs = System.currentTimeMillis();
                    wasOn = Boolean.TRUE.equals(state.wantOn);
                    if (wasOn) state.wantOn = false;
                }
                saveState();
                setHomeWanted(false, "the launcher was removed");
                journal.write("launcher-removed", "removed outside core" + (wasOn ? " while it was on" : "")
                        + "; it comes back, off, in " + REMOVED_GRACE_MS / 60_000 + " min");
                handler.removeCallbacks(retryTask);
                handler.postDelayed(retryTask, REMOVED_GRACE_MS);
            }
            lastInstalled = f.installed;
        }
        publish(status(f));
        if (launcher) {
            ensureHomeWatch(ctx); // lv2-optin: turned on outside OverDrive, it may become the home
            com.overdrive.app.rails.bar.BarHost.onLauncherPackageChanged(); // lv2-optin: its package events can't reach it
        }
    }

    // ── Package operations as the shell (bundle thread) ──────────────────────────────────────────────────────────

    /** Turns the launcher package on (its default, enabled) or off for the user (pm disable-user). Returns how. */
    private String setPackageEnabled(Context ctx, boolean on) {
        visitEnv.forgetPackage();
        int user = userId();
        if (user == myUserId()) {
            try {
                shell(ctx).getPackageManager().setApplicationEnabledSetting(LAUNCHER, on
                        ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                        : PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0);
                return on ? "enabled in process" : "disabled for the user in process";
            } catch (Throwable t) {
                ShellCmd.Result r = on ? ShellCmd.run(30_000, "/system/bin/pm", "enable", "--user", "" + user, LAUNCHER)
                        : ShellCmd.run(30_000, "/system/bin/pm", "disable-user", "--user", "" + user, LAUNCHER);
                return "in process failed (" + t.getClass().getSimpleName() + ": " + t.getMessage() + "); pm: " + r.brief();
            }
        }
        ShellCmd.Result r = on ? ShellCmd.run(30_000, "/system/bin/pm", "enable", "--user", "" + user, LAUNCHER)
                : ShellCmd.run(30_000, "/system/bin/pm", "disable-user", "--user", "" + user, LAUNCHER);
        return "pm: " + r.brief();
    }

    /**
     * Turns the launcher's HOME entry on or off without stopping the launcher. Android 10 refuses the shell a single
     * component of another app, so the launcher flips its own alias for core through its shell-only provider.
     * Returns how.
     */
    private String setAliasEnabled(Context ctx, boolean on) {
        ShellCmd.Result r = ShellCmd.run(20_000, "/system/bin/content", "call", "--user", "" + userId(),
                "--uri", HOME_ENTRY_URI, "--method", "setHomeEntry", "--arg", on ? "on" : "off");
        boolean done = r.ok() && r.out.contains("on=" + on);
        return (done ? (on ? "on" : "off") : "not confirmed") + " (launcher: " + r.brief() + ")";
    }

    /**
     * When the launcher is what is on screen, brings the default home (the head unit's, by now) to the front before
     * the launcher is turned off: Android relaunches a visible home activity whose process it kills, and the screen
     * would stay blank until Home is pressed.
     */
    private void leaveLauncher(Context ctx) {
        if (!launcherInFront(ctx)) return;
        ShellCmd.Result r = ShellCmd.run(15_000, "/system/bin/am", "start", "--user", "" + userId(),
                "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME");
        journal.write("left-launcher", "the launcher was on screen; home brought forward (" + r.brief() + ")");
        SystemClock.sleep(LEAVE_SETTLE_MS);
    }

    @SuppressWarnings("deprecation")
    private static boolean launcherInFront(Context ctx) {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<android.app.ActivityManager.RunningTaskInfo> top = am.getRunningTasks(1);
            return !top.isEmpty() && top.get(0).topActivity != null
                    && LAUNCHER.equals(top.get(0).topActivity.getPackageName());
        } catch (Throwable unknown) {
            return false;
        }
    }

    /** {@link #awaitHome} in the visit's user ({@link VisitEnv}): that user's HOME role holder. */
    private static boolean awaitVisitHome(Context ctx, boolean launcher) {
        long until = SystemClock.elapsedRealtime() + HOME_SETTLE_MS;
        while (true) {
            String home = HomeRole.current(ctx, userId());
            boolean is = LauncherVisit.isLauncher(home);
            if (launcher ? is : (home != null && !is)) return true;
            if (SystemClock.elapsedRealtime() >= until) return false;
            SystemClock.sleep(150);
        }
    }

    /** Core's package manager for the visit's user: that user's where Android lets core have it (11 on), else core's. */
    private static PackageManager visitPackages(Context ctx) {
        return com.overdrive.app.util.ShellUser.context(ctx, userId()).getPackageManager();
    }

    /** Whether core has a package manager really for the visit's user (another user, Android 11's createContextAsUser). */
    private static boolean visitsByContext(Context ctx) {
        return com.overdrive.app.util.ShellUser.context(ctx, userId()) != ctx;
    }

    /** Waits for the default HOME to become (or stop being) the launcher. */
    private boolean awaitHome(Context ctx, boolean launcher) {
        long until = SystemClock.elapsedRealtime() + HOME_SETTLE_MS;
        while (true) {
            ComponentName home = HomeRole.current(ctx.getPackageManager());
            boolean is = home != null && LAUNCHER.equals(home.getPackageName());
            if (launcher ? is : (home != null && !is)) return true;
            if (SystemClock.elapsedRealtime() >= until) return false;
            SystemClock.sleep(150);
        }
    }

    /** A context whose package is the shell's, so PackageInstaller records the shell as the installer, as pm does. */
    private Context shell(Context ctx) {
        if (shellContext != null) return shellContext;
        try {
            shellContext = ctx.createPackageContext("com.android.shell", 0);
        } catch (Throwable t) {
            journal.write("shell-context-unavailable", t.toString());
            return ctx;
        }
        return shellContext;
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────────────────────────

    private Context context() {
        try {
            return contexts.get();
        } catch (Throwable t) {
            return null;
        }
    }

    private static int myUserId() {
        return Process.myUid() / 100_000;
    }

    /** The user the head unit runs in front; DiLink runs user 0. */
    private static int userId() {
        try {
            Object u = Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
            return u instanceof Integer ? (Integer) u : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** coldstart: an ahead-of-time look right after what is running now (an install, turning it on). */
    private void aotSoon(String why) {
        aotWhy = why;
        handler.removeCallbacks(aotTask);
        handler.post(aotTask);
    }

    /** coldstart: compiles what is due ({@link LauncherAot}); while the car is driven it looks again later. */
    private void aotCheck() {
        if (stopped) return;
        Context ctx = context();
        if (ctx == null) {
            handler.postDelayed(aotTask, 10_000);
            return;
        }
        long wait;
        try {
            // (and not while OverDrive steps back: dex2oat would land on BYD's camera view or the ACC-on start-up)
            wait = aot.run(ctx, aotWhy, () -> driving() || com.overdrive.app.priority.ReversePriority.held(),
                    userId());
        } catch (Throwable t) {
            journal.write("aot-crashed", t.toString());
            return;
        }
        if (wait > 0) handler.postDelayed(aotTask, wait);
    }

    /**
     * True while the car is in gear or moving, as far as core can tell; an emulator never is, except with the debug
     * builds' scripted car driving ({@code lv2_debug_car} "drive").
     */
    private static boolean driving() {
        try {
            com.overdrive.app.rails.widgets.DebugCarHooks car = com.overdrive.app.rails.widgets.DebugCarHooks.get();
            if (car != null && car.active()) {
                com.overdrive.rails.VehicleSnapshot s = new com.overdrive.rails.VehicleSnapshot();
                car.sample(s, SystemClock.uptimeMillis());
                return s.speedKmh > 1 || (s.gear > com.overdrive.rails.VehicleSnapshot.GEAR_P
                        && s.gear <= com.overdrive.rails.VehicleSnapshot.GEAR_S);
            }
        } catch (Throwable ignored) {
            // The real car's signals below.
        }
        try {
            com.overdrive.app.byd.BydDataCollector c = com.overdrive.app.byd.BydDataCollector.getInstance();
            double kmh = c.readCurrentSpeedKmh();
            int gear = c.readGearNow();
            return (!Double.isNaN(kmh) && kmh > 1)
                    || (gear > com.overdrive.app.monitor.GearMonitor.GEAR_P && gear <= com.overdrive.app.monitor.GearMonitor.GEAR_S);
        } catch (Throwable t) {
            return false;
        }
    }

    private void setPhase(int p) {
        synchronized (lock) {
            phase = p;
        }
    }

    private void note(String event, String detail) {
        String key = event + ":" + detail;
        if (key.equals(lastNote)) return;
        lastNote = key;
        journal.write(event, detail);
    }

    private void record(int action, Outcome o) {
        synchronized (lock) {
            state.lastAction = action;
            state.lastResult = o.result;
            state.lastDetail = o.detail;
            state.lastAtMs = System.currentTimeMillis();
        }
        saveState();
    }

    private void saveState() {
        BundleJournal.State copy;
        synchronized (lock) {
            copy = state.copy();
        }
        journal.save(copy);
    }

    private ComponentName previousHome() {
        String s;
        synchronized (lock) {
            s = state.previousHome;
        }
        return s == null ? null : ComponentName.unflattenFromString(s);
    }

    private void setPreviousHome(String s) {
        synchronized (lock) {
            state.previousHome = s;
        }
        saveState();
    }

    private Boolean wantOn() {
        synchronized (lock) {
            return state.wantOn;
        }
    }

    /** lv2-optin: the launcher has been on (remembered for good): the main app no longer invites the owner to try it. */
    private void markOn(String why) {
        synchronized (lock) {
            if (state.everOn) return;
            state.everOn = true;
        }
        saveState();
        journal.write("ever-on", why);
    }

    private void setWantOn(boolean on) {
        synchronized (lock) {
            state.wantOn = on;
        }
        saveState();
    }

    private boolean signerOk() {
        synchronized (lock) {
            return state.signerOk;
        }
    }

    private void setSignerOk(boolean ok) {
        boolean changed;
        synchronized (lock) {
            changed = state.signerOk != ok;
            state.signerOk = ok;
        }
        if (changed) saveState();
    }

    private void clearFailures() {
        boolean changed;
        synchronized (lock) {
            changed = state.failures != 0 || phase == BundleContract.PHASE_RETRY_WAIT;
            state.failures = 0;
            if (phase == BundleContract.PHASE_RETRY_WAIT) phase = BundleContract.PHASE_IDLE;
        }
        if (changed) saveState();
    }

    /** Whether this very bundle, in this very install of the main app, was refused before. */
    private boolean refusedBefore(Facts f) {
        synchronized (lock) {
            return f.bundle.sha256.equals(state.refusedSha) && f.appUpdatedAt == state.refusedAppUpdate;
        }
    }

    private long removedAtMs() {
        synchronized (lock) {
            return state.removedAtMs;
        }
    }

    private void publish(Context ctx) {
        publish(status(read(ctx)));
    }

    /** Sends the status to every listener when it differs from the last one sent. */
    private void publish(BundleStatus s) {
        String key = s.toString();
        if (key.equals(lastPublished)) return;
        lastPublished = key;
        int n = listeners.beginBroadcast();
        try {
            for (int i = 0; i < n; i++) {
                try {
                    listeners.getBroadcastItem(i).onStatus(s);
                } catch (RemoteException ignored) {
                    // A dead listener drops out by itself.
                }
            }
        } finally {
            listeners.finishBroadcast();
        }
    }

    private static void answer(IBundleListener l, int action, int result, String detail, BundleStatus s) {
        if (l == null) return;
        try {
            l.onResult(action, result, detail, s);
        } catch (RemoteException ignored) {
            // The caller went away.
        }
    }
}
