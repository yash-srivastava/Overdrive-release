package com.overdrive.app.rails.bar;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import androidx.annotation.Nullable;

import com.overdrive.app.rails.broker.RailsBroker;

/**
 * The main app's second line behind the dead-man's switch. The switch is core's child: whatever kills core's whole
 * process group with it (init restarting the service that started core, for one: {@code adb root} on an emulator)
 * kills the switch too, and BYD's bar would stay hidden until core comes back. The main app's broker hears core's
 * binder die; a moment later, if no new core has registered, this puts BYD's settings back from core's journal, but
 * only while core's value is still in force (the switch normally got there first).
 */
public final class BarGuardian {
    private static final String TAG = "BarGuardian";
    /** Long enough for the switch to have restored, short next to a driver's patience. */
    private static final long WAIT_MS = 2_500L;

    private BarGuardian() {}

    /** Core's rails binder died. Never blocks the caller. */
    public static void onCoreDied(@Nullable Context context) {
        if (context == null || Build.VERSION.SDK_INT >= 30) return;
        Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(WAIT_MS);
            } catch (InterruptedException e) {
                return;
            }
            // A core that registered again owns the bar (it registers its rails before it brings the bar up).
            if (RailsBroker.get().coreRails() != null) return;
            if (BarBootGuard.restore(app, true, "core died")) Log.i(TAG, "core died without its switch; BYD's bar is back");
        }, "OverDriveBarGuardian");
        t.setDaemon(true);
        t.start();
    }
}
