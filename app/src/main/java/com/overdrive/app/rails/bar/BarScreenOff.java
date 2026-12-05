package com.overdrive.app.rails.bar;

import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.AccMonitor;
import com.overdrive.app.monitor.GearMonitor;
import com.overdrive.rails.bar.BarApps;
import com.overdrive.rails.bar.BarContract;

import java.lang.reflect.Method;

/**
 * The bar's Screen off key ({@link BarContract#KEY_SCREEN_OFF}), done the way BYD's own navigation bar and control
 * centre do it on DiLink 3 and 4: BYD's {@code PowerManager.TurnBacklightOff(uptimeMillis)} turns the panel's backlight
 * off while the head unit stays awake. BYD's input layer then hands the next real touch to its window manager policy
 * instead of the app under it, and the policy turns the backlight on again (that touch presses nothing); a key does
 * too (media keys pass through without waking), and so does a wake from sleep. Never KEYCODE_SLEEP: that put the whole
 * head unit to sleep, and no touch woke it.
 *
 * <p>While ACC is on, core also brings the panel back itself whenever the driver must see it: a gear change (the reverse
 * camera), a call, another app coming to the front, OverDrive's blind-spot card or camera view on this screen, and after
 * {@link #TIMEOUT_MS}. ACC coming on does too. It refuses in reverse, as BYD's bar does, during a call and while a camera
 * shows. At ACC off it lets go: the car's parking logic owns the panel then.
 *
 * <p>Bar state thread.
 */
final class BarScreenOff {
    static final long TICK_MS = 1_000L;
    /** The last resort while ACC is on: nothing else brought the panel back for this long. */
    static final long TIMEOUT_MS = 30L * 60_000L;

    static final int PANEL_UNKNOWN = -1;
    static final int PANEL_OFF = 0;
    static final int PANEL_ON = 1;

    private static final int MODE_RINGTONE = 1;
    private static final int MODE_IN_CALL = 2;
    private static final int MODE_IN_COMMUNICATION = 3;
    private static final String HEAD_UNIT = "head_unit";

    /** What one look at the car decides for a dark panel. */
    enum Verdict {
        /** Stay dark. */
        STAY,
        /** Turn the backlight on again, and stop holding. */
        RESTORE,
        /** Stop holding without touching the panel (it is on again, or the car's parking logic has it). */
        RELEASE
    }

    /** The car as a press or a tick sees it: plain values, so {@link #refusal} and {@link #decide} stay pure. */
    static final class Car {
        int gear = Integer.MIN_VALUE;
        boolean accOn;
        long accOnEdgeMs;
        long accOffEdgeMs;
        @Nullable String foreground;
        boolean call;
        /** OverDrive's blind-spot card or camera view is on this screen. */
        boolean camera;
        /** BYD's getPowerScreenStatus(): {@link #PANEL_ON}, {@link #PANEL_OFF} or {@link #PANEL_UNKNOWN}. */
        int panel = PANEL_UNKNOWN;
        /** elapsedRealtime of this look. */
        long atMs;
    }

    /** Why the panel must not go dark now, or null. BYD's bar refuses in reverse too. */
    @Nullable
    static String refusal(Car now) {
        if (now.gear == GearMonitor.GEAR_R) return "in reverse";
        if (now.call) return "a call is on";
        if (now.camera) return "a camera is showing";
        return null;
    }

    /**
     * The panel went dark when the car was {@code atOff}, at elapsedRealtime {@code sinceMs}; what to do now. The reason
     * is appended to {@code why} unless the verdict is {@link Verdict#STAY}.
     */
    static Verdict decide(Car atOff, long sinceMs, Car now, StringBuilder why) {
        if (now.panel == PANEL_ON) {
            why.append("on again (a touch, a key or a wake)");
            return Verdict.RELEASE;
        }
        if (now.accOn && (!atOff.accOn || now.accOnEdgeMs != atOff.accOnEdgeMs)) {
            why.append("ACC on");
            return Verdict.RESTORE;
        }
        if (!now.accOn && (atOff.accOn || now.accOffEdgeMs != atOff.accOffEdgeMs)) {
            why.append("ACC off: the car's parking logic has the panel now");
            return Verdict.RELEASE;
        }
        // With ACC off only a touch, a key or ACC on brings it back: the parking logic darkens the panel then anyway.
        if (!now.accOn) return Verdict.STAY;
        if (GearMonitor.isValidGearMode(atOff.gear) && GearMonitor.isValidGearMode(now.gear) && now.gear != atOff.gear) {
            why.append("gear ").append(GearMonitor.gearToString(atOff.gear)).append(" to ")
                    .append(GearMonitor.gearToString(now.gear));
            return Verdict.RESTORE;
        }
        if (now.call) {
            why.append("a call");
            return Verdict.RESTORE;
        }
        if (now.camera) {
            why.append("a camera view");
            return Verdict.RESTORE;
        }
        if (atOff.foreground != null && now.foreground != null && !atOff.foreground.equals(now.foreground)) {
            why.append(now.foreground).append(" came to the front");
            return Verdict.RESTORE;
        }
        if (now.atMs - sinceMs >= TIMEOUT_MS) {
            why.append("after ").append(TIMEOUT_MS / 60_000L).append(" min");
            return Verdict.RESTORE;
        }
        return Verdict.STAY;
    }

    private final Context context;
    private final Handler state;
    private final BarTasks tasks;
    private final DaemonLogger log;
    private final BarApps scratch = new BarApps();

    private boolean resolved;
    @Nullable private Object power;
    @Nullable private Method off;
    @Nullable private Method on;
    @Nullable private Method status;
    @Nullable private Object audio;
    @Nullable private Method audioMode;

    /** The car when the panel went dark; null while the panel isn't held dark. */
    @Nullable private Car atOff;
    private long sinceMs;

    BarScreenOff(Context context, Handler state, BarTasks tasks, DaemonLogger log) {
        this.context = context;
        this.state = state;
        this.tasks = tasks;
        this.log = log;
    }

    /** {@link BarContract#SCREEN_OFF_BACKLIGHT} where BYD's backlight calls exist, else SCREEN_OFF_NONE. */
    int capability() {
        resolve();
        return off != null && on != null ? BarContract.SCREEN_OFF_BACKLIGHT : BarContract.SCREEN_OFF_NONE;
    }

    /** The key was pressed: the backlight off, unless the car says no. */
    void turnOff() {
        if (capability() != BarContract.SCREEN_OFF_BACKLIGHT) {
            log.warn("Screen off: this head unit has no backlight control; nothing done");
            return;
        }
        Car now = look();
        String no = refusal(now);
        if (no != null) {
            log.info("Screen off refused: " + no);
            return;
        }
        if (now.panel == PANEL_OFF) {
            log.info("Screen off: the panel is already off");
            return;
        }
        if (!call(off)) return;
        int after = panel();
        if (after == PANEL_ON) {
            log.warn("Screen off: the backlight stayed on");
            return;
        }
        atOff = now;
        sinceMs = now.atMs;
        state.removeCallbacks(tick);
        state.postDelayed(tick, TICK_MS);
        log.info("Screen off: backlight off (gear " + GearMonitor.gearToString(now.gear) + ", ACC "
                + (now.accOn ? "on" : "off") + ", " + now.foreground + " in front); a touch or a key brings it back");
    }

    /** Core is stopping: a panel this left dark comes back while ACC is on. */
    void stop(String why) {
        state.removeCallbacks(tick);
        Car held = atOff;
        atOff = null;
        if (held == null) return;
        if (AccMonitor.isAccOn() && panel() != PANEL_ON) {
            call(on);
            log.info("Screen on: " + why);
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            Car held = atOff;
            if (held == null) return;
            Car now = look();
            StringBuilder why = new StringBuilder();
            Verdict v = decide(held, sinceMs, now, why);
            if (v == Verdict.STAY) {
                state.postDelayed(this, TICK_MS);
                return;
            }
            atOff = null;
            if (v == Verdict.RESTORE) call(on);
            log.info("Screen on: " + why + " after " + ((now.atMs - sinceMs) / 1000L) + " s");
        }
    };

    private Car look() {
        Car c = new Car();
        c.atMs = SystemClock.elapsedRealtime();
        try {
            c.gear = GearMonitor.getInstance().getCurrentGear();
        } catch (Throwable t) {
            c.gear = Integer.MIN_VALUE;
        }
        c.accOn = AccMonitor.isAccOn();
        c.accOnEdgeMs = AccMonitor.lastAccOnEdgeElapsedMs();
        c.accOffEdgeMs = AccMonitor.lastAccOffEdgeElapsedMs();
        c.call = callNow();
        c.camera = cameraShowing();
        c.panel = panel();
        try {
            tasks.read(context, scratch);
            c.foreground = scratch.foreground;
        } catch (Throwable t) {
            c.foreground = null;
        }
        return c;
    }

    private int panel() {
        Method m = status;
        Object pm = power;
        if (m == null || pm == null) return PANEL_UNKNOWN;
        try {
            Object v = m.invoke(pm);
            if (v instanceof Integer) {
                int s = (Integer) v;
                return s == PANEL_ON || s == PANEL_OFF ? s : PANEL_UNKNOWN;
            }
        } catch (Throwable ignored) {
            // Unknown: the touch still wakes it; core can't tell.
        }
        return PANEL_UNKNOWN;
    }

    private boolean call(@Nullable Method m) {
        Object pm = power;
        if (m == null || pm == null) return false;
        try {
            m.invoke(pm, SystemClock.uptimeMillis());
            return true;
        } catch (Throwable t) {
            log.warn("Screen " + (m == off ? "off" : "on") + " failed: " + BarSystem.describe(t));
            return false;
        }
    }

    /** OverDrive's blind-spot card or camera view on the head unit (not the cluster), which the driver must see. */
    private static boolean cameraShowing() {
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline p =
                    com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
            if (p == null) return false;
            if (p.isCamViewActive() && HEAD_UNIT.equals(p.getCamViewTargetString())) return true;
            return p.getCloseLabels().bsCardShowing && HEAD_UNIT.equals(p.getBsTargetString());
        } catch (Throwable t) {
            return false;
        }
    }

    /** The audio mode a ringing or answered call puts the head unit in (BYD's Bluetooth phone included). */
    private boolean callNow() {
        try {
            if (audioMode == null) {
                IBinder b = BarSystem.serviceBinder("audio");
                if (b == null) return false;
                audio = Class.forName("android.media.IAudioService$Stub").getMethod("asInterface", IBinder.class)
                        .invoke(null, b);
                audioMode = audio.getClass().getMethod("getMode");
            }
            Object v = audioMode.invoke(audio);
            int mode = v instanceof Integer ? (Integer) v : 0;
            return mode == MODE_RINGTONE || mode == MODE_IN_CALL || mode == MODE_IN_COMMUNICATION;
        } catch (Throwable t) {
            return false;
        }
    }

    /** BYD's power manager calls (DiLink 3 and 4; BYD's SDK maps its DiLink 3 display manager onto these). */
    private void resolve() {
        if (resolved) return;
        resolved = true;
        try {
            Object pm = context.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            Class<?> c = pm.getClass();
            Method o = c.getMethod("TurnBacklightOff", long.class);
            Method n = c.getMethod("TurnBacklightOn", long.class);
            Method s = null;
            try {
                s = c.getMethod("getPowerScreenStatus");
            } catch (NoSuchMethodException none) {
                // Older firmware: no read-back; the touch still wakes it.
            }
            power = pm;
            off = o;
            on = n;
            status = s;
        } catch (Throwable t) {
            power = null;
            off = null;
            on = null;
            status = null;
        }
    }
}
