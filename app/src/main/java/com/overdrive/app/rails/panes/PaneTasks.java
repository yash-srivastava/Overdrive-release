package com.overdrive.app.rails.panes;

import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.overdrive.rails.panes.PanesContract;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Android's task, focus and IME services as the panes need them, through the shell UID's own entry points (the same
 * calls {@code am} and {@code wm} make). Android 10 names stacks, Android 12 root tasks: both are tried. Every call
 * fails soft: null, false or -1, never an exception.
 */
final class PaneTasks {
    private PaneTasks() {}

    /** One root task (Android 10: stack) on a display. */
    static final class Root {
        final int id;
        final int displayId;
        final boolean visible;
        final int[] tasks;
        @Nullable final ComponentName top;
        /** WindowConfiguration's activity type: 1 standard, 2 home, 3 recents, 4 assistant; 0 unknown. */
        final int activityType;
        /** Its tasks' base activities as flattened component names (Android's task names); empty when unknown. */
        final String[] names;

        Root(int id, int displayId, boolean visible, int[] tasks, @Nullable ComponentName top, int activityType,
                String[] names) {
            this.id = id;
            this.displayId = displayId;
            this.visible = visible;
            this.tasks = tasks;
            this.top = top;
            this.activityType = activityType;
            this.names = names;
        }

        /** Whether it holds a task of pane app {@code pkg} (its top activity's or a task's base activity's). */
        boolean holdsPackage(@Nullable String pkg) {
            if (pkg == null) return false;
            if (top != null && pkg.equals(PaneMap.packageOf(top))) return true;
            for (String n : names) {
                ComponentName c = n == null ? null : ComponentName.unflattenFromString(n);
                if (c != null && pkg.equals(PaneMap.packageOf(c))) return true;
            }
            return false;
        }

        /** An ordinary app's root: never a home, recents or assistant stack. */
        boolean standard() {
            return activityType == 0 || activityType == 1;
        }

        boolean holds(int taskId) {
            for (int t : tasks) if (t == taskId) return true;
            return false;
        }

        int topTask() {
            return tasks.length == 0 ? -1 : tasks[tasks.length - 1];
        }
    }

    private static volatile Object atm;
    private static volatile Object am;
    private static volatile Object imm;
    private static volatile Method startAsUser;
    private static volatile Method allRoots;
    private static volatile boolean resolved;

    private static void resolve() {
        if (resolved) return;
        synchronized (PaneTasks.class) {
            if (resolved) return;
            try {
                atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            } catch (Throwable ignored) {
                atm = null;
            }
            try {
                am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
                for (Method m : am.getClass().getMethods()) {
                    if (m.getName().equals("startActivityAsUser") && m.getParameterTypes().length == 11) startAsUser = m;
                }
            } catch (Throwable ignored) {
                am = null;
            }
            Object svc = atm != null ? atm : am;
            if (svc != null) {
                for (String name : new String[] {"getAllStackInfos", "getAllRootTaskInfos"}) {
                    try {
                        allRoots = svc.getClass().getMethod(name);
                        break;
                    } catch (Throwable ignored) {
                        // The other generation's name.
                    }
                }
            }
            try {
                Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                        .invoke(null, "input_method");
                imm = Class.forName("com.android.internal.view.IInputMethodManager$Stub")
                        .getMethod("asInterface", IBinder.class).invoke(null, b);
            } catch (Throwable ignored) {
                imm = null;
            }
            resolved = true;
        }
    }

    private static Object tasks() {
        resolve();
        return atm != null ? atm : am;
    }

    /** The activity task manager (Android 10+) or activity manager, for listener registration; null when absent. */
    @Nullable
    static Object service() {
        return tasks();
    }

    /** Every root task, top first per display; null when unreadable (never evidence of anything). */
    @Nullable
    static List<Root> roots() {
        Object svc = tasks();
        Method m = allRoots;
        if (svc == null || m == null) return null;
        try {
            Object res = m.invoke(svc);
            if (!(res instanceof List)) return null;
            List<?> list = (List<?>) res;
            ArrayList<Root> out = new ArrayList<>(list.size());
            for (Object info : list) {
                if (info == null) continue;
                Object id = field(info, "stackId");
                if (!(id instanceof Integer)) id = field(info, "taskId");
                Object display = field(info, "displayId");
                Object visible = field(info, "visible");
                Object ids = field(info, "taskIds");
                if (!(ids instanceof int[])) ids = field(info, "childTaskIds");
                Object top = field(info, "topActivity");
                Object names = field(info, "taskNames");
                if (!(names instanceof String[])) names = field(info, "childTaskNames");
                if (!(id instanceof Integer) || !(display instanceof Integer)) continue;
                out.add(new Root((Integer) id, (Integer) display, Boolean.TRUE.equals(visible),
                        ids instanceof int[] ? (int[]) ids : new int[0],
                        top instanceof ComponentName ? (ComponentName) top : null, activityType(info),
                        names instanceof String[] ? (String[]) names : new String[0]));
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The activity type of a stack or root task info, from its configuration; 0 when unreadable. */
    private static int activityType(Object info) {
        try {
            Object config = field(info, "configuration");
            if (config == null) return 0;
            Object wc = config.getClass().getField("windowConfiguration").get(config);
            Object t = wc.getClass().getMethod("getActivityType").invoke(wc);
            return t instanceof Integer ? (Integer) t : 0;
        } catch (Throwable unreadable) {
            return 0;
        }
    }

    /** The root holding {@code taskId}, or null. */
    @Nullable
    static Root rootOf(List<Root> roots, int taskId) {
        if (roots == null || taskId <= 0) return null;
        for (Root r : roots) if (r.holds(taskId)) return r;
        return null;
    }

    /** The front visible root on {@code displayId} whose top app is not one of {@code skip}; null when none. */
    @Nullable
    static Root front(List<Root> roots, int displayId, String... skip) {
        if (roots == null) return null;
        outer:
        for (Root r : roots) {
            if (r.displayId != displayId || !r.visible || r.tasks.length == 0 || !r.standard()) continue;
            String pkg = r.top == null ? null : r.top.getPackageName();
            for (String s : skip) if (s != null && s.equals(pkg)) continue outer;
            return r;
        }
        return null;
    }

    /** The visible front root on {@code displayId} of any type (the launcher may be a home stack), or null. */
    @Nullable
    static Root rawFront(@Nullable List<Root> roots, int displayId) {
        if (roots == null) return null;
        for (Root r : roots) if (r.displayId == displayId && r.visible && r.tasks.length > 0) return r;
        return null;
    }

    /** The display of the input focus (the focused root's), or -1. */
    static int focusedDisplay() {
        Object svc = tasks();
        if (svc == null) return -1;
        for (String name : new String[] {"getFocusedStackInfo", "getFocusedRootTaskInfo"}) {
            try {
                Object info = svc.getClass().getMethod(name).invoke(svc);
                Object d = info == null ? null : field(info, "displayId");
                return d instanceof Integer ? (Integer) d : -1;
            } catch (NoSuchMethodException other) {
                // Other generation.
            } catch (Throwable t) {
                return -1;
            }
        }
        return -1;
    }

    /** Moves root {@code rootId} (and its tasks) to {@code displayId}; true once dispatched. */
    static boolean moveRoot(int rootId, int displayId) {
        Object svc = tasks();
        if (svc == null || rootId < 0 || displayId < 0) return false;
        for (String name : new String[] {"moveStackToDisplay", "moveRootTaskToDisplay"}) {
            try {
                svc.getClass().getMethod(name, int.class, int.class).invoke(svc, rootId, displayId);
                return true;
            } catch (NoSuchMethodException other) {
                // Other generation.
            } catch (Throwable refused) {
                return false;
            }
        }
        return false;
    }

    /**
     * Moves root {@code rootId}'s tasks to the default display's background: each into a new full-screen root at the
     * bottom, so the display's front task (the launcher) stays in front and resumed. Android 10's call; false where it
     * is missing or refused. A root Android didn't find is left alone without an error: callers check what is left.
     */
    static boolean moveRootToBack(int rootId) {
        Object svc = tasks();
        if (svc == null || rootId < 0) return false;
        try {
            svc.getClass().getMethod("moveTasksToFullscreenStack", int.class, boolean.class).invoke(svc, rootId, false);
            return true;
        } catch (Throwable missingOrRefused) {
            return false;
        }
    }

    /**
     * projpane: BYD's physical orientation of the head unit's panel (IWindowManager.getPhysicalWindowOrientation, BYD
     * firmware only; what the projection receivers read before they turn the screen): 0 or 2 landscape, 1 or 3
     * upright; null where Android has no such call.
     */
    @Nullable
    static Integer physicalOrientation() {
        // One reader for the panes and the rotate toggle.
        return com.overdrive.app.byd.ScreenOrientation.physical();
    }

    /** Gives input focus to {@code taskId}'s display and task. */
    static boolean focusTask(int taskId) {
        Object svc = tasks();
        if (svc == null || taskId <= 0) return false;
        try {
            svc.getClass().getMethod("setFocusedTask", int.class).invoke(svc, taskId);
            return true;
        } catch (Throwable ignored) {
            // Fall back to the root.
        }
        Root r = rootOf(roots(), taskId);
        if (r == null) return false;
        for (String name : new String[] {"setFocusedStack", "setFocusedRootTask"}) {
            try {
                svc.getClass().getMethod(name, int.class).invoke(svc, r.id);
                return true;
            } catch (NoSuchMethodException other) {
                // Other generation.
            } catch (Throwable refused) {
                return false;
            }
        }
        return false;
    }

    /** Closes a task (as swiping it away in Recents). */
    static boolean removeTask(int taskId) {
        Object svc = tasks();
        if (svc == null || taskId <= 0) return false;
        try {
            Object r = svc.getClass().getMethod("removeTask", int.class).invoke(svc, taskId);
            return !(r instanceof Boolean) || (Boolean) r;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Brings {@code taskId} to the front of its display without an animation. */
    static boolean toFront(int taskId) {
        Object svc = tasks();
        if (svc == null || taskId <= 0) return false;
        Bundle options = noAnimation();
        for (Method m : svc.getClass().getMethods()) {
            if (!m.getName().equals("moveTaskToFront")) continue;
            Class<?>[] p = m.getParameterTypes();
            try {
                if (p.length == 5) {
                    m.invoke(svc, null, "com.android.shell", taskId, 0, options);
                    return true;
                }
                if (p.length == 4 && p[0] == int.class) {
                    m.invoke(svc, taskId, 0, options, null);
                    return true;
                }
                if (p.length == 3 && p[0] == int.class) {
                    m.invoke(svc, taskId, 0, options);
                    return true;
                }
            } catch (Throwable refused) {
                return false;
            }
        }
        return false;
    }

    /**
     * Options for a move without a transition: a custom animation with no resources. It only needs a package name,
     * so a context that answers just that stands in for one (this process has no shell context of its own).
     */
    @Nullable
    private static Bundle noAnimation() {
        try {
            Context pkg = new android.content.ContextWrapper(null) {
                @Override
                public String getPackageName() {
                    return "com.android.shell";
                }
            };
            return ActivityOptions.makeCustomAnimation(pkg, 0, 0).toBundle();
        } catch (Throwable t) {
            return null;
        }
    }

    /** The launcher entry of {@code pkg}, or null. */
    @Nullable
    static ComponentName launcherEntry(Context ctx, String pkg) {
        try {
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            return i == null ? null : i.getComponent();
        } catch (Throwable t) {
            return null;
        }
    }

    /** The activity's info, or null. */
    @Nullable
    static ActivityInfo activityInfo(Context ctx, ComponentName c) {
        try {
            return ctx.getPackageManager().getActivityInfo(c, 0);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return null;
        }
    }

    /** Android's own resizeability of an activity: false only when it declares RESIZE_MODE_UNRESIZEABLE. */
    static boolean resizeable(@Nullable ActivityInfo info) {
        if (info == null) return true;
        try {
            Field f = ActivityInfo.class.getField("resizeMode");
            return f.getInt(info) != 0;
        } catch (Throwable unknown) {
            return true;
        }
    }

    /**
     * Whether Android runs the activity in size compatibility mode: not resizeable, with a fixed orientation or aspect
     * ratio ({@code ActivityRecord.shouldUseSizeCompatMode}). Android then keeps the size the activity got on the first
     * display it ran on, on every display it moves to: started in a pane, it stays pane-sized full screen. Unknown
     * counts as resizeable.
     */
    static boolean sizeCompat(@Nullable ActivityInfo info) {
        if (info == null) return false;
        try {
            Object rz = ActivityInfo.class.getMethod("isResizeableMode", int.class)
                    .invoke(null, ActivityInfo.class.getField("resizeMode").getInt(info));
            if (!(rz instanceof Boolean) || (Boolean) rz) return false;
            Object pip = ActivityInfo.class.getMethod("supportsPictureInPicture").invoke(info);
            if (pip instanceof Boolean && (Boolean) pip) return false;
        } catch (Throwable unknown) {
            if (resizeable(info)) return false;
        }
        try {
            Object fixed = ActivityInfo.class.getMethod("isFixedOrientation").invoke(info);
            Object ratio = ActivityInfo.class.getMethod("hasFixedAspectRatio").invoke(info);
            return Boolean.TRUE.equals(fixed) || Boolean.TRUE.equals(ratio);
        } catch (Throwable unknown) {
            switch (info.screenOrientation) {
                case ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE:
                case ActivityInfo.SCREEN_ORIENTATION_PORTRAIT:
                case ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE:
                case ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT:
                case ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:
                case ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT:
                case ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE:
                case ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT:
                case ActivityInfo.SCREEN_ORIENTATION_LOCKED:
                    return true;
                default:
                    return false;
            }
        }
    }

    /**
     * panefit: an activity's shape for its pane's fit ({@link com.overdrive.rails.panes.PaneFit}{@code .SHAPE_*}):
     * whether Android runs it in size compatibility mode, and the orientation it declares. 0 when unknown.
     */
    static int shape(@Nullable ActivityInfo info) {
        if (info == null) return 0;
        int s = com.overdrive.rails.panes.PaneFit.orientationShape(info.screenOrientation);
        if (sizeCompat(info)) s |= com.overdrive.rails.panes.PaneFit.SHAPE_SIZE_COMPAT;
        return s;
    }

    /** Whether Android lets the shell start {@code intent} on {@code displayId}. Unknown counts as allowed. */
    static boolean startAllowed(Context ctx, int displayId, Intent intent) {
        try {
            android.app.ActivityManager m = ctx.getSystemService(android.app.ActivityManager.class);
            return m == null || m.isActivityStartAllowedOnDisplay(ctx, displayId, intent);
        } catch (Throwable unknown) {
            return true;
        }
    }

    /**
     * panenav: Android's START_SWITCHES_CANCELED. For a few seconds after HOME (and on BYD's units while the reverse
     * camera is up) only the front app may start activities: Android queues the shell's start instead of running it,
     * and the head unit was seen dropping it (a pane stayed empty for 40 s after reversing).
     */
    static final int START_SWITCHES_CANCELED = 100;

    /** panenav: whether start result {@code r} means Android held the start back instead of running it. */
    static boolean heldBack(int r) {
        return r == START_SWITCHES_CANCELED;
    }

    /**
     * panehealth: debug builds only, for the emulator: while the scratch file {@code lv2_pane_hold} exists, a pane's
     * start reads as held back, as BYD's head units answer while their camera view is up. The emulator's shell holds
     * STOP_APP_SWITCHES, so Android never holds its starts there. Read only when a start is made.
     */
    private static boolean debugHeld() {
        if (!com.overdrive.app.BuildConfig.DEBUG) return false;
        try {
            return new java.io.File(com.overdrive.app.util.ScratchRoot.path("lv2_pane_hold")).isFile();
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /**
     * panenav: of a display's roots, top first, the ones under the first that holds the pane's app ({@code isApp}) and
     * are not the app's: an app it replaced, or one a held-back start brought in under it. Left there, it showed in
     * the tile as the pane's app as soon as the app went full screen or ended. None while the app isn't there.
     */
    static <R> List<R> under(List<R> here, java.util.function.Predicate<R> isApp) {
        ArrayList<R> out = new ArrayList<>(1);
        boolean below = false;
        for (R r : here) {
            if (isApp.test(r)) below = true;
            else if (below) out.add(r);
        }
        return out;
    }

    /**
     * paneapps: whether a root on {@code rootDisplay} (of {@code tasks} tasks, top task {@code topTask}) is the screen a
     * pane's start of its app opened on the head unit: just one task, an ordinary app's (never a home), the pane app's
     * ({@code holdsApp}), and either the task the pane learned for this start ({@code paneTask}, which the app's own
     * start took along) or one that wasn't on the head unit before the start ({@code before}): a task of the app the
     * owner had there already is not the start's.
     */
    static boolean openedForStart(int rootDisplay, int tasks, boolean standard, boolean holdsApp, int topTask,
            int paneTask, java.util.Set<Integer> before) {
        if (rootDisplay != android.view.Display.DEFAULT_DISPLAY || tasks != 1 || !standard || !holdsApp || topTask <= 0) {
            return false;
        }
        return topTask == paneTask || !before.contains(topTask);
    }

    /**
     * paneapps: whether a pane that shows takes its app back from a root on {@code rootDisplay}: just the app's one task,
     * an ordinary app's, where nothing shows it: the head unit's background (not {@code visible}), or a pane
     * ({@code onPane}) that is hidden ({@code paneShows} false). Never from the head unit's front, a pane that shows,
     * the cluster or any other display.
     */
    static boolean takesBack(int rootDisplay, boolean visible, int tasks, boolean standard, boolean onPane,
            boolean paneShows) {
        return staysAway(rootDisplay, visible, tasks, standard, onPane, paneShows) == null;
    }

    /**
     * paneleft: why a pane that shows does not take its app back from that root ({@link #takesBack}), for the log; null
     * when it does.
     */
    @Nullable
    static String staysAway(int rootDisplay, boolean visible, int tasks, boolean standard, boolean onPane,
            boolean paneShows) {
        if (tasks != 1) return tasks + " tasks in its root";
        if (!standard) return "not an ordinary app's task";
        if (rootDisplay == android.view.Display.DEFAULT_DISPLAY) return visible ? "it shows on the head unit" : null;
        if (onPane) return paneShows ? "another pane shows it" : null;
        return "on a display that is not a pane";
    }

    /**
     * panestay: whether the task Android refused on a pane's display ({@code ITaskStackListener
     * .onActivityLaunchOnSecondaryDisplayFailed}) is the pane's own app: its task, or a task whose base or top screen is
     * the pane's package. Another app opened from it (a browser for a link, a share target) is not.
     */
    static boolean refusedOwn(int task, int paneTask, @Nullable String panePkg, @Nullable String topPkg,
            @Nullable String basePkg) {
        if (task > 0 && task == paneTask) return true;
        return panePkg != null && (panePkg.equals(topPkg) || panePkg.equals(basePkg));
    }

    /**
     * paneedit: what made a screen of the pane's app open on the head unit, for the log and the bring-back cap: the
     * driver's tap in the pane or typing (its keyboard up) within {@code windowMs} before {@code now}, named as the log
     * says it ("after a tap in the pane 420 ms before", "while its keyboard was up"); null when neither, the app opened
     * it by itself. {@code touchedAt} and {@code imeAt} are uptime ms, 0 for never.
     */
    @Nullable
    static String refusedCause(long touchedAt, long imeAt, long now, long windowMs) {
        long sinceTouch = touchedAt > 0 ? now - touchedAt : -1L;
        if (sinceTouch >= 0 && sinceTouch <= windowMs) return "after a tap in the pane " + sinceTouch + " ms before";
        long sinceIme = imeAt > 0 ? now - imeAt : -1L;
        if (sinceIme >= 0 && sinceIme <= windowMs) return "while its keyboard was up";
        return null;
    }

    /**
     * panestay: why a screen Android refused on a pane's display and opened on the head unit stays there, for the log;
     * null when it comes back to the pane. It comes back for the pane's own app ({@link #refusedOwn}) while the pane runs
     * it, opens it, or (a moment before the notice) saw it leave; never for a phone projection receiver (its screens move
     * through takeScreen), never after Full screen was asked, and at most {@code maxTakes} times a minute.
     */
    @Nullable
    static String refusedStays(boolean projection, int phase, boolean hasApp, boolean own, int takes, int maxTakes) {
        if (projection) return "a phone projection app";
        if (!hasApp) return "the pane holds no app";
        if (phase == PanesContract.PHASE_PROMOTED) return "Full screen was asked";
        if (phase != PanesContract.PHASE_RUNNING
                && phase != PanesContract.PHASE_LAUNCHING
                && phase != PanesContract.PHASE_MOVED) {
            return "the pane's app is not running here";
        }
        if (!own) return "another app";
        if (takes >= maxTakes) return "it came back " + takes + " times this minute";
        return null;
    }

    /** paneleft: the display a pane's app went to, for the log. */
    static String whereName(int display, boolean visible, boolean onPane, boolean paneShows) {
        if (display == android.view.Display.DEFAULT_DISPLAY) {
            return visible ? "the head unit (in front)" : "the head unit's background";
        }
        if (onPane) return "another pane (display " + display + (paneShows ? ", shown)" : ", hidden)");
        return "display " + display;
    }

    /**
     * Starts {@code intent} on {@code displayId} as the shell, in process ({@code am start-activity}'s own call),
     * falling back to the {@code am} command. Returns Android's start result: 0..3 started or brought forward,
     * {@link #START_SWITCHES_CANCELED} held back, negative refused, {@link Integer#MIN_VALUE} when neither path ran.
     */
    static int start(Intent intent, int displayId, int userId) {
        if (debugHeld()) return START_SWITCHES_CANCELED; // panehealth: the emulator stands in for a BYD hold
        resolve();
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(displayId);
        Bundle options = o.toBundle();
        Method m = startAsUser;
        if (am != null && m != null) {
            try {
                Object r = m.invoke(am, null, "com.android.shell", intent, null, null, null, 0, 0, null, options, userId);
                return r instanceof Integer ? (Integer) r : 0;
            } catch (Throwable fallback) {
                // Shell fallback below.
            }
        }
        ComponentName c = intent.getComponent();
        if (c == null) return Integer.MIN_VALUE;
        String out = shell(4_000L, "/system/bin/am", "start-activity", "--user", Integer.toString(userId),
                "--display", Integer.toString(displayId), "-f", Integer.toString(intent.getFlags()),
                "-n", c.flattenToString(), "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER);
        if (out == null) return Integer.MIN_VALUE;
        if (out.contains("Error") || out.contains("Exception")) return -1;
        return out.contains("brought to the front") || out.contains("not started") ? 2 : 0;
    }

    /** The IME window's visible height on the head unit, or 0; -1 when unreadable. */
    static int imeHeight() {
        resolve();
        Object s = imm;
        if (s == null) return -1;
        try {
            Object h = s.getClass().getMethod("getInputMethodWindowVisibleHeight").invoke(s);
            return h instanceof Integer ? (Integer) h : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * paneime: the line for a pane's keyboard on the head unit coming up ({@code now} px high) or going, from the
     * height the watchdog last published ({@code was}); null while it stays as it was.
     */
    @Nullable
    static String imeChange(int was, int now) {
        if ((was > 0) == (now > 0)) return null;
        return now > 0 ? "keyboard up on the head unit (" + now + " px)" : "keyboard down";
    }

    /** Lets the IME show on a trusted pane display (Android 11+); false where Android refuses. */
    static boolean imeOnDisplay(int displayId, boolean on) {
        try {
            Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "window");
            Object wm = Class.forName("android.view.IWindowManager$Stub").getMethod("asInterface", IBinder.class)
                    .invoke(null, b);
            for (Method m : wm.getClass().getMethods()) {
                if (m.getName().equals("setShouldShowIme") && m.getParameterTypes().length == 2) {
                    m.invoke(wm, displayId, on);
                    return true;
                }
                if (m.getName().equals("setDisplayImePolicy") && m.getParameterTypes().length == 2) {
                    m.invoke(wm, displayId, on ? 0 /* DISPLAY_IME_POLICY_LOCAL */ : 1 /* FALLBACK_DISPLAY */);
                    return true;
                }
            }
        } catch (Throwable refused) {
            // Untrusted display (Android 10), or no such call.
        }
        return false;
    }

    /** Whether a process of {@code pkg} runs. */
    static boolean processAlive(Context ctx, String pkg) {
        if (pkg == null) return false;
        try {
            android.app.ActivityManager m = ctx.getSystemService(android.app.ActivityManager.class);
            List<android.app.ActivityManager.RunningAppProcessInfo> list = m == null ? null
                    : m.getRunningAppProcesses();
            if (list == null) return false;
            for (android.app.ActivityManager.RunningAppProcessInfo p : list) {
                if (p.pkgList != null) for (String s : p.pkgList) if (pkg.equals(s)) return true;
            }
        } catch (Throwable ignored) {
            // Unknown: not alive.
        }
        return false;
    }

    /**
     * projpane-diag: the pid of {@code pkg}'s own process (named as the package, else one named {@code pkg:…}), from
     * the activity manager's process list, or from {@code pidof} where that list has none; -1 when none runs or neither
     * is readable.
     */
    static int pidOf(@Nullable Context ctx, @Nullable String pkg) {
        if (pkg == null || pkg.isEmpty()) return -1;
        int sub = -1;
        try {
            android.app.ActivityManager m = ctx == null ? null
                    : ctx.getSystemService(android.app.ActivityManager.class);
            List<android.app.ActivityManager.RunningAppProcessInfo> list = m == null ? null
                    : m.getRunningAppProcesses();
            if (list != null) {
                for (android.app.ActivityManager.RunningAppProcessInfo p : list) {
                    if (p == null || p.pid <= 0 || p.processName == null) continue;
                    if (p.processName.equals(pkg)) return p.pid;
                    if (sub < 0 && p.processName.startsWith(pkg + ":")) sub = p.pid;
                }
            }
        } catch (Throwable unreadable) {
            // pidof below.
        }
        return sub > 0 ? sub : firstPid(shell(1_000L, "pidof", pkg));
    }

    /** The first pid in {@code pidof}'s output ("812 1043"), or -1. */
    static int firstPid(@Nullable String out) {
        if (out == null) return -1;
        String s = out.trim();
        int end = 0;
        while (end < s.length() && end < 10 && Character.isDigit(s.charAt(end))) end++;
        if (end == 0 || end > 9 || (end < s.length() && !Character.isWhitespace(s.charAt(end)))) return -1;
        int pid = Integer.parseInt(s.substring(0, end));
        return pid > 0 ? pid : -1;
    }

    /**
     * projpane-diag: service {@code service}'s own dump with {@code args} ({@code dumpsys window <name>}), read in this
     * process (no dumpsys process): at most {@code maxBytes}, within {@code timeoutMs}; null when unreadable or late.
     */
    @Nullable
    static String dump(String service, String[] args, int maxBytes, long timeoutMs) {
        IBinder b;
        try {
            Object o = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, service);
            b = o instanceof IBinder ? (IBinder) o : null;
        } catch (Throwable t) {
            return null;
        }
        if (b == null) return null;
        android.os.ParcelFileDescriptor[] pipe;
        try {
            pipe = android.os.ParcelFileDescriptor.createPipe();
        } catch (Throwable t) {
            return null;
        }
        try (android.os.ParcelFileDescriptor in = pipe[0]) {
            try (android.os.ParcelFileDescriptor out = pipe[1]) {
                // One way: the service writes into its own copy of the write end and closes it when done; ours closes
                // here, so the end of its dump is the end of the pipe.
                b.dumpAsync(out.getFileDescriptor(), args);
            }
            return readAll(in.getFileDescriptor(), maxBytes, timeoutMs);
        } catch (Throwable t) {
            return null;
        }
    }

    @Nullable
    private static String readAll(java.io.FileDescriptor fd, int maxBytes, long timeoutMs) throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        android.system.StructPollfd poll = new android.system.StructPollfd();
        poll.fd = fd;
        poll.events = (short) android.system.OsConstants.POLLIN;
        android.system.StructPollfd[] polls = {poll};
        byte[] buf = new byte[8192];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(8192);
        while (out.size() < maxBytes) {
            long left = deadline - SystemClock.uptimeMillis();
            if (left <= 0) return null;
            poll.revents = 0;
            if (android.system.Os.poll(polls, (int) left) == 0) return null;
            int n = android.system.Os.read(fd, buf, 0, Math.min(buf.length, maxBytes - out.size()));
            if (n <= 0) break;
            out.write(buf, 0, n);
        }
        return out.toString("UTF-8");
    }

    @Nullable
    private static Object field(Object target, String name) {
        try {
            return target.getClass().getField(name).get(target);
        } catch (Throwable absent) {
            return null;
        }
    }

    /** Runs a command, returning its output or null on timeout or failure. */
    @Nullable
    static String shell(long timeoutMs, String... cmd) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            java.io.InputStream in = p.getInputStream();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            long deadline = SystemClock.uptimeMillis() + timeoutMs;
            byte[] buf = new byte[1024];
            while (SystemClock.uptimeMillis() < deadline) {
                while (in.available() > 0) {
                    int n = in.read(buf);
                    if (n > 0) out.write(buf, 0, n);
                }
                if (p.waitFor(20, TimeUnit.MILLISECONDS)) break;
            }
            while (in.available() > 0) {
                int n = in.read(buf);
                if (n <= 0) break;
                out.write(buf, 0, n);
            }
            if (p.isAlive()) {
                p.destroyForcibly();
                return null;
            }
            return out.toString("UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }

    static List<Root> none() {
        return Collections.emptyList();
    }
}
