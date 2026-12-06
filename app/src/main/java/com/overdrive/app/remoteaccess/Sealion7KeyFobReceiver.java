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
 * {@code CarGeneralAdapterManager.OnCarGeneralChangedListener} under the normal app UID.
 *
 * <p>Observed live burst signatures on Sealion 7 (locked, ACC OFF):
 * <ul>
 *   <li>Passive PEPS presence poll (welcome/puddle lights ON): 6–7 frames (~50 ms spacing,
 *       ~250–350 ms span) with {@code val == 0}. Repeats roughly every 36–46 s while the fob
 *       remains in the welcome zone next to a locked car, and emits 0 frames while away.</li>
 *   <li>Post-lock walk-away: one passive {@code val == 0} burst ~10–11 s after locking, absorbed
 *       inside the post-lock settle window as {@link #MASK_AWAY}.</li>
 *   <li>Active door-handle / fob button lock or unlock: 9–11 frames starting with {@code val == 2}
 *       (normal key battery during active auth), rejected here.</li>
 *   <li>Unlocked / idle: 0 frames (approach-only; departure locking is unsupported).</li>
 * </ul>
 */
final class Sealion7KeyFobReceiver {
    private static final String TAG = "Sealion7KeyFobReceiver";
    static final int PROP_KEY_BATTERY_LEVELR = 0x2140440a;
    static final int MASK_AWAY = 4;
    static final int MASK_NEAR = 8;
    static final long BURST_GAP_MS = 180L;
    static final int MIN_PROXIMITY_FRAMES = 4;
    static final int MAX_PROXIMITY_FRAMES = 8;
    static final long POST_LOCK_SETTLE_MS = 15_000L;
    /** Silence window longer than the ~36–46 s PEPS re-poll interval before re-arming AWAY. */
    static final long PRESENCE_HOLD_MS = 60_000L;

    interface EventSink {
        void emit(int rawMask, long observedAtMs);
    }

    /**
     * Pure classifier for {@code 0x2140440a} frame bursts. Separates passive 4–8 frame
     * {@code val == 0} PEPS presence bursts from active {@code val != 0} / oversized button-auth
     * bursts, absorbs the post-lock walk-away burst as {@link #MASK_AWAY}, emits {@link #MASK_NEAR}
     * once on entry, refreshes silently on subsequent PEPS re-polls while the fob stays beside the
     * locked car, and emits {@link #MASK_AWAY} after {@link #PRESENCE_HOLD_MS} of silence.
     */
    static final class BurstClassifier {
        private boolean inBurst;
        private long lastFrameMs = -1L;
        private int frameCount;
        private boolean burstHasNonZero;
        private boolean inWelcomeZone;
        private long lastPresenceAtMs = -1L;
        private long settleUntilMs = -1L;
        private boolean postLockAwayPending;

        synchronized void reset(long nowMs, boolean armPostLockSettle, long postLockQuietMs) {
            inBurst = false;
            lastFrameMs = -1L;
            frameCount = 0;
            burstHasNonZero = false;
            inWelcomeZone = false;
            lastPresenceAtMs = -1L;
            settleUntilMs = armPostLockSettle
                    ? nowMs + Math.max(POST_LOCK_SETTLE_MS, Math.max(0L, postLockQuietMs))
                    : -1L;
            postLockAwayPending = armPostLockSettle;
        }

        synchronized void onFrame(int value, long nowMs, EventSink sink) {
            if (inBurst && nowMs - lastFrameMs >= BURST_GAP_MS) {
                flushBurstLocked(sink);
            }
            if (!inBurst) {
                inBurst = true;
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
            if (postLockAwayPending && settleUntilMs >= 0L && nowMs >= settleUntilMs) {
                postLockAwayPending = false;
                settleUntilMs = -1L;
                sink.emit(MASK_AWAY, nowMs);
            }
            if (inWelcomeZone && lastPresenceAtMs >= 0L
                    && nowMs - lastPresenceAtMs >= PRESENCE_HOLD_MS) {
                inWelcomeZone = false;
                lastPresenceAtMs = -1L;
                sink.emit(MASK_AWAY, nowMs);
            }
        }

        synchronized long wakeInMs(long nowMs) {
            long wait = Long.MAX_VALUE;
            if (inBurst) {
                wait = Math.min(wait, Math.max(1L, (lastFrameMs + BURST_GAP_MS) - nowMs));
            }
            if (postLockAwayPending && settleUntilMs >= 0L) {
                wait = Math.min(wait, Math.max(1L, settleUntilMs - nowMs));
            }
            if (inWelcomeZone && lastPresenceAtMs >= 0L) {
                wait = Math.min(wait, Math.max(1L, (lastPresenceAtMs + PRESENCE_HOLD_MS) - nowMs));
            }
            return wait;
        }

        private void flushBurstLocked(EventSink sink) {
            int count = frameCount;
            boolean nonZero = burstHasNonZero;
            long atMs = lastFrameMs;
            inBurst = false;
            frameCount = 0;
            burstHasNonZero = false;
            if (nonZero || count > MAX_PROXIMITY_FRAMES) {
                if (nonZero) {
                    settleUntilMs = Math.max(settleUntilMs, atMs + POST_LOCK_SETTLE_MS);
                }
                return;
            }
            if (count < MIN_PROXIMITY_FRAMES) return;
            if (settleUntilMs >= 0L && atMs < settleUntilMs) {
                // First passive burst right after locking is the driver walking away.
                settleUntilMs = -1L;
                postLockAwayPending = false;
                inWelcomeZone = false;
                lastPresenceAtMs = -1L;
                sink.emit(MASK_AWAY, atMs);
                return;
            }
            settleUntilMs = -1L;
            postLockAwayPending = false;
            if (!inWelcomeZone) {
                inWelcomeZone = true;
                lastPresenceAtMs = atMs;
                sink.emit(MASK_NEAR, atMs);
            } else {
                // Repeated PEPS welcome-zone re-poll while fob stays next to the locked car:
                // refresh presence hold silently without emitting AWAY or a duplicate NEAR.
                lastPresenceAtMs = atMs;
            }
        }
    }

    private final BurstClassifier classifier = new BurstClassifier();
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
            Class<?> listenerType = Class.forName(
                    "com.ts.lib.caradapter.general.CarGeneralAdapterManager$OnCarGeneralChangedListener",
                    false, loader);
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
                                Object val = args[2].getClass().getMethod("getIntValue").invoke(args[2]);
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
            subscribe.invoke(general, proxy);
            Log.i(TAG, "Subscribed to CarGeneralAdapterManager 0x2140440a (postLockSettle="
                    + armPostLockSettle + ")");
            return true;
        } catch (Throwable failed) {
            Log.w(TAG, "Failed to subscribe to CarGeneralAdapterManager: "
                    + failed.getClass().getSimpleName());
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
