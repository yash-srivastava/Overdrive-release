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
 *
 * <p>The main app can run in more than one Android user at once (a head unit that boots in user 0 and hands the
 * driver user 10). The OverDrive Launcher binds to the app in its own user, the head unit's current one, so the link
 * registers with the app there when it runs, else with whichever runs; registered elsewhere, it moves once the head
 * unit's user has the app (looked for every 10 s), and it rechecks the head unit's user every 30 s.
 */
final class RailsBrokerLink {
    private static final long[] BACKOFF_MS = {1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 60_000L};
    private static final long APP_POLL_FAST_MS = 1_000L;
    private static final long APP_POLL_SLOW_MS = 5_000L;
    private static final long APP_POLL_FAST_FOR_MS = 30_000L;
    /** Registered in another user than the head unit's: how often the head unit's user is looked at for the app. */
    private static final long OTHER_USER_POLL_MS = 10_000L;
    /** Registered in the head unit's user: how often that user is read again (one activity manager call). */
    private static final long USER_CHECK_MS = 30_000L;
    private static final int PER_USER_RANGE = 100_000;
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
    /** The last "runs in users …" line, so it is logged once per change. */
    private String usersLogged;
    private final Runnable userCheck = this::checkUser;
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
        int[] uids = appUids();
        if (uids != null && uids.length == 0) {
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
        int front = foregroundUser();
        int uid = uids != null ? pick(uids, front) : -2;
        String users = uids != null ? usersLine(uids, front, uid) : null;
        if (users != null && !users.equals(usersLogged)) log.info(users);
        usersLogged = users;
        register(uid, front);
    }

    /**
     * Registered with the app in another user than the head unit's: moves to the head unit's user once the app runs
     * there. Registered in the head unit's user: reads it again later, so a switch of user is followed.
     */
    private void checkUser() {
        if (stopped || token == null) return;
        int front = foregroundUser();
        if (front < 0 || front == appUserId) {
            handler.postDelayed(userCheck, USER_CHECK_MS);
            return;
        }
        int[] uids = appUids();
        int there = uids != null ? inUser(uids, front) : -1;
        if (there < 0) {
            handler.postDelayed(userCheck, OTHER_USER_POLL_MS);
            return;
        }
        int from = appUserId;
        boolean appAlive = token.isBinderAlive();
        unlinkToken();
        registeredGeneration = -1L;
        log.info("The main app runs in user " + front + " (the head unit's user) now; moving the registration there"
                + " from user " + from);
        if (appAlive) {
            // Only while that app runs: a provider call would otherwise start it. Its broker drops us anyway once
            // our binder dies; this just stops it handing out a core that is registered elsewhere.
            try {
                Bundle extras = new Bundle();
                extras.putBinder(RailsContract.EXTRA_RAILS, rails);
                call(RailsContract.METHOD_UNREGISTER, extras, from);
            } catch (Throwable ignored) {
                // Best effort.
            }
        }
        register(there, front);
    }

    private void register(int uid, int front) {
        Bundle reply;
        // The app's own user: on a headless-system-user head unit the app runs as user 10, the daemon as user 0.
        // With /proc unreadable, the head unit's user when known.
        int userId = uid >= 0 ? uid / PER_USER_RANGE : front >= 0 ? front : Process.myUid() / PER_USER_RANGE;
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
                + (failures > 0 ? ", after " + failures + " failed attempts" : "")
                + (front >= 0 && front != userId ? "; the head unit's user is " + front : "") + ")");
        failures = 0;
        lastFailure = null;
        handler.postDelayed(userCheck, front >= 0 && front != userId ? OTHER_USER_POLL_MS : USER_CHECK_MS);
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
     * The UIDs of the main app's main processes (a /proc/<pid>/cmdline that names it), one per Android user it runs in
     * (-2 for one whose UID is unreadable); empty while it does not run, or null when /proc is unreadable (then
     * registration is tried rather than waiting forever).
     */
    static int[] appUids() {
        java.io.File[] procs = new java.io.File("/proc").listFiles();
        if (procs == null) return null;
        byte[] want = RailsContract.CORE_PACKAGE.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] buf = new byte[want.length + 1];
        int[] found = new int[0];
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
                if (!match || (n != want.length && buf[want.length] != 0)) continue;
                int uid = uidOf(p);
                boolean seen = false;
                for (int u : found) seen |= u == uid;
                if (seen) continue;
                found = java.util.Arrays.copyOf(found, found.length + 1);
                found[found.length - 1] = uid;
            } catch (java.io.IOException | RuntimeException gone) {
                // The process exited while we looked.
            }
        }
        return found;
    }

    /**
     * Which of the main app's processes ([uids], non-empty) to register with: the one in the head unit's current user
     * ([front], -1 when unknown), whose app the OverDrive Launcher binds to; else the first with a known UID; else -2.
     */
    static int pick(int[] uids, int front) {
        int there = inUser(uids, front);
        if (there >= 0) return there;
        for (int u : uids) if (u >= 0) return u;
        return -2;
    }

    /** The UID among [uids] in Android user [user], or -1. */
    static int inUser(int[] uids, int user) {
        if (user < 0) return -1;
        for (int u : uids) if (u >= 0 && u / PER_USER_RANGE == user) return u;
        return -1;
    }

    /**
     * A log line when the main app runs in more than one Android user (which one the link registers with, and the
     * head unit's user), else null: a single app process needs no line of its own.
     */
    static String usersLine(int[] uids, int front, int chosen) {
        if (uids.length < 2) return null;
        StringBuilder users = new StringBuilder();
        for (int i = 0; i < uids.length; i++) {
            if (i > 0) users.append(i == uids.length - 1 ? " and " : ", ");
            users.append(uids[i] >= 0 ? String.valueOf(uids[i] / PER_USER_RANGE) : "?");
        }
        return "The main app runs in users " + users + " (the head unit's user is "
                + (front >= 0 ? String.valueOf(front) : "unknown") + "); registering with user "
                + (chosen >= 0 ? String.valueOf(chosen / PER_USER_RANGE) : "?");
    }

    /** The head unit's current (foreground) Android user, or -1 when it can't be read. */
    static int foregroundUser() {
        try {
            com.overdrive.app.shell.HiddenApiBypass.INSTANCE.bypass();
        } catch (Throwable ignored) {
            // The daemon normally lifts the restriction at startup.
        }
        try {
            Object u = Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
            return u instanceof Integer && (Integer) u >= 0 ? (Integer) u : -1;
        } catch (Throwable unreadable) {
            return -1;
        }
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
        return call(RailsContract.AUTHORITY, method, null, extras, userId);
    }

    /**
     * lv2-ambientaccent: {@code ContentResolver.call(authority, method, arg, extras)} in {@code userId}, as the shell
     * UID: another package's provider (the launcher's), started for the call when its process isn't running. Blocks.
     * {@link IllegalStateException} when the provider isn't there.
     */
    static Bundle call(String authority, String method, String arg, Bundle extras, int userId) throws Exception {
        try {
            com.overdrive.app.shell.HiddenApiBypass.INSTANCE.bypass();
        } catch (Throwable ignored) {
            // The daemon normally lifts the restriction at startup.
        }
        Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        if (am == null) throw new IllegalStateException("no activity manager");
        IBinder externalToken = new Binder();
        Object holder = acquire(am, authority, userId, externalToken);
        if (holder == null) throw new IllegalStateException("provider " + authority + " not available");
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            if (provider == null) throw new IllegalStateException("provider " + authority + " has no binder");
            return invokeCall(provider, authority, method, arg, extras);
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

    private static Bundle invokeCall(Object provider, String authority, String method, String arg, Bundle extras)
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
            result = s.invoke(provider, attribution, authority, method, arg, extras);
        } else if (r != null) {
            result = r.invoke(provider, SHELL_PACKAGE, null, authority, method, arg, extras);
        } else if (q != null) {
            result = q.invoke(provider, SHELL_PACKAGE, authority, method, arg, extras);
        } else if (p != null) {
            result = p.invoke(provider, SHELL_PACKAGE, method, arg, extras);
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
