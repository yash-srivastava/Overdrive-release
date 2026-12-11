package com.overdrive.app.rails.bar;

import android.content.Context;
import android.graphics.PixelFormat;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import androidx.annotation.NonNull;

/**
 * Android 11+: whether the app in front hides the status bar, for the top band. The band's own window sits above the
 * status bar, and from Android 11 the system UI visibility a window hears is made from the insets it is given, which a
 * window above the status bar never is. This 1x1 window under the status bar is (TYPE_SYSTEM_DIALOG: no app-op, the
 * shell may add it); it shows nothing (alpha 0) and takes no touch, so input treats it as invisible and no app's touch
 * reads obscured. It hears the fullscreen flag of a view's system UI flags, of an insets controller and of a window's
 * FLAG_FULLSCREEN alike. Window thread only.
 */
final class TopSensor {
    interface Listener {
        /** Window thread: the status bar is hidden for the app in front (true) or shown. */
        void fullscreen(boolean full);
    }

    static final String TITLE = "OverDriveBarTopSensor";

    private final WindowManager wm;
    private final Context context;
    private final Listener listener;
    private View view;

    TopSensor(@NonNull Context context, @NonNull Listener listener) {
        this.context = context;
        this.wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        this.listener = listener;
    }

    /** Adds the window; throws when the window manager refuses it. Nothing to do when it is up. */
    void add() {
        if (view != null) return;
        View v = new View(context);
        v.setOnSystemUiVisibilityChangeListener(vis -> listener.fullscreen((vis & View.SYSTEM_UI_FLAG_FULLSCREEN) != 0));
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(1, 1,
                WindowManager.LayoutParams.TYPE_SYSTEM_DIALOG,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.alpha = 0f;
        lp.windowAnimations = 0;
        lp.setTitle(TITLE);
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        try {
            WindowManager.LayoutParams.class.getField("hasSystemUiListeners").setBoolean(lp, true);
        } catch (Throwable absent) {
            // Android 11+ tells the listener from the insets anyway.
        }
        wm.addView(v, lp);
        view = v;
    }

    boolean added() {
        return view != null;
    }

    void remove() {
        View v = view;
        view = null;
        if (v == null) return;
        try {
            wm.removeViewImmediate(v);
        } catch (Throwable ignored) {
            // Gone with its token.
        }
    }
}
