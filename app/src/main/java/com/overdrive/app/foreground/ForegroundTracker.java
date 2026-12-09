package com.overdrive.app.foreground;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.rails.bar.BarTasks;
import com.overdrive.rails.bar.BarApps;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The app in front on display 0, for features in the camera daemon that act on it whether or not the launcher draws
 * the bar: the bar's own task watcher ({@link BarTasks}: the system's task-stack notices, no polling), run on a thread
 * of its own while at least one {@link Listener} is registered, and not at all otherwise.
 *
 * <p>A listener hears each change of the app in front (or of its top activity) once, with whether that app has a
 * launcher icon and whether it came with the firmware; a listener added while the tracker runs hears the app in front at
 * once. {@link #current()} answers without a listener too (one read of the task list).
 */
public final class ForegroundTracker {
    private static final DaemonLogger log = DaemonLogger.getInstance("Foreground");

    /** Hears the app in front. */
    public interface Listener {
        /**
         * The app in front on display 0 changed, or (for a listener just added) is this one. The tracker's thread;
         * keep it short.
         *
         * @param pkg its package
         * @param hasLauncherIcon it has an activity in the app list (MAIN, LAUNCHER)
         * @param preinstalled it came with the firmware (a system app or an update of one); an app the package
         *     manager can't describe counts as one without a launcher icon that came with the firmware
         */
        void onFront(String pkg, boolean hasLauncherIcon, boolean preinstalled);

        /**
         * The same, with the class of the top activity in front ({@code activity}, null when unknown); a listener
         * that tells an app's activities apart overrides this one instead. By default it calls the one above.
         */
        default void onFront(String pkg, @Nullable String activity, boolean hasLauncherIcon, boolean preinstalled) {
            onFront(pkg, hasLauncherIcon, preinstalled);
        }
    }

    /** Where the app in front comes from. */
    interface Source {
        /** Starts watching; {@code onChange} runs on the source's thread when the app in front may have changed. */
        void start(Runnable onChange);

        /** Stops watching; nothing runs on its thread afterwards. */
        void stop();

        /** The package in front on display 0 now, or null when unknown. Any thread. */
        @Nullable
        String readFront();

        /** The top activity's class at the last {@link #readFront}, or null when unknown. */
        @Nullable
        default String frontActivity() {
            return null;
        }

        /** Runs {@code r} on the source's thread, while it runs. */
        void post(Runnable r);
    }

    /** What the package manager says about an app. */
    interface Packages {
        boolean hasLauncherIcon(String pkg);

        boolean preinstalled(String pkg);
    }

    interface Sources {
        Source create();
    }

    private static volatile ForegroundTracker instance =
            new ForegroundTracker(TaskSource::new, new DevicePackages());

    /** Adds {@code l}; the first listener starts the tracker. Any thread; returns at once. */
    public static void addListener(Listener l) {
        instance.add(l);
    }

    /** Removes {@code l}; the last one stops the tracker. Any thread. */
    public static void removeListener(Listener l) {
        instance.remove(l);
    }

    /** The package in front on display 0: the tracked one while a listener runs, else read now; null when unknown. */
    @Nullable
    public static String current() {
        return instance.front();
    }

    /** The class of the top activity in front, as last told to the listeners; null when unknown or not running. */
    @Nullable
    public static String currentActivity() {
        return instance.activity;
    }

    /** Tests: another tracker in place of the daemon's; null puts the daemon's back. */
    static void setForTest(@Nullable ForegroundTracker t) {
        instance = t != null ? t : new ForegroundTracker(TaskSource::new, new DevicePackages());
    }

    // ── One tracker ──────────────────────────────────────────────────────────────────────────────────────────

    private static final long INFO_TTL_MS = 5 * 60_000L;
    private static final int INFO_MAX = 64;

    private final Sources sources;
    private final Packages packages;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    /** The source while a listener runs; null otherwise. Guarded by this. */
    @Nullable private Source source;
    /** A source for {@link #front} without a listener, kept for the next call. Guarded by this. */
    @Nullable private Source reader;
    /** The app in front last told to the listeners; null before the first read. */
    @Nullable private volatile String front;
    /** Its top activity's class, as told; null when unknown. */
    @Nullable private volatile String activity;
    private volatile boolean frontIcon;
    private volatile boolean frontPreinstalled;
    /** package to {launcher icon, preinstalled, read at}; the source's thread. */
    private final Map<String, long[]> info = new LinkedHashMap<String, long[]>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, long[]> eldest) {
            return size() > INFO_MAX;
        }
    };

    ForegroundTracker(Sources sources, Packages packages) {
        this.sources = sources;
        this.packages = packages;
    }

    void add(Listener l) {
        if (l == null) return;
        Source started = null;
        Source running;
        synchronized (this) {
            if (listeners.contains(l)) return;
            listeners.add(l);
            if (source == null) {
                source = started = sources.create();
            }
            running = source;
        }
        if (started != null) {
            log.info("Foreground tracker on");
            started.start(this::changed);
            started.post(this::changed);
            return;
        }
        String pkg = front;
        if (pkg != null) {
            String act = activity;
            boolean icon = frontIcon;
            boolean preinstalled = frontPreinstalled;
            running.post(() -> {
                if (listeners.contains(l) && pkg.equals(front)) tell(l, pkg, act, icon, preinstalled);
            });
        }
    }

    void remove(Listener l) {
        Source stopped = null;
        synchronized (this) {
            if (!listeners.remove(l)) return;
            if (listeners.isEmpty() && source != null) {
                stopped = source;
                source = null;
                front = null;
                activity = null;
            }
        }
        if (stopped != null) {
            stopped.stop();
            log.info("Foreground tracker off");
        }
    }

    @Nullable
    String front() {
        Source reading;
        synchronized (this) {
            if (source != null && front != null) return front;
            reading = source;
            if (reading == null) {
                if (reader == null) reader = sources.create();
                reading = reader;
            }
        }
        try {
            return reading.readFront();
        } catch (Throwable t) {
            return null;
        }
    }

    /** True while a listener keeps the tracker running. */
    synchronized boolean running() {
        return source != null;
    }

    /** The source's thread: reads the app in front and tells every listener when it changed. */
    private void changed() {
        Source s;
        synchronized (this) {
            s = source;
        }
        if (s == null) return;
        String pkg;
        String act;
        try {
            pkg = s.readFront();
            act = s.frontActivity();
        } catch (Throwable t) {
            pkg = null;
            act = null;
        }
        if (pkg == null || (pkg.equals(front) && java.util.Objects.equals(act, activity))) return;
        long[] about = about(pkg);
        boolean icon = about[0] != 0;
        boolean preinstalled = about[1] != 0;
        frontIcon = icon;
        frontPreinstalled = preinstalled;
        activity = act;
        front = pkg;
        for (Listener l : listeners) tell(l, pkg, act, icon, preinstalled);
    }

    private static void tell(Listener l, String pkg, @Nullable String act, boolean icon, boolean preinstalled) {
        try {
            l.onFront(pkg, act, icon, preinstalled);
        } catch (Throwable t) {
            log.warn("Foreground listener failed: " + t);
        }
    }

    /** {launcher icon, preinstalled, read at} for {@code pkg}, from the package manager at most every 5 minutes. */
    private long[] about(String pkg) {
        long now = System.nanoTime() / 1_000_000L;
        long[] a = info.get(pkg);
        if (a != null && now - a[2] < INFO_TTL_MS) return a;
        boolean icon;
        boolean preinstalled;
        try {
            icon = packages.hasLauncherIcon(pkg);
            preinstalled = packages.preinstalled(pkg);
        } catch (Throwable unknown) {
            // Unknown: reported as an app without an icon that came with the firmware.
            icon = false;
            preinstalled = true;
        }
        a = new long[] {icon ? 1 : 0, preinstalled ? 1 : 0, now};
        info.put(pkg, a);
        return a;
    }

    // ── The daemon's source and packages ─────────────────────────────────────────────────────────────────────

    /** The bar's task watcher on a thread of its own. */
    private static final class TaskSource implements Source {
        private final BarApps apps = new BarApps();
        @Nullable private HandlerThread thread;
        @Nullable private Handler handler;
        @Nullable private BarTasks tasks;
        @Nullable private BarTasks readOnly;
        @Nullable private volatile String lastActivity;

        @Override
        public synchronized void start(Runnable onChange) {
            HandlerThread t = com.overdrive.app.daemon.DaemonThreads.handlerThread("OverDriveFront",
                    com.overdrive.app.daemon.DaemonThreads.Work.CONTROL);
            t.start();
            Handler h = new Handler(t.getLooper());
            BarTasks b = new BarTasks(h, onChange, log);
            thread = t;
            handler = h;
            tasks = b;
            h.post(b::start);
        }

        @Override
        public synchronized void stop() {
            Handler h = handler;
            BarTasks b = tasks;
            HandlerThread t = thread;
            handler = null;
            tasks = null;
            thread = null;
            if (h == null) return;
            h.removeCallbacksAndMessages(null);
            h.post(() -> {
                if (b != null) b.stop();
                if (t != null) t.quitSafely();
            });
        }

        @Nullable
        @Override
        public String readFront() {
            Context c = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (c == null) return null;
            BarTasks b;
            synchronized (this) {
                b = tasks;
                if (b == null) {
                    if (readOnly == null) readOnly = new BarTasks(null, () -> { }, log);
                    b = readOnly;
                }
            }
            synchronized (apps) {
                b.read(c, apps);
                lastActivity = b.frontActivity();
                return apps.foreground;
            }
        }

        @Nullable
        @Override
        public String frontActivity() {
            return lastActivity;
        }

        @Override
        public synchronized void post(Runnable r) {
            if (handler != null) handler.post(r);
        }
    }

    private static final class DevicePackages implements Packages {
        @Override
        public boolean hasLauncherIcon(String pkg) {
            PackageManager pm = pm();
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg);
            return !pm.queryIntentActivities(launcher, 0).isEmpty();
        }

        @Override
        public boolean preinstalled(String pkg) {
            try {
                ApplicationInfo ai = pm().getApplicationInfo(pkg, 0);
                return (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
            } catch (PackageManager.NameNotFoundException gone) {
                return false;
            }
        }

        private static PackageManager pm() {
            Context c = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (c == null) throw new IllegalStateException("no context");
            return c.getPackageManager();
        }
    }
}
