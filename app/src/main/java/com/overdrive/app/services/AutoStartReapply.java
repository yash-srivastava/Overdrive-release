package com.overdrive.app.services;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import com.overdrive.app.auth.PinSession;
import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.overlay.SetupGuideDialog;
import com.overdrive.app.util.BydDataCacheWhitelist;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Opt-in: re-applies BYD's "Disable Auto-Start" switch by itself after an install or update.
 *
 * <p>On DiLink 3, BYD wipes the auto-start whitelist on every install/update,
 * and only its own dialog can change it ({@code ACCESS_APPOPSDATA} is signature-only).
 * This drives {@link AutoStartEnabler} once per install: screen on, parked,
 * at most {@link #MAX_ATTEMPTS} attempts, then the setup guide takes over again.
 * The guide stays away only while this can act (see {@code SetupGuidePolicy}), so every
 * change in that is passed to {@link SetupGuideDialog#recheck()}.
 *
 * <p>DiLink 5 has no dialog: every app launch applies the step through the daemon (see
 * {@link #applyOnDiLink5Launch}). After an update that apply is the re-apply, once an earlier
 * install had the step done.
 */
public final class AutoStartReapply {

    private static final String TAG = "AutostartReapply";
    private static final String PREFS = "overdrive_setup";
    private static final String KEY_ENABLED = "autostart_reapply_enabled";
    private static final String KEY_DONE_INSTALL = "autostart_reapply_done_install";
    private static final String KEY_ATTEMPT_INSTALL = "autostart_reapply_attempt_install";
    private static final String KEY_ATTEMPTS = "autostart_reapply_attempts";
    /** Install whose automatic re-apply succeeded and hasn't been announced yet (0: none). */
    private static final String KEY_NOTICE_INSTALL = "autostart_reapply_notice_install";

    private static final long FIRST_CHECK_DELAY_MS = 20_000L;
    private static final long RECHECK_MS = 60_000L;
    private static final long GATE_RECHECK_MS = 5 * 60_000L;
    private static final int MAX_ATTEMPTS = 3;
    private static final long MIN_ATTEMPT_SPACING_MS = 120_000L;
    private static final long PIN_RETURN_GRACE_MS = 60_000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);
    private static final Runnable CHECK = AutoStartReapply::check;

    // Main thread only.
    private static long lastAttemptElapsed = -MIN_ATTEMPT_SPACING_MS;
    // Main thread only: CHECK is posted (see schedule).
    private static boolean checkQueued;
    private static volatile Boolean available;
    // DiLink 5, this process: launch applies still running, and whether the last one failed.
    private static final AtomicInteger DI5_RUNNING = new AtomicInteger();
    private static volatile boolean diLink5Failed;

    private AutoStartReapply() {
    }

    /** BYD's dialog exists here and the DiLink 5 daemon path is not the one in use. */
    public static boolean isAvailable(Context context) {
        if (DiLink5Platform.isSelected()) return false;
        Boolean cached = available;
        if (cached != null) return cached;
        boolean found;
        try {
            found = context.getPackageManager().resolveActivity(
                    SetupGuideDialog.buildAppStartManagementIntent(), 0) != null;
        } catch (Throwable t) {
            return false;
        }
        available = found;
        return found;
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
        Log.i(TAG, "re-apply after updates " + (enabled ? "enabled" : "disabled"));
        // The guide owns the initial step when enabling on an unconfirmed install.
        // Disabling also cancels any queued automatic check.
        cancelCheck();
    }

    /** This install hasn't used up its automatic attempts. */
    public static boolean hasAttemptsLeft(Context context) {
        long install = currentInstall(context);
        return install > 0L && attemptsFor(context, install) < MAX_ATTEMPTS;
    }

    /**
     * The guide stepped aside for the connected service: make sure a check is coming. Enabling this
     * from the guide queues none, so a failed button run would otherwise leave nothing to wait on.
     * Main thread.
     */
    public static void ensureScheduled() {
        if (!checkQueued && !IN_FLIGHT.get()) schedule(FIRST_CHECK_DELAY_MS);
    }

    /** The switch was confirmed off for this install (by the guide's button or by this class). */
    public static boolean isDoneForCurrentInstall(Context context) {
        long install = currentInstall(context);
        return install > 0L && prefs(context).getLong(KEY_DONE_INSTALL, 0L) == install;
    }

    /**
     * Once per install: true when this class (not the guide's button) re-applied the switch for the
     * current install and that hasn't been announced yet. The guide no longer appears after such an
     * update, so the app shows a short notice instead. Consumes the notice; main thread.
     */
    public static boolean takeDoneNotice(Context context) {
        SharedPreferences p = prefs(context);
        long pending = p.getLong(KEY_NOTICE_INSTALL, 0L);
        if (pending == 0L) return false;
        p.edit().remove(KEY_NOTICE_INSTALL).apply();
        // an older install's notice is dropped: a newer update has its own re-apply
        return pending == currentInstall(context);
    }

    public static void markDoneForCurrentInstall(Context context) {
        long install = currentInstall(context);
        if (install <= 0L) return;
        prefs(context).edit().putLong(KEY_DONE_INSTALL, install).apply();
        cancelCheck();
    }

    /** The switch was confirmed for an earlier install than this one. */
    public static boolean wasDoneOnEarlierInstall(Context context) {
        long done = prefs(context).getLong(KEY_DONE_INSTALL, 0L);
        long install = currentInstall(context);
        return done > 0L && install > 0L && done != install;
    }

    /**
     * DiLink 5: the launch's background-access apply through the daemon. Blocking, so off the main
     * thread. After an update it marks the install done when an earlier install had the step, and
     * the guide decides again either way.
     */
    public static boolean applyOnDiLink5Launch(Context context) {
        final Context app = context.getApplicationContext();
        DI5_RUNNING.incrementAndGet();
        boolean applied = false;
        try {
            applied = BydDataCacheWhitelist.applyViaDaemonWhenReady();
            return applied;
        } finally {
            final boolean ok = applied;
            MAIN.post(() -> {
                if (ok && wasDoneOnEarlierInstall(app)) {
                    Log.i(TAG, "DiLink 5: re-applied by the launch for this install");
                    markDoneForCurrentInstall(app);
                }
                diLink5Failed = !ok;
                DI5_RUNNING.decrementAndGet();
                SetupGuideDialog.recheck();
            });
        }
    }

    /** DiLink 5: a launch apply is still running in this process. */
    public static boolean isDiLink5ApplyRunning() {
        return DI5_RUNNING.get() > 0;
    }

    /** DiLink 5: the last launch apply in this process failed. */
    public static boolean didDiLink5ApplyFail() {
        return diLink5Failed;
    }

    /** Called on the main thread once the accessibility service is wired. */
    static void onServiceConnected(KeepAliveAccessibilityService service) {
        // A fresh install waits for its turn (screen on, parked): the dashboard says it's on its way
        // rather than "not verified". publishReapply writes only when that changes.
        if (isPending(service)) publishStatus(service, currentInstall(service), AutoStartObservation.REAPPLY_PENDING);
        schedule(FIRST_CHECK_DELAY_MS);
        SetupGuideDialog.recheck();
    }

    static void onServiceDisconnected() {
        cancelCheck();
        SetupGuideDialog.recheck();
    }

    private static boolean isPending(Context context) {
        if (!isEnabled(context) || !isAvailable(context)) return false;
        long install = currentInstall(context);
        if (install <= 0L || prefs(context).getLong(KEY_DONE_INSTALL, 0L) == install) return false;
        return attemptsFor(context, install) < MAX_ATTEMPTS;
    }

    private static void check() {
        checkQueued = false;
        final KeepAliveAccessibilityService service = KeepAliveAccessibilityService.getInstance();
        if (service == null || !isPending(service)) return;
        final long install = currentInstall(service);
        if (SystemClock.elapsedRealtime() - lastAttemptElapsed < MIN_ATTEMPT_SPACING_MS
                || !IN_FLIGHT.compareAndSet(false, true)) {
            schedule(RECHECK_MS);
            return;
        }
        new Thread(() -> {
            String blocked = gateReason(service);
            MAIN.post(() -> {
                // The guide on screen owns the step; BYD's dialog must not open over it.
                if (KeepAliveAccessibilityService.getInstance() != service || !isPending(service)
                        || currentInstall(service) != install
                        || blocked != null || !isScreenOn(service)
                        || SetupGuideDialog.isShowing()) {
                    IN_FLIGHT.set(false);
                    if (blocked != null) Log.i(TAG, "deferred: " + blocked);
                    schedule(GATE_RECHECK_MS);
                    return;
                }
                launch(service);
            });
        }, "autostart-reapply-gate").start();
    }

    /** Null when BYD's dialog may open now; reads the daemon, so off the main thread. */
    private static String gateReason(Context context) {
        // A hidden Service Mode visit opens nothing by itself; the attempt waits for the visit to end.
        if (ServiceVisit.isHiddenInConfig()) return "hidden Service Mode visit";
        if (!isScreenOn(context)) return "screen off or unknown";
        return DrivingSafetyGuard.isMovementBlockedViaDaemon()
                ? "not parked (or vehicle state unavailable)" : null;
    }

    private static boolean isScreenOn(Context context) {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void launch(KeepAliveAccessibilityService service) {
        final Context context = service.getApplicationContext();
        final long install = currentInstall(context);
        final int attempt = attemptsFor(context, install) + 1;
        prefs(context).edit()
                .putLong(KEY_ATTEMPT_INSTALL, install)
                .putInt(KEY_ATTEMPTS, attempt)
                .apply();
        lastAttemptElapsed = SystemClock.elapsedRealtime();
        Log.i(TAG, "attempt " + attempt + "/" + MAX_ATTEMPTS + " for install " + install);
        PinSession.INSTANCE.expectReturn(PIN_RETURN_GRACE_MS);
        service.runAutoStartEnabler((success, result) -> {
            IN_FLIGHT.set(false);
            if (currentInstall(context) != install) return;
            if (success) {
                markDoneForCurrentInstall(context);
                // The guide stayed away for this update: the next real open of the app says it was done.
                prefs(context).edit().putLong(KEY_NOTICE_INSTALL, install).apply();
                Log.i(TAG, "done (result=" + result + ")");
                SetupGuideDialog.recheck();
                return;
            }
            boolean terminal = result == AutoStartEnabler.Result.NOT_THIS_FIRMWARE
                    || attempt >= MAX_ATTEMPTS;
            if (terminal) {
                // The guide stepped aside for this update; bring its manual button back.
                prefs(context).edit().putInt(KEY_ATTEMPTS, MAX_ATTEMPTS).apply();
                SetupGuideDialog.reset(context);
                Log.w(TAG, "gave up (result=" + result + "); the setup guide takes over");
                publishStatus(context, install, AutoStartObservation.REAPPLY_FAILED);
                SetupGuideDialog.recheck();
                return;
            }
            Log.w(TAG, "attempt " + attempt + " failed (result=" + result + "); will retry");
            schedule(RECHECK_MS);
        }, true);
    }

    /** The web dashboard's view of this install's re-apply; a config write, so off the main thread. */
    private static void publishStatus(Context context, long install, String status) {
        final Context app = context.getApplicationContext();
        new Thread(() -> AutoStartObservation.publishReapply(app, install, status),
                "autostart-reapply-status").start();
    }

    private static void schedule(long delay) {
        cancelCheck();
        KeepAliveAccessibilityService service = KeepAliveAccessibilityService.getInstance();
        if (service != null && isPending(service)) checkQueued = MAIN.postDelayed(CHECK, delay);
    }

    private static void cancelCheck() {
        MAIN.removeCallbacks(CHECK);
        checkQueued = false;
    }

    private static int attemptsFor(Context context, long install) {
        SharedPreferences p = prefs(context);
        return p.getLong(KEY_ATTEMPT_INSTALL, 0L) == install ? p.getInt(KEY_ATTEMPTS, 0) : 0;
    }

    private static long currentInstall(Context context) {
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return pi.lastUpdateTime;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
