package com.overdrive.app.power;

import android.content.Context;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDeviceHelper;
import com.overdrive.app.logging.DaemonLogger;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Log-only 12 V probe for a parked keep-awake session. It only reads; it never writes to the car.
 *
 * <p>The car's own 12 V reading ({@code BYDAutoOtaDevice.getBatteryPowerVoltage}) stops changing
 * once the car's network sleeps, so a head unit that keeps itself awake cannot see the 12 V fall.
 * Every {@link #SAMPLE_INTERVAL_MS} this logs every candidate 12 V source side by side, with how
 * long the car's reading has stayed the same, so a field log shows which source keeps moving while
 * the car sleeps. A low-12V stop can only be built on a source that does.
 *
 * <p>Owned by the acc_sentry monitor reconciler: started with the parked monitors, stopped with
 * them. Not run on DiLink 5, whose parked hold has its own 12 V sampling.
 */
public final class ParkedVoltageProbe {

    private static final String TAG = "ParkedVoltageProbe";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    static final long FIRST_SAMPLE_DELAY_MS = 30_000L;
    static final long SAMPLE_INTERVAL_MS = 5 * 60_000L;

    // DiCarServer feature ids.
    static final int POWER_LOW_VOLTAGE = 0x12D0003D;
    static final int ENERGY_LOW_VOLTAGE_SIDE_VOLTAGE = 0x36D00020;
    static final int ENERGY_LOW_VOLTAGE_SIDE_CURRENT = 0x36D00028;
    static final int ENERGY_DC_WORK_MODE = 0x36D00030;

    private static final String POWER_DEVICE = "android.hardware.bydauto.power.BYDAutoPowerDevice";
    private static final String OTA_DEVICE = "android.hardware.bydauto.ota.BYDAutoOtaDevice";
    private static final String ENERGY_DEVICE = "android.hardware.bydauto.energy.BYDAutoEnergyDevice";
    private static final String BODYWORK_DEVICE =
            "android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice";

    /** The source whose staleness is reported as {@code carSameMin}. */
    static final String CAR_SOURCE = "car";

    private static final Object lock = new Object();
    private static ScheduledThreadPoolExecutor executor; // guarded by lock

    private ParkedVoltageProbe() {}

    /** Starts sampling; a no-op when already running or on DiLink 5. Never throws. */
    public static void start(Context context) {
        synchronized (lock) {
            if (executor != null) return;
            try {
                if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                    logger.info("not started: DiLink 5 samples 12 V in its own parked hold");
                    return;
                }
                final Sampler sampler = new Sampler(
                        productionSources(context), ParkedVoltageProbe::formatEventValue);
                final long startedMs = SystemClock.elapsedRealtime();
                final Context ctx = context;
                ScheduledThreadPoolExecutor ex = new ScheduledThreadPoolExecutor(1,
                        com.overdrive.app.daemon.DaemonThreads.factory(
                                TAG, com.overdrive.app.daemon.DaemonThreads.Work.TELEMETRY));
                ex.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
                ex.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                ex.scheduleWithFixedDelay(() -> {
                    try {
                        if (sampler.samples() == 0) {
                            logger.info("getters: " + getterNames(ctx));
                        }
                        logger.info(sampler.sample(SystemClock.elapsedRealtime(), startedMs));
                    } catch (Throwable t) {
                        // A throw would cancel the periodic task; one bad sample must not.
                        logger.warn("sample failed: " + t.getClass().getSimpleName());
                    }
                }, FIRST_SAMPLE_DELAY_MS, SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);
                executor = ex;
                logger.info("started: one line every " + (SAMPLE_INTERVAL_MS / 60_000L)
                        + " min while parked (read only)");
            } catch (Throwable t) {
                logger.warn("start failed: " + t.getMessage());
            }
        }
    }

    /** Stops sampling. Does not wait for a read in flight. Never throws. */
    public static void stop() {
        synchronized (lock) {
            if (executor == null) return;
            try {
                executor.shutdownNow();
            } catch (Throwable ignored) {
            }
            executor = null;
            logger.info("stopped");
        }
    }

    static boolean isRunning() {
        synchronized (lock) {
            return executor != null;
        }
    }

    // ── Sampling ────────────────────────────────────────────────────

    /** One named read. */
    static final class Source {
        final String name;
        final Callable<Object> read;

        Source(String name, Callable<Object> read) {
            this.name = name;
            this.read = read;
        }
    }

    /** Reads every source once per {@link #sample} and formats one line. One thread only. */
    static final class Sampler {
        private final List<Source> sources;
        private final Function<Object, String> otherFormatter;
        private int samples;
        private String lastCar;
        private long carSinceMs = -1L;

        Sampler(List<Source> sources, Function<Object, String> otherFormatter) {
            this.sources = sources;
            this.otherFormatter = otherFormatter;
        }

        int samples() {
            return samples;
        }

        String sample(long nowMs, long startedMs) {
            samples++;
            StringBuilder line = new StringBuilder(160)
                    .append("12V #").append(samples)
                    .append(" parkedMin=").append(Math.max(0L, nowMs - startedMs) / 60_000L);
            String car = null;
            for (Source source : sources) {
                String value = read(source);
                line.append(' ').append(source.name).append('=').append(value);
                if (CAR_SOURCE.equals(source.name)) car = value;
            }
            if (car != null) {
                if (!car.equals(lastCar)) {
                    lastCar = car;
                    carSinceMs = nowMs;
                }
                line.append(" carSameMin=").append(Math.max(0L, nowMs - carSinceMs) / 60_000L);
            }
            return line.toString();
        }

        private String read(Source source) {
            try {
                return format(source.read.call(), otherFormatter);
            } catch (Throwable t) {
                return "err:" + t.getClass().getSimpleName();
            }
        }
    }

    static String format(Object value, Function<Object, String> otherFormatter) {
        if (value == null) return "n/a";
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return String.valueOf(d);
            String s = String.format(Locale.US, "%.3f", d);
            s = s.replaceAll("0+$", "");
            return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
        }
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        return otherFormatter.apply(value);
    }

    /** A {@code BYDAutoEventValue}: the HAL fills only the field matching the requested type. */
    private static String formatEventValue(Object value) {
        double d = BydDeviceHelper.getDoubleValue(value);
        return "ev(i" + BydDeviceHelper.getIntValue(value)
                + ",d" + (Double.isNaN(d) ? "n/a" : format(d, String::valueOf)) + ")";
    }

    // ── Hardware reads (getters only) ───────────────────────────────

    private static List<Source> productionSources(Context ctx) {
        List<Source> s = new ArrayList<>();
        s.add(new Source("mcu", () -> BydDeviceHelper.callGetter(device(POWER_DEVICE, ctx),
                "getMcuStatus")));
        s.add(new Source("hu", () -> BydDeviceHelper.callGetter(device(POWER_DEVICE, ctx),
                "getBatteryVoltage")));
        s.add(new Source("huLow", () -> BydDeviceHelper.callGetProbing(
                device(POWER_DEVICE, ctx), POWER_LOW_VOLTAGE, true)));
        s.add(new Source(CAR_SOURCE, () -> BydDeviceHelper.callGetter(device(OTA_DEVICE, ctx),
                "getBatteryPowerVoltage")));
        s.add(new Source("carAlt", () -> {
            Object ota = device(OTA_DEVICE, ctx);
            Object v = BydDeviceHelper.callGetter(ota, "getBatteryVoltage");
            return v != null ? v : BydDeviceHelper.callGetter(ota, "getBatteryVoltage", 0);
        }));
        s.add(new Source("lvV", () -> BydDeviceHelper.callGetProbing(
                device(ENERGY_DEVICE, ctx), ENERGY_LOW_VOLTAGE_SIDE_VOLTAGE, false)));
        s.add(new Source("lvA", () -> BydDeviceHelper.callGetProbing(
                device(ENERGY_DEVICE, ctx), ENERGY_LOW_VOLTAGE_SIDE_CURRENT, false)));
        s.add(new Source("dc", () -> BydDeviceHelper.callGetProbing(
                device(ENERGY_DEVICE, ctx), ENERGY_DC_WORK_MODE, true)));
        s.add(new Source("level", () -> BydDeviceHelper.callGetter(device(BODYWORK_DEVICE, ctx),
                "getBatteryVoltageLevel")));
        return s;
    }

    private static Object device(String className, Context ctx) {
        return BydDeviceHelper.getDevice(className, ctx);
    }

    /** Public no-arg getters about voltage or battery on the power and OTA devices; names only. */
    private static String getterNames(Context ctx) {
        StringBuilder out = new StringBuilder();
        for (String className : new String[] {POWER_DEVICE, OTA_DEVICE}) {
            Object device = device(className, ctx);
            out.append(className.substring(className.lastIndexOf('.') + 1)).append('[');
            if (device != null) out.append(String.join(",", voltageGetters(device.getClass())));
            else out.append("n/a");
            out.append("] ");
        }
        return out.toString().trim();
    }

    static List<String> voltageGetters(Class<?> type) {
        List<String> names = new ArrayList<>();
        for (Method m : type.getMethods()) {
            String n = m.getName();
            String lower = n.toLowerCase(Locale.US);
            if (m.getParameterCount() == 0
                    && !Modifier.isStatic(m.getModifiers())
                    && (n.startsWith("get") || n.startsWith("is"))
                    && (lower.contains("volt") || lower.contains("batt"))
                    && !names.contains(n)) {
                names.add(n);
            }
        }
        String[] sorted = names.toArray(new String[0]);
        Arrays.sort(sorted);
        return Arrays.asList(sorted);
    }
}
