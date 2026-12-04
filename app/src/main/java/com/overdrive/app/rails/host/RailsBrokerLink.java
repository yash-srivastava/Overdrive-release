package com.overdrive.app.rails.host;

import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.RailsContract;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Registers core's rails with the main app's broker and keeps it registered. Registration is a
 * {@code ContentResolver.call()} on the main app's provider, made the way a shell-UID process can: the daemon's own
 * ActivityThread is not attached to the activity manager, so a plain ContentResolver is refused ("Unable to find app
 * for caller"); {@code IActivityManager.getContentProviderExternal}, which the shell UID may use, reaches the same
 * provider and releases it at once.
 *
 * <p>The link never starts the main app: any provider access would, so it registers only while the app's process
 * runs, checked in /proc (every second for 30 s, then every 5 s, and only while the app is absent). The reply carries a
 * binder from the app's process; when that dies the link waits for the app to run again (the launcher's own bind
 * starts it when needed) and registers then. A failed registration retries with backoff, without a cap. Runs on its
 * own thread; never blocks the daemon's other threads.
 */
final class RailsBrokerLink {
    private static final long[] BACKOFF_MS = {1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 60_000L};
    private static final long APP_POLL_FAST_MS = 1_000L;
    private static final long APP_POLL_SLOW_MS = 5_000L;
    private static final long APP_POLL_FAST_FOR_MS = 30_000L;
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final String TAG = "LauncherRails";

    private final IBinder rails;
    private final DaemonLogger log;
    private final HandlerThread thread = new HandlerThread("RailsLink");
    private Handler handler;

    // Link thread only.
    private IBinder token;
    private IBinder.DeathRecipient tokenDeath;
    private int failures;
    private String lastFailure;
    private long waitingSince = -1L;
    private int appUserId;
    private volatile boolean stopped;
    private volatile long registeredGeneration = -1L;

    RailsBrokerLink(IBinder rails, DaemonLogger log) {
        this.rails = rails;
        this.log = log;
    }

    void start() {
        thread.setDaemon(true);
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(this::attempt);
    }

    /** Stops re-registering and, best effort, unregisters (bounded; the broker also sees this process die). */
    void stop() {
        stopped = true;
        Handler h = handler;
        if (h == null) return;
        h.removeCallbacksAndMessages(null);
        h.post(() -> {
            // Only while the main app runs: a provider call would otherwise start it during shutdown.
            boolean appAlive = token != null && token.isBinderAlive();
            unlinkToken();
            if (appAlive) {
                try {
                    Bundle extras = new Bundle();
                    extras.putBinder(RailsContract.EXTRA_RAILS, rails);
                    call(RailsContract.METHOD_UNREGISTER, extras, appUserId);
                } catch (Throwable ignored) {
                    // The broker drops a dead core by itself.
                }
            }
            thread.quitSafely();
        });
    }

    // Registers while the main app runs; waits for it otherwise.
    private void attempt() {
        if (stopped) return;
        handler.removeCallbacksAndMessages(null);
        int uid = appUid();
        if (uid == -1) {
            long now = SystemClock.uptimeMillis();
            if (waitingSince < 0L) {
                waitingSince = now;
                log.info("The main app is not running; registering once it is");
            }
            handler.postDelayed(this::attempt,
                    now - waitingSince < APP_POLL_FAST_FOR_MS ? APP_POLL_FAST_MS : APP_POLL_SLOW_MS);
            return;
        }
        waitingSince = -1L;
        register(uid);
    }

    private void register(int uid) {
        Bundle reply;
        // The app's own user: on a headless-system-user head unit the app runs as user 10, the daemon as user 0.
        int userId = uid >= 0 ? uid / 100000 : Process.myUid() / 100000;
        try {
            Bundle extras = new Bundle();
            extras.putBinder(RailsContract.EXTRA_RAILS, rails);
            extras.putInt(RailsContract.EXTRA_VERSION, RailsContract.VERSION);
            reply = call(RailsContract.METHOD_REGISTER, extras, userId);
        } catch (Throwable t) {
            retry(describe(t));
            return;
        }
        IBinder newToken = reply != null ? reply.getBinder(RailsContract.EXTRA_TOKEN) : null;
        if (newToken == null) {
            retry(reply == null ? "the main app refused the registration" : "no broker token in the reply");
            return;
        }
        unlinkToken();
        IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
            @Override
            public void binderDied() {
                Handler h = handler;
                if (h != null && !stopped) h.post(() -> onBrokerDied(this));
            }
        };
        try {
            newToken.linkToDeath(death, 0);
        } catch (RemoteException alreadyDead) {
            retry("the main app died while registering");
            return;
        }
        token = newToken;
        tokenDeath = death;
        appUserId = userId;
        registeredGeneration = reply.getLong(RailsContract.EXTRA_GENERATION, -1L);
        log.info("Registered with the main app (user " + userId + ", broker generation " + registeredGeneration
                + (failures > 0 ? ", after " + failures + " failed attempts" : "") + ")");
        failures = 0;
        lastFailure = null;
    }

    private void onBrokerDied(IBinder.DeathRecipient which) {
        if (which != tokenDeath || stopped) return;
        token = null;
        tokenDeath = null;
        registeredGeneration = -1L;
        log.info("The main app's process died; registering again when it runs");
        handler.postDelayed(this::attempt, APP_POLL_FAST_MS);
    }

    private void retry(String why) {
        long delay = BACKOFF_MS[Math.min(failures, BACKOFF_MS.length - 1)];
        failures++;
        if (!why.equals(lastFailure)) {
            log.warn("Registration with the main app failed (" + why + "); retrying in " + delay + " ms");
            lastFailure = why;
        }
        if (!stopped) handler.postDelayed(this::attempt, delay);
    }

    /**
     * The UID of the main app's main process (a /proc/<pid>/cmdline that names it), -1 while it does not run, or -2
     * when /proc is unreadable (then registration is tried rather than waiting forever).
     */
    static int appUid() {
        java.io.File[] procs = new java.io.File("/proc").listFiles();
        if (procs == null) return -2;
        byte[] want = RailsContract.CORE_PACKAGE.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] buf = new byte[want.length + 1];
        for (java.io.File p : procs) {
            String name = p.getName();
            if (name.isEmpty() || name.charAt(0) < '1' || name.charAt(0) > '9') continue;
            try (java.io.FileInputStream in = new java.io.FileInputStream(new java.io.File(p, "cmdline"))) {
                int n = in.read(buf);
                if (n < want.length) continue;
                boolean match = true;
                for (int i = 0; i < want.length; i++) {
                    if (buf[i] != want[i]) {
                        match = false;
                        break;
                    }
                }
                // Exactly the main process: the name ends there (":service" processes do not host the broker).
                if (match && (n == want.length || buf[want.length] == 0)) return uidOf(p);
            } catch (java.io.IOException | RuntimeException gone) {
                // The process exited while we looked.
            }
        }
        return -1;
    }

    // The real UID from /proc/<pid>/status; -2 when unreadable.
    private static int uidOf(java.io.File proc) {
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.FileReader(new java.io.File(proc, "status")))) {
            for (String line; (line = r.readLine()) != null; ) {
                if (!line.startsWith("Uid:")) continue;
                String[] f = line.substring(4).trim().split("\\s+");
                return f.length > 0 ? Integer.parseInt(f[0]) : -2;
            }
        } catch (java.io.IOException | RuntimeException unreadable) {
            return -2;
        }
        return -2;
    }

    private void unlinkToken() {
        IBinder t = token;
        IBinder.DeathRecipient d = tokenDeath;
        token = null;
        tokenDeath = null;
        if (t != null && d != null) {
            try {
                t.unlinkToDeath(d, 0);
            } catch (RuntimeException ignored) {
                // Already dead.
            }
        }
    }

    private static String describe(Throwable t) {
        Throwable c = t instanceof InvocationTargetException && t.getCause() != null ? t.getCause() : t;
        return c.getClass().getSimpleName() + (c.getMessage() != null ? ": " + c.getMessage() : "");
    }

    // ── The provider call ────────────────────────────────────────────────────────────────────────────────────────

    /** {@code ContentResolver.call(AUTHORITY, method, null, extras)} in {@code userId}, as the shell UID. Blocks. */
    static Bundle call(String method, Bundle extras, int userId) throws Exception {
        try {
            com.overdrive.app.shell.HiddenApiBypass.INSTANCE.bypass();
        } catch (Throwable ignored) {
            // The daemon normally lifts the restriction at startup.
        }
        String authority = RailsContract.AUTHORITY;
        Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        if (am == null) throw new IllegalStateException("no activity manager");
        IBinder externalToken = new Binder();
        Object holder = acquire(am, authority, userId, externalToken);
        if (holder == null) throw new IllegalStateException("provider " + authority + " not available");
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            if (provider == null) throw new IllegalStateException("provider " + authority + " has no binder");
            return invokeCall(provider, authority, method, extras);
        } finally {
            // Release at once: an external reference would keep the main app at foreground priority.
            release(am, authority, externalToken, userId);
        }
    }

    private static Object acquire(Object am, String authority, int userId, IBinder token) throws Exception {
        for (Method m : am.getClass().getMethods()) {
            if (!"getContentProviderExternal".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 4 && p[0] == String.class && p[1] == int.class && IBinder.class.isAssignableFrom(p[2])
                    && p[3] == String.class) {
                return m.invoke(am, authority, userId, token, TAG);
            }
            if (p.length == 3 && p[0] == String.class && p[1] == int.class && IBinder.class.isAssignableFrom(p[2])) {
                return m.invoke(am, authority, userId, token);
            }
        }
        throw new NoSuchMethodException("getContentProviderExternal");
    }

    private static Bundle invokeCall(Object provider, String authority, String method, Bundle extras)
            throws Exception {
        Method q = null, r = null, s = null, p = null;
        for (Method m : provider.getClass().getMethods()) {
            if (!"call".equals(m.getName())) continue;
            Class<?>[] t = m.getParameterTypes();
            if (t.length == 5 && t[0] == String.class && t[1] == String.class && t[2] == String.class
                    && t[3] == String.class && t[4] == Bundle.class) {
                q = m; // Android 10: (callingPkg, authority, method, arg, extras)
            } else if (t.length == 6 && t[0] == String.class && t[1] == String.class && t[2] == String.class
                    && t[3] == String.class && t[4] == String.class && t[5] == Bundle.class) {
                r = m; // Android 11: (callingPkg, attributionTag, authority, method, arg, extras)
            } else if (t.length == 5 && t[1] == String.class && t[2] == String.class && t[3] == String.class
                    && t[4] == Bundle.class && "android.content.AttributionSource".equals(t[0].getName())) {
                s = m; // Android 12+: (attributionSource, authority, method, arg, extras)
            } else if (t.length == 4 && t[0] == String.class && t[1] == String.class && t[2] == String.class
                    && t[3] == Bundle.class) {
                p = m; // Android 9: (callingPkg, method, arg, extras)
            }
        }
        Object result;
        if (s != null && Build.VERSION.SDK_INT >= 31) {
            Object attribution = new android.content.AttributionSource.Builder(Process.myUid())
                    .setPackageName(SHELL_PACKAGE).build();
            result = s.invoke(provider, attribution, authority, method, null, extras);
        } else if (r != null) {
            result = r.invoke(provider, SHELL_PACKAGE, null, authority, method, null, extras);
        } else if (q != null) {
            result = q.invoke(provider, SHELL_PACKAGE, authority, method, null, extras);
        } else if (p != null) {
            result = p.invoke(provider, SHELL_PACKAGE, method, null, extras);
        } else {
            throw new NoSuchMethodException("IContentProvider.call");
        }
        return result instanceof Bundle ? (Bundle) result : null;
    }

    private static void release(Object am, String authority, IBinder token, int userId) {
        try {
            for (Method m : am.getClass().getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if ("removeContentProviderExternalAsUser".equals(m.getName()) && p.length == 3) {
                    m.invoke(am, authority, token, userId);
                    return;
                }
            }
            for (Method m : am.getClass().getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if ("removeContentProviderExternal".equals(m.getName()) && p.length == 2) {
                    m.invoke(am, authority, token);
                    return;
                }
            }
        } catch (Throwable ignored) {
            // The reference goes when this token's process does.
        }
    }
}
