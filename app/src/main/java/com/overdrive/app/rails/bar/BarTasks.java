package com.overdrive.app.rails.bar;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.bar.BarApps;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * The app in front on display 0 and the running ones, for the dock's live underline and the Home highlight.
 *
 * <p>A task stack listener (the system's own change notices, no polling) marks the list dirty; a read 80 ms after the
 * last notice coalesces a transition's burst into one {@code getTasks} call. The bar also reads {@link #FIRST_READ_MS}
 * after a burst's first notice ({@code onEarly}), for the top band to know a new app in front at once: Android 13 sends
 * notices for most of a second while some apps open, which held the read back that long. The listener is a plain
 * Binder that answers every ITaskStackListener call the same way, so it works whatever methods this Android version's
 * interface has.
 * Bar state thread; {@link com.overdrive.app.foreground.ForegroundTracker} runs its own on its thread, for features
 * that need the app in front whether or not the bar is drawn.
 */
public final class BarTasks {
    static final long COALESCE_MS = 80L;
    /** A burst's first notice is read this soon too (the notices of its first moment together). */
    static final long FIRST_READ_MS = 20L;
    private static final int MAX_TASKS = 32;
    private static final String DESCRIPTOR = "android.app.ITaskStackListener";

    @Nullable private final Handler handler;
    private final Runnable onChange;
    /** Runs {@link #FIRST_READ_MS} after a burst's first notice too; null: only at its end. */
    @Nullable private final Runnable onEarly;
    private final DaemonLogger log;
    private Object atm;
    private Object listener;
    private boolean registered;
    @Nullable private String homePackage;
    private long homeCheckedAt = -1L;
    /** The top activity's class in display 0's front task at the last {@link #read}; null when unknown. */
    @Nullable private volatile String frontActivity;
    /** The notices of the burst under way (binder threads and the handler's). */
    private final Burst burst = new Burst();

    /** When a burst of notices reads the tasks: soon after its first notice, and once it has gone quiet. Pure. */
    static final class Burst {
        private long firstAt = -1L;
        private int notices;

        /** A notice at now; true when it starts a burst (read it soon). */
        synchronized boolean notice(long now) {
            notices++;
            if (firstAt >= 0L) return false;
            firstAt = now;
            return true;
        }

        /** The burst went quiet at now: how long it lasted (ms) and how many notices, for the log; it is over. */
        synchronized long[] end(long now) {
            long[] r = {firstAt >= 0L ? now - firstAt : 0L, notices};
            firstAt = -1L;
            notices = 0;
            return r;
        }
    }

    private final Runnable early = new Runnable() {
        @Override
        public void run() {
            Runnable r = onEarly;
            if (r != null) r.run();
        }
    };

    private final Runnable changed = new Runnable() {
        @Override
        public void run() {
            long[] b = burst.end(android.os.SystemClock.uptimeMillis());
            if (com.overdrive.app.BuildConfig.DEBUG && onEarly != null && b[1] > 1) {
                log.info("Bar tasks: " + b[1] + " notices over " + b[0] + " ms (read at its start and its end)");
            }
            onChange.run();
        }
    };

    private final Binder binder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) {
                if (handler == null) return true;
                if (burst.notice(android.os.SystemClock.uptimeMillis()) && onEarly != null) {
                    handler.postDelayed(early, FIRST_READ_MS);
                }
                handler.removeCallbacks(changed);
                handler.postDelayed(changed, COALESCE_MS);
                return true;
            }
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (Exception e) {
                return false;
            }
        }
    };

    /**
     * {@code onChange} runs on {@code handler}'s thread, a moment after the tasks change. Without a handler it only
     * {@link #read}s.
     */
    public BarTasks(@Nullable Handler handler, Runnable onChange, DaemonLogger log) {
        this(handler, onChange, null, log);
    }

    /** {@link #BarTasks(Handler, Runnable, DaemonLogger)}, and {@code onEarly} a moment after a burst's first notice. */
    public BarTasks(@Nullable Handler handler, Runnable onChange, @Nullable Runnable onEarly, DaemonLogger log) {
        this.handler = handler;
        this.onChange = onChange;
        this.onEarly = onEarly;
        this.log = log;
        binder.attachInterface(null, DESCRIPTOR);
    }

    /** Starts listening for task changes. Its handler's thread. */
    public void start() {
        if (registered || handler == null) return;
        try {
            Object a = service();
            Class<?> itf = Class.forName(DESCRIPTOR);
            listener = Proxy.newProxyInstance(itf.getClassLoader(), new Class<?>[]{itf}, (proxy, m, args) -> {
                switch (m.getName()) {
                    case "asBinder": return binder;
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return args != null && args.length == 1 && proxy == args[0];
                    case "toString": return "OverDriveBarTasks";
                    default: return null;
                }
            });
            a.getClass().getMethod("registerTaskStackListener", itf).invoke(a, listener);
            registered = true;
        } catch (Throwable t) {
            log.warn("Bar tasks: no task listener (" + BarSystem.describe(t) + "); the dock shows no live apps");
        }
    }

    /** Stops listening. Its handler's thread. */
    public void stop() {
        if (handler != null) {
            handler.removeCallbacks(early);
            handler.removeCallbacks(changed);
        }
        burst.end(0L);
        if (!registered) return;
        registered = false;
        try {
            Object a = service();
            a.getClass().getMethod("unregisterTaskStackListener", Class.forName(DESCRIPTOR)).invoke(a, listener);
        } catch (Throwable ignored) {
            // The system drops it with this process.
        }
    }

    /** Reads the tasks now into out (fullscreen is the caller's). */
    public void read(Context context, BarApps out) {
        out.foreground = null;
        out.foregroundHome = false;
        out.running = new String[0];
        frontActivity = null;
        try {
            Object a = service();
            Object raw = getTasks(a);
            if (!(raw instanceof List)) return;
            List<?> tasks = (List<?>) raw;
            ArrayList<String> running = new ArrayList<>(tasks.size());
            for (Object t : tasks) {
                String pkg = packageOf(t);
                if (pkg == null) continue;
                int display = intField(t, "displayId", 0);
                if (out.foreground == null && display == 0) {
                    out.foreground = pkg;
                    frontActivity = activityOf(t);
                }
                boolean live = boolField(t, "isRunning", intField(t, "numRunning", 1) > 0);
                if (live && !running.contains(pkg)) running.add(pkg);
            }
            out.running = running.toArray(new String[0]);
            String home = home(context);
            out.foregroundHome = home != null && home.equals(out.foreground);
        } catch (Throwable t) {
            // Unknown: an empty list draws no underlines.
        }
    }

    /** The default home app's package, re-resolved at most once a minute. */
    @Nullable
    String home(Context context) {
        long now = android.os.SystemClock.uptimeMillis();
        if (homeCheckedAt >= 0 && now - homeCheckedAt < 60_000L) return homePackage;
        homeCheckedAt = now;
        try {
            PackageManager pm = context.getPackageManager();
            ResolveInfo ri = pm.resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                    PackageManager.MATCH_DEFAULT_ONLY);
            homePackage = ri != null && ri.activityInfo != null ? ri.activityInfo.packageName : null;
        } catch (Throwable t) {
            homePackage = null;
        }
        return homePackage;
    }

    void homeChanged() {
        homeCheckedAt = -1L;
    }

    /** The top activity's class in display 0's front task at the last {@link #read}, or null when unknown. */
    @Nullable
    public String frontActivity() {
        return frontActivity;
    }

    /** IActivityTaskManager.getTasks as this Android has it; looked up once. */
    @Nullable private java.lang.reflect.Method getTasks;

    /**
     * The running tasks, most recent first: {@code getTasks(max)} on Android 10 and 11; Android 12 adds
     * (filterOnlyVisibleRecents, keepIntentExtra) and 13 a display id as well (INVALID_DISPLAY: every display, as
     * before), so the app in front is known for the top band there too.
     */
    private Object getTasks(Object a) throws Exception {
        java.lang.reflect.Method m = getTasks;
        if (m == null) {
            for (java.lang.reflect.Method c : a.getClass().getMethods()) {
                if (!"getTasks".equals(c.getName())) continue;
                Class<?>[] p = c.getParameterTypes();
                boolean known = p.length == 1 && p[0] == int.class
                        || p.length == 3 && p[0] == int.class && p[1] == boolean.class && p[2] == boolean.class
                        || p.length == 4 && p[0] == int.class && p[1] == boolean.class && p[2] == boolean.class
                        && p[3] == int.class;
                if (known && (m == null || p.length < m.getParameterTypes().length)) m = c;
            }
            if (m == null) throw new NoSuchMethodException("getTasks");
            getTasks = m;
        }
        switch (m.getParameterTypes().length) {
            case 1: return m.invoke(a, MAX_TASKS);
            case 3: return m.invoke(a, MAX_TASKS, false, false);
            default: return m.invoke(a, MAX_TASKS, false, false, -1 /* INVALID_DISPLAY */);
        }
    }

    private Object service() throws Exception {
        Object a = atm;
        if (a != null) return a;
        BarSystem.bypassHiddenApi();
        try {
            a = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
        } catch (Throwable notQ) {
            a = null;
        }
        if (a == null) {
            IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "activity_task");
            if (b != null) {
                a = Class.forName("android.app.IActivityTaskManager$Stub").getMethod("asInterface", IBinder.class)
                        .invoke(null, b);
            }
        }
        if (a == null) a = BarSystem.activityManager();
        atm = a;
        return a;
    }

    @Nullable
    private static String activityOf(Object task) {
        Object top = field(task, "topActivity");
        return top instanceof ComponentName ? ((ComponentName) top).getClassName() : null;
    }

    @Nullable
    private static String packageOf(Object task) {
        try {
            Object top = field(task, "topActivity");
            if (top instanceof ComponentName) return ((ComponentName) top).getPackageName();
            Object base = field(task, "baseActivity");
            if (base instanceof ComponentName) return ((ComponentName) base).getPackageName();
        } catch (Throwable ignored) {
            // Unknown task shape.
        }
        return null;
    }

    @Nullable
    private static Object field(Object o, String name) {
        try {
            Field f = o.getClass().getField(name);
            return f.get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int intField(Object o, String name, int fallback) {
        Object v = field(o, name);
        return v instanceof Integer ? (Integer) v : fallback;
    }

    private static boolean boolField(Object o, String name, boolean fallback) {
        Object v = field(o, name);
        return v instanceof Boolean ? (Boolean) v : fallback;
    }
}
