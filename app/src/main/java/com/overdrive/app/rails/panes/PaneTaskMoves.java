package com.overdrive.app.rails.panes;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.Parcel;
import android.view.Display;

import androidx.annotation.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;

/**
 * panezoom: Android's notice that a task moved to the head unit ({@code ITaskStackListener.onTaskDisplayChanged}), so
 * a pane whose app a start from anywhere took there (BYD's own bar, a notification, another app) stands in for the
 * head unit within milliseconds: the app reads the Display it started on again while it relayouts there, and the
 * pane's watchdog (up to a second) was too late for that. The listener is a plain Binder that reads that one call and
 * answers every other the same way, as {@code BarTasks}' does. Without it the watchdog still catches up.
 *
 * <p>panestay: it also reads {@code onActivityLaunchOnSecondaryDisplayFailed(taskInfo, requestedDisplayId)}, the notice
 * behind SystemUI's "App does not support launch on secondary displays." toast: Android refused a screen on a pane's
 * display and put its task on the head unit. Sent after the task's display change, by the same start.
 */
final class PaneTaskMoves {
    interface Listener {
        /** Host thread. */
        void onTaskOnHeadUnit(int taskId);
    }

    /** panestay: Android refused a screen of task {@code taskId} on display {@code requestedDisplayId}. */
    interface Refusals {
        /** Host thread. */
        void onLaunchRefused(int taskId, @Nullable ComponentName top, @Nullable ComponentName base,
                int requestedDisplayId);
    }

    private static final String DESCRIPTOR = "android.app.ITaskStackListener";

    private final Handler handler;
    private final Listener listener;
    @Nullable private final Refusals refusals;
    private final int displayChanged;
    private final int launchRefused;
    private Object proxy;
    private boolean registered;

    private final Binder binder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == displayChanged && displayChanged > 0) {
                try {
                    data.enforceInterface(DESCRIPTOR);
                    int task = data.readInt();
                    int display = data.readInt();
                    if (display == Display.DEFAULT_DISPLAY && task > 0) {
                        handler.postAtFrontOfQueue(() -> listener.onTaskOnHeadUnit(task));
                    }
                } catch (Throwable ignored) {
                    // Another version's arguments: the watchdog covers it.
                }
                return true;
            }
            if (code == launchRefused && launchRefused > 0) {
                try {
                    data.enforceInterface(DESCRIPTOR);
                    ActivityManager.RunningTaskInfo info = data.readInt() != 0
                            ? ActivityManager.RunningTaskInfo.CREATOR.createFromParcel(data) : null;
                    int requested = data.readInt();
                    int task = info == null ? -1 : Build.VERSION.SDK_INT >= 29 ? info.taskId : info.id;
                    Refusals r = refusals;
                    if (r != null && task > 0 && requested > Display.DEFAULT_DISPLAY) {
                        ComponentName top = info.topActivity;
                        ComponentName base = info.baseActivity;
                        handler.postAtFrontOfQueue(() -> r.onLaunchRefused(task, top, base, requested));
                    }
                } catch (Throwable ignored) {
                    // Another version's arguments: the watchdog covers it.
                }
                return true;
            }
            if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) return true;
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (Exception e) {
                return false;
            }
        }
    };

    PaneTaskMoves(Handler handler, Listener listener, @Nullable Refusals refusals) {
        this.handler = handler;
        this.listener = listener;
        this.refusals = refusals;
        displayChanged = transaction("TRANSACTION_onTaskDisplayChanged");
        launchRefused = transaction("TRANSACTION_onActivityLaunchOnSecondaryDisplayFailed");
        binder.attachInterface(null, DESCRIPTOR);
    }

    /** The listener interface's transaction code for {@code name}, or -1 where this Android has no such call. */
    private static int transaction(String name) {
        try {
            Field f = Class.forName(DESCRIPTOR + "$Stub").getDeclaredField(name);
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Throwable unknown) {
            return -1;
        }
    }

    /** Registers with Android; false where it can't (the watchdog alone then). */
    boolean start() {
        if (registered) return true;
        if (displayChanged <= 0) return false;
        try {
            Object a = PaneTasks.service();
            if (a == null) return false;
            Class<?> itf = Class.forName(DESCRIPTOR);
            proxy = Proxy.newProxyInstance(itf.getClassLoader(), new Class<?>[] {itf}, (p, m, args) -> {
                switch (m.getName()) {
                    case "asBinder": return binder;
                    case "hashCode": return System.identityHashCode(p);
                    case "equals": return args != null && args.length == 1 && p == args[0];
                    case "toString": return "OverDrivePaneTaskMoves";
                    default: return null;
                }
            });
            a.getClass().getMethod("registerTaskStackListener", itf).invoke(a, proxy);
            registered = true;
        } catch (Throwable t) {
            registered = false;
        }
        return registered;
    }

    void stop() {
        if (!registered) return;
        registered = false;
        try {
            Object a = PaneTasks.service();
            if (a != null) {
                a.getClass().getMethod("unregisterTaskStackListener", Class.forName(DESCRIPTOR)).invoke(a, proxy);
            }
        } catch (Throwable ignored) {
            // The system drops it with this process.
        }
    }
}
