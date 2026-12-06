package com.overdrive.app.rails.bar;

import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.bar.BarContract;

/**
 * Keeps the launcher running while the bar is enabled: an external reference to its provider
 * {@link BarContract#KEEPALIVE_AUTHORITY}. Taking it starts the launcher's process when it is not running; holding it
 * keeps that process at foreground priority (the activity manager's "ext-provider"), because the bar must draw and
 * answer over every app. The provider is readable only with DUMP, which the shell has and apps do not.
 *
 * <p>A launcher that keeps dying is woken with backoff, and left alone for ten minutes after five deaths in two
 * minutes (BYD's bar stays meanwhile). Blocking calls run on this class's own thread.
 *
 * <p>lv2-optin: a launcher that is missing or turned off is not polled for: the link waits for {@link #poke()} (the bar
 * host's package change notice) and costs nothing meanwhile.
 */
final class BarLauncherLink {
    interface Listener {
        /** Link thread: the launcher's process started (held) or the reference could not be taken (why). */
        void onLauncher(boolean held, String why);

        /** Link thread: the launcher's process died while held. */
        void onLauncherDied();
    }

    private static final long[] BACKOFF_MS = {0L, 1_000L, 2_000L, 5_000L, 10_000L, 30_000L};
    private static final int CRASH_LIMIT = 5;
    private static final long CRASH_WINDOW_MS = 120_000L;
    private static final long CRASH_PAUSE_MS = 600_000L;
    private static final long MISSING_RETRY_MS = 30_000L;

    private final DaemonLogger log;
    private final Listener listener;
    /** lv2-optin: whether the launcher is installed and on (one package manager call). */
    private final java.util.function.BooleanSupplier launcherOn;
    private final HandlerThread thread = new HandlerThread("OverDriveBarLink");
    private Handler handler;

    // Link thread.
    private boolean wanted;
    private Object holder;
    private IBinder token;
    private IBinder provider;
    private IBinder.DeathRecipient death;
    private int userId;
    private int attempt;
    private final long[] deaths = new long[CRASH_LIMIT];
    private int deathCount;
    private long pausedUntil;

    BarLauncherLink(DaemonLogger log, Listener listener, java.util.function.BooleanSupplier launcherOn) {
        this.log = log;
        this.listener = listener;
        this.launcherOn = launcherOn;
    }

    void start() {
        thread.setDaemon(true);
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    /** Wants the launcher running (idempotent). */
    void hold() {
        handler.post(() -> {
            wanted = true;
            if (holder == null) schedule(0L);
        });
    }

    /** No longer wants it: drops the reference, so the launcher's priority falls back to normal. */
    void release() {
        handler.post(() -> {
            wanted = false;
            handler.removeCallbacks(acquire);
            drop();
        });
    }

    /** Package changes (installed, enabled again): try at once instead of waiting out a pause. */
    void poke() {
        handler.post(() -> {
            pausedUntil = 0L;
            attempt = 0;
            if (wanted && holder == null) schedule(0L);
        });
    }

    void quit() {
        handler.post(() -> {
            wanted = false;
            drop();
            thread.quitSafely();
        });
    }

    private void schedule(long delayMs) {
        handler.removeCallbacks(acquire);
        handler.postDelayed(acquire, delayMs);
    }

    private final Runnable acquire = new Runnable() {
        @Override
        public void run() {
            if (!wanted || holder != null) return;
            long now = SystemClock.uptimeMillis();
            if (now < pausedUntil) {
                schedule(pausedUntil - now);
                return;
            }
            if (!launcherOn.getAsBoolean()) {
                // lv2-optin: nothing to wake while it is missing or off; a package change pokes the link.
                listener.onLauncher(false, "launcher missing or disabled");
                return;
            }
            int user = BarSystem.currentUser();
            userId = user < 0 ? 0 : user;
            IBinder t = new Binder();
            Object h;
            try {
                h = BarSystem.providerAcquire(BarContract.KEEPALIVE_AUTHORITY, userId, t, "OverDriveBar");
            } catch (Throwable e) {
                // For one, the activity manager throws while the launcher's old process is still dying: try again soon.
                log.warn("Bar link: wake failed: " + BarSystem.describe(e));
                schedule(Math.max(500L, nextDelay()));
                return;
            }
            if (h == null) {
                listener.onLauncher(false, "launcher missing or disabled");
                schedule(MISSING_RETRY_MS);
                return;
            }
            IBinder p = BarSystem.providerBinder(h);
            IBinder.DeathRecipient d = () -> handler.post(BarLauncherLink.this::onDied);
            try {
                if (p != null) p.linkToDeath(d, 0);
            } catch (RemoteException alreadyDead) {
                BarSystem.providerRelease(BarContract.KEEPALIVE_AUTHORITY, t, userId);
                schedule(nextDelay());
                return;
            }
            holder = h;
            token = t;
            provider = p;
            death = d;
            attempt = 0;
            log.info("Bar link: launcher held (user " + userId + ")");
            listener.onLauncher(true, "held");
        }
    };

    private void onDied() {
        if (holder == null) return;
        drop();
        long now = SystemClock.uptimeMillis();
        deaths[deathCount++ % CRASH_LIMIT] = now;
        boolean crashLoop = deathCount >= CRASH_LIMIT && now - oldestDeath() < CRASH_WINDOW_MS;
        listener.onLauncherDied();
        if (!wanted) return;
        if (crashLoop) {
            pausedUntil = now + CRASH_PAUSE_MS;
            deathCount = 0;
            log.warn("Bar link: the launcher died " + CRASH_LIMIT + " times in "
                    + (CRASH_WINDOW_MS / 1000) + " s; BYD's bar stays for " + (CRASH_PAUSE_MS / 60_000) + " min");
            schedule(CRASH_PAUSE_MS);
        } else {
            schedule(nextDelay());
        }
    }

    private long oldestDeath() {
        long min = Long.MAX_VALUE;
        for (long d : deaths) if (d > 0 && d < min) min = d;
        return min;
    }

    private long nextDelay() {
        long d = BACKOFF_MS[Math.min(attempt, BACKOFF_MS.length - 1)];
        attempt++;
        return d;
    }

    private void drop() {
        if (holder == null) return;
        IBinder p = provider;
        if (p != null && death != null) {
            try {
                p.unlinkToDeath(death, 0);
            } catch (RuntimeException ignored) {
                // Already dead.
            }
        }
        BarSystem.providerRelease(BarContract.KEEPALIVE_AUTHORITY, token, userId);
        holder = null;
        token = null;
        provider = null;
        death = null;
    }
}
