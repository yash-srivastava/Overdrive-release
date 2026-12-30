package com.overdrive.app.updater;

import android.content.Context;

import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.NetworkMonitor;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Daemon-owned, opt-in Braveheart release checks with durable request intervals. updnotice: with automatic updates
 * off, the same bounds run a notify-only check for the OverDrive Launcher's update notice ({@link UpdateNotice}),
 * and only while a launcher sees the car on and parked; it never downloads.
 */
public final class AutoUpdateScheduler {
    private static final DaemonLogger logger = DaemonLogger.getInstance("CameraDaemon");
    private static ScheduledExecutorService executor;
    private static final AtomicBoolean checking = new AtomicBoolean(false);
    // updnotice: a launcher's feed came on and one notice check is due soon
    private static final AtomicBoolean kicked = new AtomicBoolean(false);
    /** updnotice: a launcher just started taking snapshots: the notice check looks this long after (it sees the car). */
    private static final long KICK_DELAY_S = 20;
    private static volatile Context appContext;
    private static volatile String lastAdmissionRefusal;

    private AutoUpdateScheduler() {}

    public static synchronized void start(Context context) {
        if (context == null) {
            logger.warn("Auto-update scheduler not started: daemon context is null");
            return;
        }
        if (executor != null) return;
        Context application = context.getApplicationContext();
        final Context app = application != null ? application : context;
        appContext = app;
        executor = Executors.newSingleThreadScheduledExecutor(com.overdrive.app.daemon.DaemonThreads.factory("AutoUpdateCheck", com.overdrive.app.daemon.DaemonThreads.Work.CLOUD));
        // updnotice: the offer the last check kept for the launcher, while still newer than this build
        executor.execute(UpdateNotice::load);
        // Probe on startup; persistent timing bounds requests to 6h/30m/backoff.
        // The five-minute local poll never forces a config reload when disabled.
        executor.scheduleWithFixedDelay(() -> {
            // Non-critical while OverDrive steps back (BYD's camera view, the start-up): the next tick checks.
            if (com.overdrive.app.priority.ReversePriority.held()) return;
            try { checkOnce(app); }
            catch (Throwable t) { logger.error("Auto-update check crashed", t); }
        }, 0, 5, TimeUnit.MINUTES);
        // updnotice: a launcher came (it sees where the car is): its notice check, if due, without the 5-minute wait;
        // and one now, for the launcher that attached before this listener (it is back within a second of the rails)
        com.overdrive.app.rails.host.RailsHost.setFeedOnListener(() -> kickNotice(app));
        kickNotice(app);
    }

    public static synchronized void stop() {
        com.overdrive.app.rails.host.RailsHost.setFeedOnListener(null);
        if (executor != null) executor.shutdownNow();
        executor = null;
        appContext = null;
    }

    private static boolean autoInstallOn() {
        try {
            return UnifiedConfigManager.isAutoUpdateEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    /** updnotice: why the launcher's notice check may not run now, or null when it may. Pure. */
    static String noticeRefusal(boolean autoInstall, boolean mayOffer, boolean parkedOn) {
        if (autoInstall) return "automatic updates on";
        if (!mayOffer) return "no update notice on this core";
        if (!parkedOn) return "no launcher sees the car on and parked";
        return null;
    }

    /** updnotice: one notice check {@link #KICK_DELAY_S} from now (a launcher's feed came on); never the automatic path. */
    private static void kickNotice(Context app) {
        ScheduledExecutorService ex;
        synchronized (AutoUpdateScheduler.class) { ex = executor; }
        if (ex == null || ex.isShutdown() || !kicked.compareAndSet(false, true)) return;
        try {
            ex.schedule(() -> {
                kicked.set(false);
                if (com.overdrive.app.priority.ReversePriority.held()) return;
                try {
                    if (AutoUpdateAttemptState.mayCheck()) checkNotice(app);
                } catch (Throwable t) {
                    logger.error("Update notice check crashed", t);
                }
            }, KICK_DELAY_S, TimeUnit.SECONDS);
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            kicked.set(false);
        }
    }

    /**
     * updnotice: the launcher's update notice's release check, notify only: what it finds is kept in
     * {@link UpdateNotice} (or forgotten), with the same durable 6 h interval and failure backoff as the automatic check.
     * Only with automatic updates off, on a core that may offer one, while a launcher sees the car on and parked.
     */
    private static void checkNotice(Context context) {
        String why;
        try {
            why = noticeRefusal(autoInstallOn(), UpdateNotice.mayOffer(),
                    com.overdrive.app.rails.host.RailsHost.launcherSeesParkedOn());
        } catch (Throwable t) {
            why = "update notice admission unavailable";
        }
        if (why != null) {
            refuse(why);
            return;
        }
        if (!checking.compareAndSet(false, true)) return;
        lastAdmissionRefusal = null;
        logger.info("Update notice: checking the Braveheart release (a launcher sees the car on and parked)");
        final AppUpdater updater;
        try { updater = new AppUpdater(context); }
        catch (Throwable t) {
            checking.set(false);
            logger.error("Update notice: updater initialization failed", t);
            return;
        }
        final AtomicBoolean resolved = new AtomicBoolean(false);
        ScheduledExecutorService owner;
        synchronized (AutoUpdateScheduler.class) { owner = executor; }
        if (owner != null && !owner.isShutdown()) {
            owner.schedule(() -> {
                if (resolved.compareAndSet(false, true)) {
                    logger.warn("Update notice: release check timed out");
                    AutoUpdateAttemptState.checkFailed();
                    updater.cancel();
                    updater.close();
                    checking.set(false);
                }
            }, 90, TimeUnit.SECONDS);
        }
        try {
            updater.checkForUpdate(new AppUpdater.UpdateCallback() {
                @Override public void onUpdateAvailable(String current, String remote, String notes) {
                    if (!resolved.compareAndSet(false, true)) return;
                    onWorker(() -> {
                        UpdateNotice.found(remote, notes);
                        AutoUpdateAttemptState.checkSucceeded(false);
                        done();
                    });
                }
                @Override public void onNoUpdate(String current) {
                    if (!resolved.compareAndSet(false, true)) return;
                    onWorker(() -> {
                        UpdateNotice.forget();
                        AutoUpdateAttemptState.checkSucceeded(false);
                        done();
                    });
                }
                @Override public void onError(String error) {
                    if (!resolved.compareAndSet(false, true)) return;
                    onWorker(() -> {
                        logger.warn("Update notice: release check failed: " + error);
                        AutoUpdateAttemptState.checkFailed();
                        done();
                    });
                }
                private void done() {
                    updater.close();
                    checking.set(false);
                }
            });
        } catch (Throwable t) {
            if (resolved.compareAndSet(false, true)) {
                updater.close();
                checking.set(false);
            }
            AutoUpdateAttemptState.checkFailed();
            logger.error("Update notice: release check could not start", t);
        }
    }

    /** Runs {@code r} on the scheduler's worker (callbacks may come on the main looper), else here. */
    private static void onWorker(Runnable r) {
        ScheduledExecutorService worker;
        synchronized (AutoUpdateScheduler.class) { worker = executor; }
        if (worker != null && !worker.isShutdown()) {
            try {
                worker.execute(r);
                return;
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                // Shutting down: finish here.
            }
        }
        r.run();
    }

    private static void refuse(String reason) {
        if (!reason.equals(lastAdmissionRefusal)) {
            lastAdmissionRefusal = reason;
            logger.info("Auto-update admission refused: " + reason);
        }
    }

    /** Shell UID 2000 cannot use per-UID default-network metering on Android 10. */
    static boolean unmetered() {
        if (appContext == null) {
            refuse("no daemon context/network");
            return false;
        }
        try {
            // NetworkMonitor's shell-side Wi-Fi state works even when the shell
            // has no observable Android default network. Check the outbound
            // route too: wlan0 may retain an IP after traffic moves to cellular.
            if (!NetworkMonitor.isAutoUpdateWifiRoute()) {
                refuse("Wi-Fi route unavailable or cellular network selected (UID 2000)");
                return false;
            }
            // The owner's explicit Unmetered override takes precedence even
            // over the AP's metered hint. Evaluate all three inputs together.
            if (!NetworkMonitor.isAutoUpdateWifiOwnerUnmetered(appContext)) {
                refuse("owner Wi-Fi metering setting unknown or metered (UID 2000)");
                return false;
            }
            return true;
        } catch (Throwable t) {
            refuse("shell Wi-Fi network state unavailable (UID 2000)");
            logger.warn("Auto-update Wi-Fi admission unavailable: " + t);
            return false;
        }
    }

    /** Metadata queries may run while driving, but not with automatic updates off. */
    private static boolean mayQueryRelease() {
        try {
            // loadConfig() has an mtime-gated cache; do not force disk reads every poll.
            if (!UnifiedConfigManager.isAutoUpdateEnabled()) {
                refuse("automatic updates switched off");
                return false;
            }
            if (!AppUpdater.CHANNEL_BRAVEHEART.equals(UnifiedConfigManager.getUpdateChannel())) {
                refuse("not on Braveheart channel");
                return false;
            }
            if (CameraDaemon.isPublicMode()) {
                refuse("public mode");
                return false;
            }
            if (!unmetered()) return false;
            return true;
        } catch (Throwable t) {
            refuse("release admission unavailable");
            logger.warn("Auto-update release check admission unavailable: " + t);
            return false;
        }
    }

    /** Recheck before streaming and before any destructive handoff. */
    private static boolean mayInstall() {
        if (UpdateHold.isHeld()) {
            refuse("a hidden Service Mode visit holds updates");
            return false;
        }
        if (!mayQueryRelease()) return false;
        if (UnifiedConfigManager.isVehicleOnOnlyMode()) {
            refuse("Vehicle-ON-only mode shuts down when ACC turns off");
            return false;
        }
        if (!CameraDaemon.isSafeForAutomaticUpdate()) {
            refuse("ACC off for 30 minutes, recording idle and Sentry off required");
            return false;
        }
        lastAdmissionRefusal = null;
        return true;
    }

    private static void checkOnce(Context context) {
        // The gate is durable; do not fork route/SSID probes every five minutes
        // while the next allowed metadata request is hours away.
        if (!AutoUpdateAttemptState.mayCheck()) return;
        // updnotice: with automatic updates off, the launcher's update notice is the only one that asks
        if (!autoInstallOn()) {
            checkNotice(context);
            return;
        }
        if (!mayQueryRelease() || !checking.compareAndSet(false, true)) return;
        logger.info("Auto-update: checking Braveheart release on unmetered network (UID "
                + android.os.Process.myUid() + ")");
        final AppUpdater updater;
        try { updater = new AppUpdater(context); }
        catch (Throwable t) {
            checking.set(false);
            logger.error("Auto-update initialization failed", t);
            return;
        }
        final AtomicBoolean resolved = new AtomicBoolean(false);
        ScheduledExecutorService owner;
        synchronized (AutoUpdateScheduler.class) { owner = executor; }
        if (owner != null && !owner.isShutdown()) {
            owner.schedule(() -> {
                if (resolved.compareAndSet(false, true)) {
                    logger.warn("Auto-update release check timed out");
                    AutoUpdateAttemptState.checkFailed();
                    updater.cancel();
                    updater.close();
                    checking.set(false);
                }
            }, 90, TimeUnit.SECONDS);
        }
        try {
            updater.checkForUpdate(new AppUpdater.UpdateCallback() {
                @Override public void onUpdateAvailable(String current, String remote, String notes) {
                    if (!resolved.compareAndSet(false, true)) return;
                    // Callback runs on the main looper. ACC/DiLink 5 probing
                    // is blocking and must occur on the daemon worker.
                    ScheduledExecutorService worker;
                    synchronized (AutoUpdateScheduler.class) { worker = executor; }
                    if (worker == null || worker.isShutdown()) { finish(false); return; }
                    try {
                        worker.execute(() -> installAvailable(remote));
                    } catch (java.util.concurrent.RejectedExecutionException rejected) {
                        finish(false);
                    }
                }
                private void installAvailable(String remote) {
                    if (!updater.isEligibleForAutomaticInstall()) {
                        // Release-label eligibility is established before any APK
                        // bytes are fetched. It is not a deterministic APK verdict
                        // and must never poison the per-digest rejection latch.
                        String digest = updater.automaticAssetDigest();
                        if (digest.matches("sha256:[0-9a-f]{64}")) {
                            AutoUpdateAttemptState.checkSucceeded(false);
                        } else {
                            AutoUpdateAttemptState.checkFailed();
                        }
                        logger.info("Auto-update: version or digest not eligible: " + remote);
                        finish(false);
                        return;
                    }
                    if (updater.wasAutomaticAssetAttempted()
                            || AutoUpdateAttemptState.isRejected(updater.automaticAssetDigest())) {
                        AutoUpdateAttemptState.checkSucceeded(false);
                        logger.info("Auto-update: asset already attempted or rejected; skipping " + remote);
                        finish(false);
                        return;
                    }
                    // Recheck in 30 minutes if parking or network blocks installation.
                    AutoUpdateAttemptState.checkSucceeded(true);
                    if (!mayInstall()) {
                        logger.info("Auto-update: available " + remote
                                + " deferred (ACC, recording, Sentry or network admission)");
                        finish(false);
                        return;
                    }
                    if (!AppUpdater.tryBeginInstall()) {
                        logger.info("Auto-update: another install is in flight");
                        finish(false);
                        return;
                    }
                    if (updater.getUpdateStorageError() != null) {
                        logger.warn("Auto-update: insufficient storage");
                        AutoUpdateAttemptState.checkFailed();
                        finish(true);
                        return;
                    }
                    logger.info("Auto-update: downloading candidate " + remote);
                    try {
                        updater.downloadAndInstall(new AppUpdater.InstallCallback() {
                            @Override public void onProgress(String message) {
                                logger.info("Auto-update: " + message);
                            }
                            @Override public void onDownloadProgress(int percent) { }
                            @Override public void onSuccess() { finish(true); }
                            @Override public void onError(String error) {
                                // Callback is on the main looper: ACC probing runs on the worker.
                                ScheduledExecutorService worker;
                                synchronized (AutoUpdateScheduler.class) { worker = executor; }
                                if (worker == null || worker.isShutdown()) { finish(true); return; }
                                try {
                                    worker.execute(() -> {
                                        boolean deferred = (error != null
                                                && error.startsWith("Automatic update deferred:"))
                                                || !mayInstall();
                                        logger.warn("Auto-update "
                                                + (deferred ? "deferred: " : "failed: ") + error);
                                        // A deferral after the download started backs off 3/6/12/24 h
                                        // across restarts; pre-download gates keep the 30-minute interval.
                                        if (deferred) AutoUpdateAttemptState.downloadDeferred();
                                        else AutoUpdateAttemptState.checkFailed();
                                        finish(true);
                                    });
                                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                                    finish(true);
                                }
                            }
                        }, AutoUpdateScheduler::mayInstall);
                    } catch (Throwable t) {
                        logger.error("Auto-update download could not start", t);
                        AutoUpdateAttemptState.checkFailed();
                        finish(true);
                    }
                }
                @Override public void onNoUpdate(String current) {
                    if (resolved.compareAndSet(false, true)) {
                        logger.info("Auto-update: no newer Braveheart asset");
                        AutoUpdateAttemptState.checkSucceeded(false);
                        finish(false);
                    }
                }
                @Override public void onError(String error) {
                    if (resolved.compareAndSet(false, true)) {
                        logger.warn("Auto-update release check failed: " + error);
                        AutoUpdateAttemptState.checkFailed();
                        finish(false);
                    }
                }
                private void finish(boolean ownsInstall) {
                    if (ownsInstall) AppUpdater.endInstall();
                    updater.close();
                    checking.set(false);
                }
            });
        } catch (Throwable t) {
            if (resolved.compareAndSet(false, true)) {
                updater.close();
                checking.set(false);
            }
            AutoUpdateAttemptState.checkFailed();
            logger.error("Auto-update release check could not start", t);
        }
    }
}
