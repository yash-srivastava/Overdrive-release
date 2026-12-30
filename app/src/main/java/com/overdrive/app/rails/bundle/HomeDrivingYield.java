package com.overdrive.app.rails.bundle;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import androidx.annotation.Nullable;

import com.overdrive.app.foreground.ForegroundTracker;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.bundle.BundleContract;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * #2193: OverDrive Launcher as the default home while the car is out of P.
 *
 * <p>On head units whose car service blocks apps that are not distraction-optimised while driving (BYD100F: AOSP
 * CarService covers the screen's full-screen task with SystemUI's ActivityBlockingActivity and only honours the flag
 * for system apps, #1002), the launcher is covered too. The block screen's "Exit app" starts HOME, which is the
 * launcher, which is blocked again: a loop. Core does not lift or work around the block. While the block screen covers
 * the launcher and the launcher is the default home, it brings the head unit's own home (a system app the car allows
 * while driving) to the front, at most a few times in a few seconds. Back in P, when that home is still what is on screen, it
 * presses Home once so the launcher comes back. HOME itself never moves. Head units without that block screen, and
 * owners who don't use the launcher as the home, are never watched.
 */
public final class HomeDrivingYield {
    private static final DaemonLogger log = DaemonLogger.getInstance("HomeDrivingYield");

    static final String BLOCKING_PACKAGE = "com.android.systemui";
    static final String BLOCKING_ACTIVITY = "com.android.systemui.car.activity.ActivityBlockingActivity";
    /** The block screen's intent extras ("package/class" of the activity it covers, and of its task's root). */
    static final String EXTRA_BLOCKED = "blocked_activity";
    static final String EXTRA_ROOT = "root_activity_name";

    /** A second look after a yield, in case the first start did not take. */
    static final long VERIFY_MS = 1_500L;
    /** P must hold this long before the launcher is brought back (no flapping on P-R-D while parking). */
    static final long PARKED_SETTLE_MS = 2_000L;
    /** At most this many yields in {@link #YIELD_WINDOW_MS}: one that keeps not taking stops instead of spinning. */
    static final int MAX_YIELDS = 3;
    static final long YIELD_WINDOW_MS = 10_000L;

    private static final int GEAR_P = com.overdrive.app.monitor.GearMonitor.GEAR_P;

    /** The decisions, without Android. One thread (the worker's). */
    static final class Rules {
        enum Action { NONE, YIELD, GIVE_UP }

        private final ArrayDeque<Long> yields = new ArrayDeque<>();
        private boolean gaveUp;
        @Nullable private String yieldedTo;

        static boolean isBlockingScreen(@Nullable String pkg, @Nullable String activity) {
            return BLOCKING_PACKAGE.equals(pkg) && BLOCKING_ACTIVITY.equals(activity);
        }

        /** The package of a flattened component ("pkg/cls", also URI-escaped "pkg%2Fcls"), or null. */
        @Nullable
        static String packageOf(@Nullable String flat) {
            if (flat == null) return null;
            String s = flat.replace("%2F", "/").replace("%2f", "/").trim();
            int slash = s.indexOf('/');
            return slash > 0 ? s.substring(0, slash) : null;
        }

        /**
         * The package the block screen covers: its own extras first, else the task right behind it on the display
         * (the block screen starts on top of the task it blocks).
         */
        @Nullable
        static String blockedPackage(@Nullable String blockedExtra, @Nullable String rootExtra,
                @Nullable String taskBehind) {
            String p = packageOf(blockedExtra);
            if (p == null) p = packageOf(rootExtra);
            return p != null ? p : taskBehind;
        }

        /** The first of the ranked homes the car can allow while driving (a system app), or null. */
        @Nullable
        static String chooseStockHome(List<String> rankedComponents, Predicate<String> systemPackage) {
            for (String c : rankedComponents) {
                String p = packageOf(c);
                if (p == null || BundleContract.LAUNCHER_PACKAGE.equals(p)) continue;
                if (systemPackage.test(p)) return c;
            }
            return null;
        }

        /** The block screen covers {@code blockedPkg}: whether to bring {@code stockHome} forward. */
        Action onBlocked(@Nullable String blockedPkg, boolean launcherIsHome, @Nullable String stockHome, long now) {
            if (!BundleContract.LAUNCHER_PACKAGE.equals(blockedPkg) || !launcherIsHome || stockHome == null) {
                return Action.NONE;
            }
            while (!yields.isEmpty() && now - yields.peekFirst() > YIELD_WINDOW_MS) yields.pollFirst();
            if (yields.isEmpty()) gaveUp = false;
            if (yields.size() >= MAX_YIELDS) {
                if (gaveUp) return Action.NONE;
                gaveUp = true;
                return Action.GIVE_UP;
            }
            yields.addLast(now);
            yieldedTo = packageOf(stockHome);
            return Action.YIELD;
        }

        /**
         * The car has been in P a moment ({@code stillParked}): whether to press Home for the launcher, which is only
         * when this yielded and the home it brought is still what is on screen ({@code front}). P ends the episode.
         */
        boolean onParked(boolean stillParked, boolean launcherIsHome, @Nullable String front) {
            if (!stillParked) return false;
            boolean back = yieldedTo != null && launcherIsHome && yieldedTo.equals(front);
            yieldedTo = null;
            gaveUp = false;
            yields.clear();
            return back;
        }

        boolean yielded() {
            return yieldedTo != null;
        }

        /**
         * Service Mode: a hidden visit ended out of P with the launcher made the home again while {@code stockPkg} (the
         * head unit's home the visit brought forward) is on screen. P then brings the launcher back as after a yield.
         */
        void handedBack(@Nullable String stockPkg) {
            if (stockPkg != null) yieldedTo = stockPkg;
        }

        /** Whether apps are covered now: a head unit with the block screen, out of P ({@code gear} -1: unknown yet). */
        static boolean blocksApps(@Nullable Boolean hasBlockingScreen, int gear, int gearP) {
            return Boolean.TRUE.equals(hasBlockingScreen) && gear != -1 && gear != gearP;
        }
    }

    // ── The daemon's side ────────────────────────────────────────────────────────────────────────────────────────

    private static final class Worker {
        static final ScheduledExecutorService EXEC = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HomeDrivingYield");
            t.setDaemon(true);
            return t;
        });
    }

    private static final Rules rules = new Rules();
    private static final Object lock = new Object();
    /** Guarded by lock. */
    private static boolean listening;
    @Nullable private static volatile Context context;
    private static volatile int lastGear = -1;
    @Nullable private static volatile Boolean hasBlockingScreen;

    private static final ForegroundTracker.Listener LISTENER = new ForegroundTracker.Listener() {
        @Override
        public void onFront(String pkg, boolean hasLauncherIcon, boolean preinstalled) {
        }

        @Override
        public void onFront(String pkg, @Nullable String activity, boolean hasLauncherIcon, boolean preinstalled) {
            if (Rules.isBlockingScreen(pkg, activity)) schedule(HomeDrivingYield::evaluate, 0L);
        }
    };

    private HomeDrivingYield() {}

    /**
     * From the HOME watch (bundle thread, every round): watches the screen while the launcher is the front user's
     * default home on a head unit that has the car's block screen; otherwise not at all.
     */
    static void watch(Context core) {
        Context ctx = core != null ? com.overdrive.app.util.ShellUser.context(core) : null;
        boolean want = ctx != null && hasBlockingScreen(ctx) && launcherIsHome(ctx.getPackageManager());
        boolean add;
        boolean remove;
        synchronized (lock) {
            if (ctx != null) context = ctx;
            add = want && !listening;
            remove = !want && listening;
            listening = want;
        }
        if (add) {
            log.info("the launcher is the home on a head unit that blocks apps while driving; watching for the block");
            ForegroundTracker.addListener(LISTENER);
        } else if (remove) {
            log.info("stopped watching (the launcher is not the home)");
            ForegroundTracker.removeListener(LISTENER);
        }
    }

    /**
     * Gear edges from the daemon's gear monitor. P is looked at even when the watch stopped: the head unit's home this
     * brought forward may have taken HOME meanwhile (the watch stops when the launcher isn't the home), and then the
     * episode would never end.
     */
    public static void onGear(int gear) {
        lastGear = gear;
        if (gear == GEAR_P) schedule(HomeDrivingYield::parked, PARKED_SETTLE_MS);
    }

    /**
     * Service Mode: a hidden visit ended out of P and the launcher is the home again, with {@code stockHome} ("package/
     * class", or a package: the head unit's home the visit brought forward) on screen. Home is pressed once P has held,
     * if that home is still in front ({@link #parked}); out of P nothing is pressed, so the car's block screen never
     * meets the launcher. Any thread; returns at once.
     */
    static void homeAtPark(@Nullable Context core, @Nullable String stockHome) {
        Context ctx = core != null ? com.overdrive.app.util.ShellUser.context(core) : null;
        if (ctx != null) context = ctx;
        String pkg = Rules.packageOf(stockHome);
        String stock = pkg != null ? pkg : stockHome;
        schedule(() -> {
            rules.handedBack(stock);
            log.info("a Service Mode visit ended out of P; Home is pressed for the launcher once in P if " + stock
                    + " is still on screen");
        }, 0L);
    }

    /**
     * #home-key: out of P on a head unit whose car service blocks apps while driving, where the launcher would be
     * covered: our bar's Home then goes to whoever has HOME, as always. Any thread.
     */
    public static boolean blocksAppsNow() {
        return Rules.blocksApps(hasBlockingScreen, lastGear, GEAR_P);
    }

    private static void schedule(Runnable r, long delayMs) {
        try {
            Worker.EXEC.schedule(() -> {
                try {
                    r.run();
                } catch (Throwable t) {
                    log.warn("check failed: " + t);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            log.warn("could not schedule a check: " + t.getMessage());
        }
    }

    /** Worker: the block screen is in front; brings the head unit's home forward if it covers the launcher. */
    private static void evaluate() {
        Context ctx = context;
        if (ctx == null) return;
        synchronized (lock) {
            if (!listening) return;
        }
        Front f = readFront();
        if (f == null || !Rules.isBlockingScreen(f.topPackage, f.topActivity)) return;
        String blocked = Rules.blockedPackage(f.blockedExtra, f.rootExtra, f.behindPackage);
        PackageManager pm = ctx.getPackageManager();
        boolean ours = launcherIsHome(pm);
        String stock = stockHome(pm);
        switch (rules.onBlocked(blocked, ours, stock, android.os.SystemClock.elapsedRealtime())) {
            case YIELD: {
                ShellCmd.Result r = ShellCmd.run(15_000, "/system/bin/am", "start", "--user", "" + userId(),
                        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME", "-n", stock);
                log.info("the car's block screen covers the launcher (home) out of P; " + stock
                        + " brought forward (" + r.brief() + ")");
                schedule(HomeDrivingYield::evaluate, VERIFY_MS);
                break;
            }
            case GIVE_UP:
                log.warn("the block screen still covers the launcher after " + MAX_YIELDS + " tries in "
                        + YIELD_WINDOW_MS / 1000 + " s; leaving it for now");
                break;
            default:
                if (BundleContract.LAUNCHER_PACKAGE.equals(blocked) && ours && stock == null) {
                    log.warn("the block screen covers the launcher, but the head unit has no system home to show");
                }
                break;
        }
    }

    /** Worker: P has held a moment; the launcher comes back if the head unit's home this brought is still in front. */
    private static void parked() {
        Context ctx = context;
        if (ctx == null || !rules.yielded()) return;
        boolean stillParked = lastGear == GEAR_P;
        String front = ForegroundTracker.current();
        boolean ours = launcherIsHome(ctx.getPackageManager());
        if (rules.onParked(stillParked, ours, front)) {
            ShellCmd.Result r = ShellCmd.run(15_000, "/system/bin/am", "start", "--user", "" + userId(),
                    "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME");
            log.info("in P again with " + front + " still on screen; Home pressed for the launcher (" + r.brief() + ")");
        } else if (stillParked && !ours) {
            // #home-key: the home brought forward took HOME while it was in front; the bundle puts it back.
            log.info("in P again, but the launcher isn't the home any more (" + front + " on screen); HOME is put back");
            LauncherBundle.onYieldEndedWithoutHome(front);
        } else if (stillParked) {
            log.info("in P again; " + front + " is on screen, left as it is");
        }
    }

    private static boolean launcherIsHome(PackageManager pm) {
        ComponentName home = HomeRole.current(pm);
        return home != null && BundleContract.LAUNCHER_PACKAGE.equals(home.getPackageName());
    }

    @Nullable
    private static String stockHome(PackageManager pm) {
        List<ComponentName> homes = HomeRole.stockHomes(pm, null);
        java.util.ArrayList<String> flat = new java.util.ArrayList<>(homes.size());
        for (ComponentName c : homes) flat.add(c.flattenToString());
        return Rules.chooseStockHome(flat, pkg -> {
            try {
                ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                return (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
            } catch (PackageManager.NameNotFoundException | RuntimeException gone) {
                return false;
            }
        });
    }

    /** Whether this head unit has the car service's block screen (read once). */
    private static boolean hasBlockingScreen(Context ctx) {
        Boolean known = hasBlockingScreen;
        if (known != null) return known;
        boolean has;
        try {
            ctx.getPackageManager().getActivityInfo(new ComponentName(BLOCKING_PACKAGE, BLOCKING_ACTIVITY), 0);
            has = true;
        } catch (PackageManager.NameNotFoundException absent) {
            has = false;
        } catch (RuntimeException unknown) {
            return false; // asked again at the next HOME watch round
        }
        hasBlockingScreen = has;
        return has;
    }

    private static int userId() {
        try {
            Object u = Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
            return u instanceof Integer ? (Integer) u : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    // ── Display 0's front task, with the block screen's extras ──────────────────────────────────────────────────

    private static final class Front {
        String topPackage;
        String topActivity;
        String blockedExtra;
        String rootExtra;
        String behindPackage;
    }

    @Nullable private static Method getTasks;

    @Nullable
    private static Front readFront() {
        try {
            com.overdrive.app.shell.HiddenApiBypass.INSTANCE.bypass();
            Object atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            Object raw = tasks(atm);
            if (!(raw instanceof List)) return null;
            Front f = null;
            for (Object t : (List<?>) raw) {
                Object display = field(t, "displayId");
                if (display instanceof Integer && (Integer) display != 0) continue;
                ComponentName top = component(t, "topActivity");
                if (top == null) top = component(t, "baseActivity");
                if (top == null) continue;
                if (f == null) {
                    f = new Front();
                    f.topPackage = top.getPackageName();
                    f.topActivity = top.getClassName();
                    Object base = field(t, "baseIntent");
                    if (base instanceof Intent) {
                        try {
                            f.blockedExtra = ((Intent) base).getStringExtra(EXTRA_BLOCKED);
                            f.rootExtra = ((Intent) base).getStringExtra(EXTRA_ROOT);
                        } catch (Throwable noExtras) {
                            // The task behind says it.
                        }
                    }
                    continue;
                }
                f.behindPackage = top.getPackageName();
                break;
            }
            return f;
        } catch (Throwable t) {
            log.warn("could not read the tasks: " + t);
            return null;
        }
    }

    /** IActivityTaskManager.getTasks, its intents' extras kept where this Android lets the caller ask for them. */
    private static Object tasks(Object atm) throws Exception {
        Method m = getTasks;
        if (m == null) {
            for (Method c : atm.getClass().getMethods()) {
                if (!"getTasks".equals(c.getName())) continue;
                Class<?>[] p = c.getParameterTypes();
                boolean known = p.length == 1 && p[0] == int.class
                        || p.length == 3 && p[0] == int.class && p[1] == boolean.class && p[2] == boolean.class
                        || p.length == 4 && p[0] == int.class && p[1] == boolean.class && p[2] == boolean.class
                        && p[3] == int.class;
                if (known && (m == null || p.length > m.getParameterTypes().length)) m = c;
            }
            if (m == null) throw new NoSuchMethodException("getTasks");
            getTasks = m;
        }
        switch (m.getParameterTypes().length) {
            case 1: return m.invoke(atm, 8);
            case 3: return m.invoke(atm, 8, false, true);
            default: return m.invoke(atm, 8, false, true, -1 /* INVALID_DISPLAY: every display */);
        }
    }

    @Nullable
    private static ComponentName component(Object o, String name) {
        Object v = field(o, name);
        return v instanceof ComponentName ? (ComponentName) v : null;
    }

    @Nullable
    private static Object field(Object o, String name) {
        try {
            return o.getClass().getField(name).get(o);
        } catch (Throwable t) {
            return null;
        }
    }
}
