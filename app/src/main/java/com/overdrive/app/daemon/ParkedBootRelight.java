package com.overdrive.app.daemon;

import android.content.Context;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDeviceHelper;
import com.overdrive.app.monitor.GearMonitor;
import com.overdrive.app.util.ScratchRoot;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Relights the centre screen at the first switch-on after the head unit rebooted with the car off.
 * On Android 13 "trinket" units it can stay dark there: sentry already holds Android awake, so
 * switching on wakes nothing. Only in P, until the car has been driven once in that boot, and it
 * always ends with the screen on.
 */
class ParkedBootRelight {
    private static final String MARKER = "overdrive_first_switch_on";
    /** Marker suffix while the display is off, so a restarted daemon turns it on again. */
    private static final String DARK = " dark";
    /** After the regular backlight calls, which end about 3.5 s after switch-on. */
    private static final long BACKLIGHT_AT_MS = 4_000L;
    private static final long DISPLAY_AT_MS = 8_000L;
    private static final long OFF_MS = 500L;
    private static final long POLL_MS = 200L;
    private static final long DRIVEN_POLL_MS = 1_000L;
    private static final int DISPLAY_OFF = 0;
    private static final int DISPLAY_ON = 2;

    private static final AtomicBoolean busy = new AtomicBoolean();
    private static volatile boolean done;

    private final Context context;
    private final Consumer<String> log;

    ParkedBootRelight(Context context, Consumer<String> log) {
        this.context = context;
        this.log = log;
    }

    /**
     * Every ACC-ON report. {@code heldAwake}: sentry was holding Android awake until now.
     * Does its work on its own thread.
     */
    static void onSwitchOn(Context context, boolean heldAwake, BooleanSupplier carOn, Consumer<String> log) {
        if (done || context == null || !isAffectedHeadUnit() || !busy.compareAndSet(false, true)) return;
        long onAtMs = SystemClock.elapsedRealtime();
        Thread worker = new Thread(() -> {
            try {
                done = new ParkedBootRelight(context, log).run(BootReasonLog.readBootId(), heldAwake, carOn, onAtMs);
            } catch (Throwable t) {
                log.accept("Screen relight failed: " + t);
            } finally {
                busy.set(false);
            }
        }, "ParkedBootRelight");
        try {
            worker.setDaemon(true);
            worker.start();
        } catch (Throwable t) {
            busy.set(false);
            log.accept("Screen relight could not start: " + t);
        }
    }

    private static boolean isAffectedHeadUnit() {
        return Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU && "trinket".equalsIgnoreCase(Build.DEVICE);
    }

    /** True once this boot needs nothing more; false when the next switch-on should try again. */
    boolean run(String boot, boolean heldAwake, BooleanSupplier carOn, long onAtMs) {
        if (boot == null) {
            log.accept("Screen relight skipped: no boot id");
            return true;
        }
        String seen = readMarker();
        if (boot.equals(seen)) return true;
        if ((boot + DARK).equals(seen)) {
            turnDisplayOn();
            log.accept("Display turned on after an interrupted relight");
        } else if (heldAwake && !relight(boot, carOn, onAtMs)) {
            return false;
        }
        writeMarker(boot);
        return true;
    }

    private boolean relight(String boot, BooleanSupplier carOn, long onAtMs) {
        if (!waitWhileOn(onAtMs + BACKLIGHT_AT_MS, carOn)) return false;
        log.accept("First switch-on since a parked reboot: " + state());
        if (inPark()) {
            setBacklight(false);
            SystemClock.sleep(OFF_MS);
            setBacklight(true);
            log.accept("Backlight turned off and on: " + state());
        } else {
            log.accept("Backlight step skipped: not in P");
        }

        if (!waitWhileOn(onAtMs + DISPLAY_AT_MS, carOn)) return false;
        if (inPark()) {
            writeMarker(boot + DARK);
            setBacklight(false);
            try {
                setDisplayPower(DISPLAY_OFF);
                SystemClock.sleep(OFF_MS);
            } catch (Throwable t) {
                log.accept("Display did not turn off: " + t);
            } finally {
                turnDisplayOn();
                writeMarker("");
            }
            log.accept("Display turned off and on: " + state());
        } else {
            log.accept("Display step skipped: not in P");
        }
        return waitUntilDriven(carOn);
    }

    /** A remote start switches the car on with nobody in it, so that alone doesn't count. */
    private boolean waitUntilDriven(BooleanSupplier carOn) {
        while (carOn.getAsBoolean()) {
            int gear = gear();
            if (gear > GearMonitor.GEAR_P && gear <= GearMonitor.GEAR_S) return true;
            SystemClock.sleep(DRIVEN_POLL_MS);
        }
        return false;
    }

    private void turnDisplayOn() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                setDisplayPower(DISPLAY_ON);
                break;
            } catch (Throwable t) {
                log.accept("Display did not turn on (try " + attempt + "): " + t);
                SystemClock.sleep(POLL_MS);
            }
        }
        setBacklight(true);
    }

    private static boolean waitWhileOn(long untilMs, BooleanSupplier carOn) {
        while (carOn.getAsBoolean()) {
            long left = untilMs - SystemClock.elapsedRealtime();
            if (left <= 0L) return true;
            SystemClock.sleep(Math.min(left, POLL_MS));
        }
        return false;
    }

    private boolean inPark() {
        return gear() == GearMonitor.GEAR_P;
    }

    /** The gear now, or -1 when the car doesn't answer. */
    int gear() {
        Object gearbox = BydDeviceHelper.getDevice("android.hardware.bydauto.gearbox.BYDAutoGearboxDevice", context);
        Object gear = BydDeviceHelper.callGetter(gearbox, "getGearboxAutoModeType");
        return gear instanceof Number ? ((Number) gear).intValue() : -1;
    }

    private void setBacklight(boolean on) {
        try {
            backlight(on);
        } catch (Throwable t) {
            log.accept("Backlight did not turn " + (on ? "on: " : "off: ") + t);
        }
    }

    void backlight(boolean on) throws Exception {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        PowerManager.class.getMethod(on ? "turnBacklightOn" : "turnBacklightOff", long.class)
                .invoke(pm, SystemClock.uptimeMillis());
    }

    /** The panel only: Android stays awake and apps see no screen-off. */
    void setDisplayPower(int mode) throws Exception {
        Class<?> control = Class.forName("android.view.SurfaceControl");
        Object token = control.getMethod("getInternalDisplayToken").invoke(null);
        if (token == null) throw new IllegalStateException("no internal display");
        Method set = control.getMethod("setDisplayPowerMode", IBinder.class, int.class);
        set.invoke(null, token, mode);
    }

    /** What Android asked for and what the panel driver reports, for the log. */
    String state() {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        Object asked;
        try {
            asked = PowerManager.class.getMethod("getPowerScreenStatus").invoke(pm);
        } catch (Throwable t) {
            asked = "?";
        }
        return "awake=" + pm.isInteractive() + " backlightAsked=" + asked + ' '
                + shell("dumpsys -t 2 display | grep -m4 -oE "
                + "'mScreenState=[A-Z_]+|mActualState=[A-Z_]+|mActualBacklight=[-0-9.]+|mStateChangeInProgress=[a-z]+';"
                + " cd /sys/class/backlight && for p in */brightness */actual_brightness */bl_power; do"
                + " [ -e $p ] && echo \"$p=$(cat $p 2>/dev/null || echo unreadable)\"; done");
    }

    private static String shell(String command) {
        Process process = null;
        try {
            process = new ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start();
            if (!process.waitFor(4, TimeUnit.SECONDS)) return "display state: timed out";
            byte[] buffer = new byte[1024];
            int read = process.getInputStream().read(buffer);
            return read <= 0 ? "" : new String(buffer, 0, read, StandardCharsets.UTF_8).trim().replace('\n', ' ');
        } catch (Throwable t) {
            return "display state: " + t.getMessage();
        } finally {
            if (process != null) process.destroyForcibly();
        }
    }

    private static String readMarker() {
        try {
            File file = ScratchRoot.file(MARKER);
            return file.isFile() ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private void writeMarker(String value) {
        try {
            Files.write(ScratchRoot.file(MARKER).toPath(), value.getBytes(StandardCharsets.US_ASCII));
        } catch (Throwable t) {
            log.accept("Could not save the first switch-on marker: " + t.getMessage());
        }
    }
}
