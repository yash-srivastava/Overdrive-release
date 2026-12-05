package com.overdrive.app.rails.panes;

import android.os.Binder;
import android.os.Handler;
import android.os.Parcel;
import android.view.Display;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;

/**
 * panezoom: Android's notice that a task moved to the head unit ({@code ITaskStackListener.onTaskDisplayChanged}), so
 * a pane whose app a start from anywhere took there (BYD's own bar, a notification, another app) stands in for the
 * head unit within milliseconds: the app reads the Display it started on again while it relayouts there, and the
 * pane's watchdog (up to a second) was too late for that. The listener is a plain Binder that reads that one call and
 * answers every other the same way, as {@code BarTasks}' does. Without it the watchdog still catches up.
 */
final class PaneTaskMoves {
    interface Listener {
        /** Host thread. */
        void onTaskOnHeadUnit(int taskId);
    }

    private static final String DESCRIPTOR = "android.app.ITaskStackListener";

    private final Handler handler;
    private final Listener listener;
    private final int displayChanged;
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
            if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) return true;
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (Exception e) {
                return false;
            }
        }
    };

    PaneTaskMoves(Handler handler, Listener listener) {
        this.handler = handler;
        this.listener = listener;
        int code = -1;
        try {
            Field f = Class.forName(DESCRIPTOR + "$Stub").getDeclaredField("TRANSACTION_onTaskDisplayChanged");
            f.setAccessible(true);
            code = f.getInt(null);
        } catch (Throwable unknown) {
            code = -1;
        }
        displayChanged = code;
        binder.attachInterface(null, DESCRIPTOR);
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
