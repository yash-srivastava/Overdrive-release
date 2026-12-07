package com.overdrive.app.remoteaccess;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import com.overdrive.app.byd.BydDeviceHelper;
import com.overdrive.app.byd.assist.DiLink5AssistOffGate;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.UnifiedConfigManager;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Sealion 7 (DiLink 5) key fob passive-approach receiver via {@code CarGeneralAdapterManager}.
 *
 * <p>On Sealion 7 DiLink 5 firmware, the legacy {@code BYDAutoManager} ("auto") service and OTA
 * CAN monitor table are absent/stubbed, so CAN {@code 0x180} cannot be subscribed via
 * {@code BYDAutoOtaDevice}. Instead, Bosch Vehicle HAL forwards PEPS key-battery bursts on
 * {@code 0x180} to VHAL property {@code 0x2140440a} ({@code KEY_BATTERY_LEVELR}), which
 * {@code CarAdapterService} dispatches unconditionally to
 * {@code OnCarGeneralChangedListener} under the normal app UID.
 *
 * <p>Observed live burst signatures on Sealion 7 (locked, ACC OFF):
 * <ul>
 *   <li>Passive PEPS presence poll (welcome/puddle lights ON): 6–7 frames (~50 ms spacing,
 *       ~250–350 ms span) with {@code val == 0}. Repeats roughly every 36–46 s while the fob
 *       remains in the welcome zone next to a locked car, and emits 0 frames while away.</li>
 *   <li>Post-lock walk-away: one passive {@code val == 0} burst ~10–11 s after locking; because
 *       activation counts as a burst and every flushed burst resets {@code lastBurstAtMs}, it is
 *       absorbed without emitting {@link #MASK_NEAR} until a full {@link #PRESENCE_HOLD_MS} of
 *       silence elapses.</li>
 *   <li>Active door-handle / fob button lock or unlock: 9–11 frames starting with {@code val == 2}
 *       (normal key battery during active auth), rejected here.</li>
 *   <li>Unlocked / idle: 0 frames (approach-only; departure locking is unsupported).</li>
 * </ul>
 */
final class Sealion7KeyFobReceiver {
    private static final String TAG = "Sealion7KeyFobReceiver";
    static final String LISTENER_CLASS =
            "com.ts.lib.caradapter.general.OnCarGeneralChangedListener";
    static final String PACKET_CLASS =
            "com.ts.lib.caradapter.general.GeneralPacket";
    static final String PACKET_VALUE_GETTER = "getKeyBatteryLevelR";
    static final int PROP_KEY_BATTERY_LEVELR = 0x2140440a;
    static final int MASK_AWAY = 4;
    static final int MASK_NEAR = 8;
    static final long BURST_GAP_MS = 180L;
    static final int MIN_PROXIMITY_FRAMES = 4;
    static final int MAX_PROXIMITY_FRAMES = 8;
    /** Silence window longer than the ~36–46 s PEPS re-poll interval required before NEAR/AWAY. */
    static final long PRESENCE_HOLD_MS = 60_000L;

    interface EventSink {
        void emit(int rawMask, long observedAtMs);
    }

    interface BurstObserver {
        void onBurst(int frames, boolean nonZero, long silenceMs, String outcome);
        void onAway(long silenceMs);
    }

    /**
     * Pure classifier for {@code 0x2140440a} frame bursts. Separates passive 4–8 frame
     * {@code val == 0} PEPS presence bursts from active {@code val != 0} / oversized button-auth
     * bursts. Activation ({@link #reset}) counts as a burst and every flushed burst of any kind
     * (absorbed, rejected, or refresh) updates {@code lastBurstAtMs}. {@link #MASK_NEAR} is
     * emitted only when at least {@link #PRESENCE_HOLD_MS} (60 s) of real silence preceded the
     * passive burst; otherwise the burst only refreshes presence. Thus a fob lingering in range
     * or hanging in a garage (~40 s PEPS polls) and a restart around a lock never false-unlock,
     * while a genuine approach after being away emits {@link #MASK_AWAY} then {@link #MASK_NEAR}.
     */
    static final class BurstClassifier {
        private final BurstObserver observer;
        private boolean inBurst;
        private long burstStartMs = -1L;
        private long lastFrameMs = -1L;
        private int frameCount;
        private boolean burstHasNonZero;
        private long lastBurstAtMs = -1L;
        private long silenceHoldMs = PRESENCE_HOLD_MS;
        private boolean awayEmitted;

        BurstClassifier() {
            this(null);
        }

        BurstClassifier(BurstObserver observer) {
            this.observer = observer;
        }

        synchronized void reset(long nowMs, boolean armPostLockSettle, long postLockQuietMs) {
            inBurst = false;
            burstStartMs = -1L;
            lastFrameMs = -1L;
            frameCount = 0;
            burstHasNonZero = false;
            lastBurstAtMs = nowMs;
            silenceHoldMs = Math.max(PRESENCE_HOLD_MS,
                    armPostLockSettle ? Math.max(0L, postLockQuietMs) : 0L);
            awayEmitted = false;
        }

        synchronized void onFrame(int value, long nowMs, EventSink sink) {
            if (inBurst && nowMs - lastFrameMs >= BURST_GAP_MS) {
                flushBurstLocked(sink);
            }
            if (!inBurst) {
                emitAwayIfSilentLocked(nowMs, sink);
                inBurst = true;
                burstStartMs = nowMs;
                frameCount = 0;
                burstHasNonZero = false;
            }
            lastFrameMs = nowMs;
            frameCount++;
            if (value != 0) burstHasNonZero = true;
        }

        synchronized void tick(long nowMs, EventSink sink) {
            if (inBurst && nowMs - lastFrameMs >= BURST_GAP_MS) {
                flushBurstLocked(sink);
            }
            if (!inBurst) {
                emitAwayIfSilentLocked(nowMs, sink);
            }
        }

        synchronized long wakeInMs(long nowMs) {
            long wait = Long.MAX_VALUE;
            if (inBurst) {
                wait = Math.min(wait, Math.max(1L, (lastFrameMs + BURST_GAP_MS) - nowMs));
            } else if (!awayEmitted && lastBurstAtMs >= 0L) {
                wait = Math.min(wait, Math.max(1L, (lastBurstAtMs + silenceHoldMs) - nowMs));
            }
            return wait;
        }

        private void emitAwayIfSilentLocked(long nowMs, EventSink sink) {
            if (!awayEmitted && lastBurstAtMs >= 0L && nowMs - lastBurstAtMs >= silenceHoldMs) {
                long silenceMs = nowMs - lastBurstAtMs;
                awayEmitted = true;
                if (observer != null) observer.onAway(silenceMs);
                sink.emit(MASK_AWAY, nowMs);
            }
        }

        private void flushBurstLocked(EventSink sink) {
            int count = frameCount;
            boolean nonZero = burstHasNonZero;
            long startMs = burstStartMs;
            long atMs = lastFrameMs;
            long silenceMs = lastBurstAtMs >= 0L ? (startMs - lastBurstAtMs) : -1L;
            boolean hadRealSilence = silenceMs >= silenceHoldMs;
            inBurst = false;
            burstStartMs = -1L;
            frameCount = 0;
            burstHasNonZero = false;
            // Every flushed burst of any kind (absorbed, rejected, or refresh) resets silence.
            lastBurstAtMs = atMs;
            awayEmitted = false;
            if (nonZero || count > MAX_PROXIMITY_FRAMES || count < MIN_PROXIMITY_FRAMES) {
                if (observer != null) observer.onBurst(count, nonZero, silenceMs, "rejected");
                return;
            }
            if (hadRealSilence) {
                if (observer != null) observer.onBurst(count, false, silenceMs, "near");
                sink.emit(MASK_NEAR, atMs);
            } else if (observer != null) {
                observer.onBurst(count, false, silenceMs, "refresh");
            }
        }
    }

    private final BurstClassifier classifier = new BurstClassifier(new BurstObserver() {
        @Override
        public void onBurst(int frames, boolean nonZero, long silenceMs, String outcome) {
            Log.i(TAG, "Burst frames=" + frames + " nonZero=" + nonZero
                    + " silenceMs=" + silenceMs + " outcome=" + outcome);
        }

        @Override
        public void onAway(long silenceMs) {
            Log.i(TAG, "Silence elapsed (" + silenceMs + "ms) -> away");
        }
    });
    private final Runnable wakeLoop;
    private volatile Object adapter;
    private volatile Object listener;
    private volatile Method unsubscribeMethod;
    private volatile long activeGeneration = -1L;
    private volatile EventSink activeSink;

    Sealion7KeyFobReceiver(Runnable wakeLoop) {
        this.wakeLoop = wakeLoop;
    }

    /** True only when DiLink 5 is selected and the user explicitly selected {@code sealion7}. */
    static boolean platformSupported() {
        try {
            if (!DiLink5Platform.isSelected()) return false;
            JSONObject vehicle = UnifiedConfigManager.getVehicle();
            if (vehicle == null) return false;
            return DiLink5AssistOffGate.modelConfirmedForProfile(
                    true, vehicle.optString("modelId", ""), vehicle.optString("modelSource", ""));
        } catch (Throwable unavailable) {
            return false;
        }
    }

    boolean activate(Context context, long generation, boolean armPostLockSettle,
                     long postLockQuietMs, EventSink sink) {
        deactivate();
        try {
            Object general = BydDeviceHelper.awaitDiLink5CarAdapter(
                    context, null, null, "general", 8, 80L);
            if (general == null) return false;
            ClassLoader loader = general.getClass().getClassLoader();
            Class<?> listenerType = Class.forName(LISTENER_CLASS, false, loader);
            Class<?> packetType = Class.forName(PACKET_CLASS, false, loader);
            Method getKeyBatteryLevelR = packetType.getMethod(PACKET_VALUE_GETTER);
            Method subscribe = general.getClass().getMethod("subscribeCarGeneralCallback", listenerType);
            Method unsubscribe = general.getClass().getMethod("unsubscribeCarGeneralCallback", listenerType);
            classifier.reset(SystemClock.elapsedRealtime(), armPostLockSettle, postLockQuietMs);
            activeGeneration = generation;
            activeSink = sink;
            Object proxy = Proxy.newProxyInstance(loader, new Class<?>[]{listenerType},
                    (p, method, args) -> {
                        if (method.getDeclaringClass() == Object.class) {
                            if ("hashCode".equals(method.getName())) return System.identityHashCode(p);
                            if ("equals".equals(method.getName())) return args != null && p == args[0];
                            if ("toString".equals(method.getName())) return "OverDriveSealion7KeyFob";
                        }
                        if (listener != p || activeGeneration != generation) return null;
                        if ("onCarGeneralChanged".equals(method.getName())
                                && args != null && args.length >= 3
                                && args[0] instanceof Integer
                                && (Integer) args[0] == PROP_KEY_BATTERY_LEVELR
                                && args[2] != null) {
                            try {
                                Object val = getKeyBatteryLevelR.invoke(args[2]);
                                if (val instanceof Integer) {
                                    EventSink currentSink = activeSink;
                                    if (currentSink != null) {
                                        classifier.onFrame((Integer) val, SystemClock.elapsedRealtime(), currentSink);
                                        wakeLoop.run();
                                    }
                                }
                            } catch (Throwable ignored) {
                                // Ignore malformed packet without tearing down the callback.
                            }
                        }
                        return null;
                    });
            adapter = general;
            listener = proxy;
            unsubscribeMethod = unsubscribe;
            Object subscribed = subscribe.invoke(general, proxy);
            if (Boolean.FALSE.equals(subscribed)) {
                Log.w(TAG, "subscribeCarGeneralCallback returned false");
                deactivate();
                return false;
            }
            Log.i(TAG, "Subscribed to CarGeneralAdapterManager 0x2140440a (postLockSettle="
                    + armPostLockSettle + ")");
            return true;
        } catch (Throwable failed) {
            Log.w(TAG, "Failed to subscribe to CarGeneralAdapterManager: "
                    + failed.getClass().getSimpleName() + ": " + failed.getMessage());
            deactivate();
            return false;
        }
    }

    boolean isBinderAlive() {
        Object current = adapter;
        return current != null && BydDeviceHelper.isDiLink5BinderServiceAlive(current);
    }

    void tick(long nowMs) {
        EventSink sink = activeSink;
        if (sink != null && listener != null) {
            classifier.tick(nowMs, sink);
        }
    }

    long wakeInMs(long nowMs) {
        return listener == null ? Long.MAX_VALUE : classifier.wakeInMs(nowMs);
    }

    void deactivate() {
        Object currentAdapter = adapter;
        Object currentListener = listener;
        Method currentUnsubscribe = unsubscribeMethod;
        activeGeneration = -1L;
        activeSink = null;
        listener = null;
        adapter = null;
        unsubscribeMethod = null;
        if (currentAdapter != null && currentListener != null && currentUnsubscribe != null) {
            try {
                currentUnsubscribe.invoke(currentAdapter, currentListener);
            } catch (Throwable ignored) {
                // Best-effort cleanup; service may already be unbound.
            }
        }
    }
}
