package com.overdrive.app.power;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;

/**
 * BYD's ignition broadcasts, received in a daemon process, as a check on a stuck bodywork power
 * level (#1831).
 *
 * <p>After a head-unit restart while parked, a Seal (D50F, default mode) kept answering
 * {@code BYDAutoBodyworkDevice.getPowerLevel()} with OFF for minutes after the driver switched on,
 * and the bodywork listener never delivered the change. The getter is a live call into BYD's
 * native client, so the stale value sits inside BYD's stack. BYD's power manager also announces
 * ignition with {@code com.byd.action.ACC_ON} / {@code IGN_ON} and switch-off with
 * {@code ACC_OFF}. Those come from a different part of BYD's stack, so each daemon that reads the
 * power level registers for them directly.
 *
 * <p>Rule, per process: after ACC_ON/IGN_ON, a raw power level of OFF (0) or ACC (1) reads as ON
 * (2) until one of these happens:
 * <ul>
 *   <li>ACC_OFF arrives;</li>
 *   <li>the getter itself reads ON or OK, so it is working again;</li>
 *   <li>the bodywork listener delivers a power-level change.</li>
 * </ul>
 * Every other value passes through, and nothing changes on a car that never sends these
 * broadcasts. DiLink 5 mode has its own ACC judge and is left alone.
 *
 * <p>The camera daemon takes its ACC state from AccSentry, so there the rule also stands down while
 * AccSentry's latest state is OFF ({@link #setAccSentrySaysOff}). Its own resync probes then can't
 * push an ON that AccSentry hasn't made.
 */
public final class IgnitionBroadcastOverride {

    public static final String ACTION_ACC_ON = "com.byd.action.ACC_ON";
    public static final String ACTION_IGN_ON = "com.byd.action.IGN_ON";
    public static final String ACTION_ACC_OFF = "com.byd.action.ACC_OFF";

    /** What the receiver saw; for the caller to act on and log. */
    public interface Listener {
        void onIgnitionBroadcast(String action, boolean on);
    }

    private static final Object LOCK = new Object();
    private static boolean active;
    private static boolean accSentrySaysOff;

    private IgnitionBroadcastOverride() {}

    /** Records a broadcast. Returns true for ON (ACC_ON/IGN_ON), false for ACC_OFF. */
    public static boolean onBroadcast(String action) {
        boolean on = ACTION_ACC_ON.equals(action) || ACTION_IGN_ON.equals(action);
        synchronized (LOCK) {
            active = on;
        }
        return on;
    }

    /** Camera daemon: AccSentry's latest published ACC state. */
    public static void setAccSentrySaysOff(boolean off) {
        synchronized (LOCK) {
            accSentrySaysOff = off;
        }
    }

    /** The bodywork listener delivered a power-level change: the getter is live again. */
    public static void onListenerPowerEvent() {
        synchronized (LOCK) {
            active = false;
        }
    }

    /** The level to act on for a raw {@code getPowerLevel()} reading. */
    public static int correct(int rawLevel) {
        synchronized (LOCK) {
            if (!active) return rawLevel;
            if (rawLevel == 0 || rawLevel == 1) return accSentrySaysOff ? rawLevel : 2;
            if (rawLevel == 2 || rawLevel == 3) active = false;
            return rawLevel;
        }
    }

    public static boolean isActive() {
        synchronized (LOCK) {
            return active;
        }
    }

    /** Test seam. */
    static void reset() {
        synchronized (LOCK) {
            active = false;
            accSentrySaysOff = false;
        }
    }

    /**
     * Registers for the three broadcasts on {@code handler}'s thread. Outside DiLink 5 mode each
     * broadcast updates the rule, then reaches {@code listener}. Returns null if registration
     * failed.
     */
    public static BroadcastReceiver register(Context context, Handler handler, Listener listener) {
        if (context == null) return null;
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                String action = intent != null ? intent.getAction() : null;
                if (action == null) return;
                if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) return;
                boolean on = onBroadcast(action);
                if (listener != null) listener.onIgnitionBroadcast(action, on);
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_ACC_ON);
        filter.addAction(ACTION_IGN_ON);
        filter.addAction(ACTION_ACC_OFF);
        try {
            context.registerReceiver(receiver, filter, null, handler);
            return receiver;
        } catch (Throwable failure) {
            return null;
        }
    }
}
