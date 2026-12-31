package com.overdrive.app.navmap.cluster;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ResultReceiver;
import android.os.SystemClock;

/**
 * App-process side of the windshield HUD: the OEM library only works from an installed app, so the
 * daemon sends the turn here. Exported behind android.permission.DUMP, like the cluster transport.
 */
public final class WindshieldHudReceiver extends BroadcastReceiver {
    public static final String ACTION = "com.overdrive.app.action.WINDSHIELD_HUD";
    public static final String EXTRA_CLEAR = "clear", EXTRA_ICON = "icon", EXTRA_METRES = "metres",
            EXTRA_ROAD = "road", EXTRA_DEADLINE = "deadline", EXTRA_REPLY = "reply";
    public static final int RESULT_TAKEN = 0, RESULT_FAILED = 1;
    private static final String PREFS = "windshield_hud", KEY_SHOWN = "shown";
    private static final int MAX_ROAD = 128;
    private static HandlerThread thread;
    private static Handler handler;
    private static WindshieldHudSession session;

    /**
     * Called once at app start: a turn may still be on the HUD from a killed process.
     * Cheap unless the flag is set.
     */
    public static void restoreAfterRestart(final Context context) {
        final Context app = context.getApplicationContext() == null
                ? context : context.getApplicationContext();
        try {
            new Thread(() -> {
                try {
                    if (!prefs(app).getBoolean(KEY_SHOWN, false)) return;
                    handler(app).post(() -> {
                        try { session.restore(); } catch (Throwable ignored) {}
                    });
                } catch (Throwable ignored) {}
            }, "WindshieldHudRestore").start();
        } catch (Throwable ignored) {
            // A failed restore must never take the app start down.
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        // A malformed intent must never escape the receiver.
        try { dispatch(context, intent); } catch (Throwable malformed) {}
    }

    private void dispatch(Context context, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) return;
        ResultReceiver reply = null;
        try {
            reply = intent.getParcelableExtra(EXTRA_REPLY);
            boolean clear = intent.getBooleanExtra(EXTRA_CLEAR, false);
            int icon = intent.getIntExtra(EXTRA_ICON, 0);
            int metres = intent.getIntExtra(EXTRA_METRES, 0);
            String road = intent.getStringExtra(EXTRA_ROAD);
            boolean valid = clear || (icon >= 1 && icon <= 99 && metres >= 0
                    && (road == null || road.length() <= MAX_ROAD));
            // A late turn is dropped; a late clear still has to stop a showing arrow.
            if (!valid || (!clear && SystemClock.elapsedRealtime()
                    > intent.getLongExtra(EXTRA_DEADLINE, 0L))) {
                send(reply, RESULT_FAILED);
                return;
            }
            start(context, reply, clear, icon, metres, road);
        } catch (Throwable malformed) {
            send(reply, RESULT_FAILED);
        }
    }

    private void start(Context context, ResultReceiver reply, boolean clear, int icon, int metres, String road) {
        final PendingResult pending = goAsync();
        try {
            handler(context).post(() -> {
                try {
                    // Only this thread touches the session.
                    boolean taken = clear ? session.clear() : session.show(icon, metres, road);
                    send(reply, taken ? RESULT_TAKEN : RESULT_FAILED);
                } catch (Throwable failed) {
                    send(reply, RESULT_FAILED);
                } finally {
                    if (pending != null) pending.finish();
                }
            });
        } catch (Throwable rejected) {
            send(reply, RESULT_FAILED);
            if (pending != null) pending.finish();
        }
    }

    /** Starts the shared thread on the first request; the session stays on that thread. */
    private static synchronized Handler handler(Context context) {
        if (handler == null) {
            thread = new HandlerThread("WindshieldHud");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
        if (session == null) {
            Context app = context.getApplicationContext();
            final Context appContext = app == null ? context : app;
            final Handler looper = handler;
            session = new WindshieldHudSession(new ReflectiveHud(appContext),
                    new WindshieldHudSession.Scheduler() {
                        @Override public long now() { return SystemClock.elapsedRealtime(); }
                        @Override public void later(Runnable task, long delayMs) { looper.postDelayed(task, delayMs); }
                        @Override public void cancel(Runnable task) { looper.removeCallbacks(task); }
                    },
                    new WindshieldHudSession.Memory() {
                        @Override public boolean shown() { return prefs(appContext).getBoolean(KEY_SHOWN, false); }
                        @Override public void shown(boolean value) {
                            try { prefs(appContext).edit().putBoolean(KEY_SHOWN, value).commit(); }
                            catch (Throwable ignored) {}
                        }
                    });
        }
        return handler;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void send(ResultReceiver reply, int code) {
        if (reply == null) return;
        try { reply.send(code, new Bundle()); } catch (Throwable ignored) {}
    }

    /** Reflection adapter: the OEM type is never named on this class's own path. */
    private static final class ReflectiveHud implements WindshieldHudSession.Hud {
        private final Context context;
        private Object device;

        ReflectiveHud(Context context) { this.context = context; }

        @Override public void connect() throws Exception { device(); }

        private Object device() throws Exception {
            if (device != null) return device;
            Class<?> type;
            try {
                type = Class.forName("android.hardware.bydauto.whud.BYDAutoWhudDevice");
            } catch (ClassNotFoundException notBootstrap) {
                ClassLoader loader = new dalvik.system.PathClassLoader(
                        "/system/framework/ts-carplay-adapter.jar", context.getClassLoader());
                type = Class.forName("android.hardware.bydauto.whud.BYDAutoWhudDevice", true, loader);
            }
            Object value = type.getMethod("getInstance", Context.class).invoke(null, context);
            if (value == null) throw new IllegalStateException("HUD device unavailable");
            device = value;
            return value;
        }

        @Override public void naviState(int state) throws Exception { call("setNaviState", int.class, state); }
        @Override public void supplier(int supplier) throws Exception { call("setOverseasMapSupplier", int.class, supplier); }
        @Override public void distance(String text) throws Exception { call("setNextRoadDistanceUnitDataLen", String.class, text); }
        @Override public void road(String name) throws Exception { call("setNameNextRoad", String.class, name); }

        @Override public void turn(int icon, long metres) throws Exception {
            device().getClass().getMethod("setEasyNavGuideInfo", int.class, long.class, int.class)
                    .invoke(device, icon, metres, 1);
        }

        @Override public int mapFocus() {
            try {
                return android.provider.Settings.Global.getInt(context.getContentResolver(),
                        ClusterGuidanceDi5Writer.FOCUS_SETTING, 0);
            } catch (Throwable unreadable) {
                return 0;
            }
        }

        private void call(String name, Class<?> type, Object value) throws Exception {
            Object target = device();
            target.getClass().getMethod(name, type).invoke(target, value);
        }
    }
}
