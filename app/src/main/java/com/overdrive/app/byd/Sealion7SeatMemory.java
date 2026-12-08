package com.overdrive.app.byd;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Driver-seat memory on a DiLink 5 car the owner confirmed as a Sealion 7, where the car differs from the
 * generic DiLink 5 path:
 * <ul>
 *   <li>A recall ({@code resetSeatParamsDriver(slot)}) answers nothing: no return value and no
 *       {@code onRecoverOrSaveParamsChanged}. A dispatched recall was sent; the seat position read back from
 *       the body adapter shows whether it moved.</li>
 *   <li>A second recall while the seat is still moving stops it, as touching a seat switch would. Nothing is
 *       sent while the seat moves, or while a recall that was just sent may not have started it yet.</li>
 * </ul>
 * Every other car keeps the generic path.
 */
public final class Sealion7SeatMemory {

    /** Longer than a full seat move from one end to the other. */
    static final long SEAT_TRAVEL_MS = 25_000L;
    /** A recall that is going to move the seat has started it by then. */
    static final long MOTION_START_MS = 2_000L;
    /** Two position reads this far apart that agree: the seat is still. */
    static final long STILL_CHECK_MS = 600L;
    static final long OBSERVE_POLL_MS = 250L;
    /**
     * Positions are 0..100 in 0.5 steps. A moving seat or mirror covers several units in {@link #STILL_CHECK_MS};
     * one step either way is treated as read noise, so a still seat never reads as moving.
     */
    private static final double MOVE_EPSILON = 0.75;
    private static final double UNAVAILABLE = 127.5;
    /** Seat and mirror axes the body adapter reads on the Sealion 7 (#1686, #1770); a memory move can use both. */
    private static final String[] AXES = {
            "HORIZONTAL", "BACKREST", "HEIGHT", "SITPOINT", "LEGHOLDER",
            "LEFT_H", "LEFT_V", "RIGHT_H", "RIGHT_V"};

    enum Gate { SEND, JUST_SENT, MOVING, UNKNOWN_RECENT }

    private static final Object LOCK = new Object();
    private static long lastRecallSentAtElapsedMs;

    private Sealion7SeatMemory() {}

    /** DiLink 5 with the Sealion 7 confirmed in Settings, the same rule as its other model-specific writes. */
    public static boolean applies() {
        try {
            if (!com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) return false;
            JSONObject vehicle = com.overdrive.app.config.UnifiedConfigManager.getVehicle();
            return vehicle != null && com.overdrive.app.byd.assist.DiLink5AssistOffGate.modelConfirmedForProfile(
                    true, vehicle.optString("modelId", ""), vehicle.optString("modelSource", ""));
        } catch (Throwable unavailable) {
            return false;
        }
    }

    static void noteRecallSent(long nowElapsedMs) {
        synchronized (LOCK) {
            lastRecallSentAtElapsedMs = nowElapsedMs;
        }
    }

    /** Time since this process last sent a recall, or {@link Long#MAX_VALUE} when it has not. */
    static long sinceLastRecall(long nowElapsedMs) {
        synchronized (LOCK) {
            return lastRecallSentAtElapsedMs > 0L
                    ? Math.max(0L, nowElapsedMs - lastRecallSentAtElapsedMs) : Long.MAX_VALUE;
        }
    }

    /** A recall sent this recently may not have started the seat yet, so no reading can clear the next one. */
    static boolean justSent(long sinceLastRecallMs) {
        return sinceLastRecallMs < MOTION_START_MS;
    }

    /**
     * Position reads {@link #STILL_CHECK_MS} apart before a send: one gap normally, two within
     * {@link #SEAT_TRAVEL_MS} of a recall, whose move can pause between axes.
     */
    static int stillChecks(long sinceLastRecallMs) {
        return sinceLastRecallMs < SEAT_TRAVEL_MS ? 2 : 1;
    }

    /**
     * Whether a recall or save may be sent now, from {@link #movedAcross} over the reads before it. With no
     * reading, only a recall sent within {@link #SEAT_TRAVEL_MS} holds it back.
     */
    static Gate gate(long sinceLastRecallMs, Boolean moved) {
        if (justSent(sinceLastRecallMs)) return Gate.JUST_SENT;
        if (Boolean.TRUE.equals(moved)) return Gate.MOVING;
        if (moved == null && sinceLastRecallMs < SEAT_TRAVEL_MS) return Gate.UNKNOWN_RECENT;
        return Gate.SEND;
    }

    /** TRUE when any consecutive pair of reads moved, FALSE when every pair was compared and agreed, else null. */
    static Boolean movedAcross(double[]... reads) {
        if (reads == null || reads.length < 2) return null;
        boolean unknown = false;
        for (int i = 1; i < reads.length; i++) {
            Boolean pair = moved(reads[i - 1], reads[i]);
            if (Boolean.TRUE.equals(pair)) return Boolean.TRUE;
            if (pair == null) unknown = true;
        }
        return unknown ? null : Boolean.FALSE;
    }

    static String reason(Gate gate) {
        switch (gate) {
            case JUST_SENT: return "a recall was sent less than " + MOTION_START_MS + " ms ago";
            case MOVING: return "the seat is moving";
            case UNKNOWN_RECENT: return "the seat position is unreadable and a recall was sent less than "
                    + SEAT_TRAVEL_MS + " ms ago";
            default: return "clear";
        }
    }

    /** The seat API's {@code reason} for a gate that holds a send back (shown on the tile), else null. */
    static String holdCode(Gate gate) {
        switch (gate) {
            case JUST_SENT: return "seat_memory_just_sent";
            case MOVING: return "seat_memory_moving";
            case UNKNOWN_RECENT: return "seat_memory_unreadable";
            default: return null;
        }
    }

    /** TRUE when any axis read on both sides changed, FALSE when they all agree, null when none was read. */
    static Boolean moved(double[] before, double[] after) {
        if (before == null || after == null || before.length != after.length) return null;
        boolean compared = false;
        for (int i = 0; i < before.length; i++) {
            if (Double.isNaN(before[i]) || Double.isNaN(after[i])) continue;
            compared = true;
            if (Math.abs(before[i] - after[i]) > MOVE_EPSILON) return Boolean.TRUE;
        }
        return compared ? Boolean.FALSE : null;
    }

    /** The {@link #AXES} from a body-adapter read, NaN where the car gives no position; null without an adapter. */
    static double[] sample(Object bodyAdapter) {
        if (bodyAdapter == null) return null;
        return fromAxes(BodyworkSeatProbe.readDiLink5PositionAxes(bodyAdapter));
    }

    static double[] fromAxes(JSONObject axes) {
        if (axes == null) return null;
        double[] values = new double[AXES.length];
        for (int i = 0; i < AXES.length; i++) {
            double v = axes.optDouble(AXES[i], Double.NaN);
            values[i] = v >= 0.0 && v < UNAVAILABLE ? v : Double.NaN;
        }
        return values;
    }

    /**
     * Compact, for a log line the bridge caps at 240 characters: slide/backrest/height/cushion/leg rest, then
     * the four mirror axes after a bar, "-" for no reading.
     */
    static String describe(double[] values) {
        if (values == null) return "unreadable";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < AXES.length && i < values.length; i++) {
            if (i > 0) out.append(i == 5 ? '|' : '/');
            double v = values[i];
            if (Double.isNaN(v)) out.append('-');
            else if (v == Math.rint(v)) out.append((long) v);
            else out.append(String.format(Locale.ROOT, "%.1f", v));
        }
        return out.toString();
    }

    /** One way to send a slot to the car: the adapter's own method or, without it, its AIDL service's. */
    static final class Call {
        final Object target;
        final Method method;
        final String route;

        Call(Object target, Method method, String route) {
            this.target = target;
            this.method = method;
            this.route = route;
        }

        Object invoke(int slot) throws Exception {
            try {
                return method.invoke(target, slot);
            } catch (java.lang.reflect.InvocationTargetException failure) {
                Throwable cause = failure.getCause();
                throw cause instanceof Exception ? (Exception) cause : failure;
            }
        }
    }

    /**
     * {@code name(int)} on the setting adapter, else on the {@code ISettingService} proxy it wraps. Both are the
     * car's own framework classes, so the binder transaction number comes from the car, looked up by name.
     */
    static Call resolve(Object adapter, String name) {
        if (adapter == null || name == null) return null;
        Method own = intMethod(adapter.getClass(), name);
        if (own != null) return new Call(adapter, own, "adapter");
        Object service = aidlService(adapter);
        Method aidl = service != null ? intMethod(service.getClass(), name) : null;
        return aidl != null ? new Call(service, aidl, "aidl") : null;
    }

    private static Method intMethod(Class<?> type, String name) {
        try {
            return type.getMethod(name, int.class);
        } catch (NoSuchMethodException | SecurityException missing) {
            return null;
        }
    }

    private static Object aidlService(Object adapter) {
        for (Class<?> type = adapter.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField("mService");
                field.setAccessible(true);
                Object service = field.get(adapter);
                return service instanceof android.os.IInterface ? service : null;
            } catch (NoSuchFieldException next) {
                // keep walking up
            } catch (Throwable unavailable) {
                return null;
            }
        }
        return null;
    }

    /** The driver seat system's work status, logged next to a recall to learn what it reports; null if absent. */
    static Object workStatus(Object settingAdapter) {
        if (settingAdapter == null) return null;
        try {
            return settingAdapter.getClass().getMethod("getMainDrivingSeatSysWorkingStatus").invoke(settingAdapter);
        } catch (Throwable unavailable) {
            return null;
        }
    }
}
