package com.overdrive.app.byd;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.IBinder;
import android.view.Display;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.util.function.IntSupplier;

/**
 * Which way the head unit's centre screen stands now, for the rotate toggle (key mapping, automations, the
 * launcher's Rotate screen key) and its read-back: BYD's physical orientation where the firmware has it, else display
 * 0's real size, which Android turns with a rotating screen. The setter has no getter, so this is the only way to tell
 * where a turn should go after a core restart or BYD's own rotate key.
 */
public final class ScreenOrientation {
    /** Neither reading is there: callers keep what they last asked for. */
    public static final int UNKNOWN = -1;
    public static final int LANDSCAPE = 0;
    public static final int UPRIGHT = 1;

    private static volatile IntSupplier reader = ScreenOrientation::readNow;

    private ScreenOrientation() {}

    /** The screen now: {@link #UPRIGHT}, {@link #LANDSCAPE} or {@link #UNKNOWN}. Any thread; a binder call or two. */
    public static int read() {
        try {
            return reader.getAsInt();
        } catch (Throwable unreadable) {
            return UNKNOWN;
        }
    }

    /** Tests: what {@link #read} answers; null puts the device back. */
    @VisibleForTesting
    public static void overrideForTests(@Nullable IntSupplier r) {
        reader = r != null ? r : ScreenOrientation::readNow;
    }

    /**
     * What the readings say: BYD's physical orientation ({@code physical}, null without one) 1 or 3 is upright, 0 or 2
     * landscape; else display 0's real size taller than wide is upright, wider landscape; else unknown. The projection
     * panes read it the same way ({@code ProjectionApps.upright}).
     */
    public static int of(@Nullable Integer physical, int width, int height) {
        if (physical != null) {
            if (physical == 1 || physical == 3) return UPRIGHT;
            if (physical == 0 || physical == 2) return LANDSCAPE;
        }
        if (width <= 0 || height <= 0) return UNKNOWN;
        return height > width ? UPRIGHT : LANDSCAPE;
    }

    /**
     * BYD's physical orientation of the head unit's panel (IWindowManager.getPhysicalWindowOrientation, BYD firmware
     * only; what the phone projection receivers read before they turn the screen): 0 or 2 landscape, 1 or 3 upright;
     * null where Android has no such call.
     */
    @Nullable
    public static Integer physical() {
        try {
            Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "window");
            Object wm = Class.forName("android.view.IWindowManager$Stub").getMethod("asInterface", IBinder.class)
                    .invoke(null, b);
            Object o = wm == null ? null : wm.getClass().getMethod("getPhysicalWindowOrientation").invoke(wm);
            return o instanceof Integer ? (Integer) o : null;
        } catch (Throwable notBydOrRefused) {
            return null;
        }
    }

    private static int readNow() {
        Integer physical = physical();
        int w = 0;
        int h = 0;
        if (physical == null || (physical != 0 && physical != 1 && physical != 2 && physical != 3)) {
            try {
                Context ctx = BydDataCollector.getInstance().getRuntimeContext();
                DisplayManager dm = ctx != null ? ctx.getSystemService(DisplayManager.class) : null;
                Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
                if (d != null) {
                    android.graphics.Point p = new android.graphics.Point();
                    d.getRealSize(p);
                    w = p.x;
                    h = p.y;
                }
            } catch (Throwable unreadable) {
                // Unknown.
            }
        }
        return of(physical, w, h);
    }
}
