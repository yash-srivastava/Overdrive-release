package com.overdrive.app.config;

import org.json.JSONObject;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * A hidden Service Mode visit ("Hide OverDrive"): the one check every OverDrive surface makes before it shows, plays
 * or does anything on the car. It is false whenever no hidden visit is active, so callers then behave as before.
 *
 * <p>The camera daemon's state is installed by ServiceModeManager through {@link #apply}. Every other process reads
 * the shared {@code serviceMode} section through {@link #isHiddenInConfig} (cached for {@link #CONFIG_CACHE_MS}), and
 * the app process is also pushed the state by the daemon through {@link #applyInApp}. Listeners run on one ordered
 * background thread, only when the hidden state changes.</p>
 */
public final class ServiceVisit {
    /** Keep recording while the car is driven (default on). */
    public static final String KEEP_DASHCAM = "dashcam";
    /** Keep cabin audio: the clips' audio track and remote listening (default off). */
    public static final String KEEP_CABIN_AUDIO = "cabin_audio";
    /** Keep the visit's phone alerts (default on). */
    public static final String KEEP_ALERTS = "alerts";
    /** The RailsRegistrationProvider method the daemon calls so the app hides or shows its own entry. */
    public static final String PROVIDER_METHOD = "serviceVisit";
    /** The NotificationBus category of the visit's phone alerts. */
    public static final String ALERT_CATEGORY = "service_visit";

    static final long CONFIG_CACHE_MS = 2_000L;

    /** Told when a hidden visit starts (true) or ends (false). */
    public interface Listener {
        void onHiddenChanged(boolean hidden);
    }

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Supplier<JSONObject> DEFAULT_SOURCE =
            () -> UnifiedConfigManager.loadConfig().optJSONObject("serviceMode");

    private static volatile boolean hidden;
    private static volatile JSONObject keep = new JSONObject();
    /** Set once ServiceModeManager installs the state here: this process is the camera daemon, which owns it. */
    private static volatile boolean daemonOwned;
    // Guarded by LOCK.
    private static boolean configRead;
    private static long configReadAtMs;
    private static Supplier<JSONObject> configSource = DEFAULT_SOURCE;
    private static LongSupplier wallClock = System::currentTimeMillis;
    private static LongSupplier monotonicClock = () -> System.nanoTime() / 1_000_000L;
    private static ExecutorService notifier = newNotifier();

    private ServiceVisit() {}

    /** Whether a hidden visit is on, as this process knows it. A volatile read: safe on hot paths. */
    public static boolean isHidden() {
        return hidden;
    }

    /** The visit's keep option (unknown options are false). Meaningful only while {@link #isHidden()}. */
    public static boolean keeps(String option) {
        return keepValue(keep, option);
    }

    /** True only during a hidden visit that does not keep [option]. */
    public static boolean suppresses(String option) {
        return hidden && !keeps(option);
    }

    /**
     * For every process but the camera daemon: whether a hidden visit is on, from the shared config (cached for
     * {@link #CONFIG_CACHE_MS}). When the config can't be read the last good value stays.
     */
    public static boolean isHiddenInConfig() {
        refreshFromConfigIfStale();
        return hidden;
    }

    /** {@link #suppresses} for processes that read the shared config. */
    public static boolean suppressesInConfig(String option) {
        return isHiddenInConfig() && !keeps(option);
    }

    public static void addListener(Listener listener) {
        if (listener != null) LISTENERS.addIfAbsent(listener);
    }

    public static void removeListener(Listener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    /** Camera daemon, ServiceModeManager only: install the visit. Returns whether the hidden state changed. */
    public static boolean apply(boolean nowHidden, JSONObject nowKeep) {
        synchronized (LOCK) {
            daemonOwned = true;
            return installLocked(nowHidden, nowKeep);
        }
    }

    /** App process: the daemon's push (RailsRegistrationProvider {@link #PROVIDER_METHOD}); counts as a fresh read. */
    public static void applyInApp(boolean nowHidden, JSONObject nowKeep) {
        synchronized (LOCK) {
            configRead = true;
            configReadAtMs = monotonicClock.getAsLong();
            installLocked(nowHidden, nowKeep);
        }
    }

    private static void refreshFromConfigIfStale() {
        if (daemonOwned) return;
        synchronized (LOCK) {
            long now = monotonicClock.getAsLong();
            if (configRead && now - configReadAtMs < CONFIG_CACHE_MS) return;
            configReadAtMs = now;
            JSONObject section;
            try {
                section = configSource.get();
            } catch (Throwable unreadable) {
                // Keep the last good value: a transient read failure must not flash OverDrive back on screen.
                return;
            }
            configRead = true;
            // The same rule as LauncherVisit.hiddenIn (rails/bundle/LauncherVisit.java): keep the two in step.
            boolean next = section != null
                    && section.optBoolean("enabled", false)
                    && section.optBoolean("hidden", false)
                    && !section.optBoolean("ending", false)
                    && section.optLong("endsAtEpochMs", 0L) > wallClock.getAsLong();
            installLocked(next, section == null ? null : section.optJSONObject("keep"));
        }
    }

    private static boolean installLocked(boolean nowHidden, JSONObject nowKeep) {
        keep = copy(nowKeep);
        if (hidden == nowHidden) return false;
        hidden = nowHidden;
        final boolean value = nowHidden;
        notifier.execute(() -> {
            for (Listener listener : LISTENERS) {
                try {
                    listener.onHiddenChanged(value);
                } catch (Throwable ignored) {
                    // One listener's failure must not stop the others.
                }
            }
        });
        return true;
    }

    static boolean keepValue(JSONObject keep, String option) {
        if (KEEP_DASHCAM.equals(option)) return keep.optBoolean(KEEP_DASHCAM, true);
        if (KEEP_CABIN_AUDIO.equals(option)) return keep.optBoolean(KEEP_CABIN_AUDIO, false);
        if (KEEP_ALERTS.equals(option)) return keep.optBoolean(KEEP_ALERTS, true);
        return false;
    }

    private static JSONObject copy(JSONObject source) {
        JSONObject copy = new JSONObject();
        if (source == null) return copy;
        for (String option : new String[] {KEEP_DASHCAM, KEEP_CABIN_AUDIO, KEEP_ALERTS}) {
            Object value = source.opt(option);
            if (value instanceof Boolean) {
                try {
                    copy.put(option, value);
                } catch (Exception ignored) {
                    // A boolean with a constant key can't fail.
                }
            }
        }
        return copy;
    }

    private static ExecutorService newNotifier() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ServiceVisit");
            thread.setDaemon(true);
            return thread;
        });
    }

    static void configSourceForTest(Supplier<JSONObject> source) {
        synchronized (LOCK) {
            configSource = source == null ? DEFAULT_SOURCE : source;
        }
    }

    static void clockForTest(LongSupplier clock) {
        synchronized (LOCK) {
            wallClock = clock == null ? System::currentTimeMillis : clock;
            monotonicClock = clock == null ? () -> System.nanoTime() / 1_000_000L : clock;
        }
    }

    /** Waits until every listener call queued so far has run. */
    static void drainForTest() {
        CountDownLatch done = new CountDownLatch(1);
        notifier.execute(done::countDown);
        try {
            done.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    static void resetForTest() {
        // Every listener call queued so far finishes first. shutdownNow alone does not wait for one the old thread
        // has already taken, which would then reach a listener the next test adds. Outside LOCK: a listener may read
        // the visit.
        drainForTest();
        synchronized (LOCK) {
            notifier.shutdownNow();
            notifier = newNotifier();
            LISTENERS.clear();
            hidden = false;
            keep = new JSONObject();
            daemonOwned = false;
            configRead = false;
            configReadAtMs = 0L;
            configSource = DEFAULT_SOURCE;
            wallClock = System::currentTimeMillis;
            monotonicClock = () -> System.nanoTime() / 1_000_000L;
        }
    }
}
