package com.overdrive.app.rails.panes;

import android.content.Context;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import com.overdrive.rails.panes.TouchBatch;

import java.lang.reflect.Method;

/**
 * Injects a pane's touches and keys into its display, in process (InputManager.injectInputEvent with the event's
 * display id), as ClusterInputRelay does for the cluster. Never display 0: a pane display id is always positive and
 * owned by this daemon, and an event without one is dropped.
 *
 * <p>One {@link Stream} per pane follows the gesture: a stream starts with DOWN, keeps its pointer set consistent and
 * ends with UP or CANCEL. Anything else (a lost DOWN, a stale or future time, a pointer the stream does not know)
 * cancels the gesture cleanly in the app instead of leaving a finger pressed. Samples keep the launcher's own times,
 * so the app's velocity tracking (flings) sees the real gesture.
 */
final class PaneInput {
    private PaneInput() {}

    private static final int INJECT_ASYNC = 0;
    /** Events older than this are from a stalled sender: the gesture is cancelled rather than replayed. */
    private static final long STALE_MS = 750L;

    private static volatile Object service;
    private static volatile Method inject;
    private static volatile Method motionDisplay;
    private static volatile Method keyDisplay;
    private static volatile boolean resolved;

    static boolean available() {
        resolve();
        return inject != null && motionDisplay != null;
    }

    private static void resolve() {
        if (resolved) return;
        synchronized (PaneInput.class) {
            if (resolved) return;
            try {
                Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                        .invoke(null, Context.INPUT_SERVICE);
                Object s = Class.forName("android.hardware.input.IInputManager$Stub")
                        .getMethod("asInterface", IBinder.class).invoke(null, b);
                inject = s.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
                motionDisplay = MotionEvent.class.getMethod("setDisplayId", int.class);
                keyDisplay = KeyEvent.class.getMethod("setDisplayId", int.class);
                service = s;
            } catch (Throwable unavailable) {
                inject = null;
            }
            resolved = true;
        }
    }

    private static boolean send(InputEvent ev) {
        try {
            Object r = inject.invoke(service, ev, INJECT_ASYNC);
            return !(r instanceof Boolean) || (Boolean) r;
        } catch (Throwable t) {
            return false;
        }
    }

    /** A key press (down and up) on {@code displayId}. */
    static boolean key(int displayId, int keyCode) {
        resolve();
        if (displayId <= 0 || inject == null || keyDisplay == null) return false;
        long now = SystemClock.uptimeMillis();
        try {
            KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD,
                    0, 0, InputDevice.SOURCE_KEYBOARD);
            KeyEvent up = new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD,
                    0, 0, InputDevice.SOURCE_KEYBOARD);
            keyDisplay.invoke(down, displayId);
            keyDisplay.invoke(up, displayId);
            boolean ok = send(down);
            // Always release what was pressed.
            return send(up) && ok;
        } catch (Throwable t) {
            return false;
        }
    }

    /** One pane's gesture. Not thread-safe: the host serialises a pane's touches. */
    static final class Stream {
        private final MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[TouchBatch.MAX_POINTERS];
        private final MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[TouchBatch.MAX_POINTERS];
        private final int[] down = new int[TouchBatch.MAX_POINTERS];
        private int downCount;
        private long downTime;
        private long lastTime;
        private int displayId;
        private boolean active;
        // The last sample, for a clean CANCEL.
        private final float[] lastX = new float[TouchBatch.MAX_POINTERS];
        private final float[] lastY = new float[TouchBatch.MAX_POINTERS];

        /** Injected-event statistics, for the diagnostics line: count and send-to-inject delay. */
        long events;
        long delaySumMs;
        long delayMaxMs;

        Stream() {
            for (int i = 0; i < props.length; i++) {
                props[i] = new MotionEvent.PointerProperties();
                coords[i] = new MotionEvent.PointerCoords();
            }
        }

        boolean active() {
            return active;
        }

        /**
         * Injects {@code b} into {@code display} (a {@code w}×{@code h} pane). Returns false when the event was
         * dropped (the gesture is then cancelled in the app).
         */
        boolean event(TouchBatch b, int display, int w, int h) {
            resolve();
            if (inject == null || motionDisplay == null || display <= 0 || b == null || !b.valid()) {
                cancel();
                return false;
            }
            long now = SystemClock.uptimeMillis();
            long t0 = b.times[0];
            long tn = b.times[b.sampleCount - 1];
            if (t0 < now - STALE_MS || tn > now + 50L || (active && t0 < lastTime)) {
                cancel();
                return false;
            }
            int action = b.action;
            if (action == MotionEvent.ACTION_DOWN) {
                cancel();
                if (b.pointerCount != 1) return false;
                active = true;
                displayId = display;
                downTime = b.downTime > 0 ? b.downTime : t0;
                downCount = 0;
            } else if (!active || display != displayId) {
                // A lost DOWN, or the pane moved to a new display mid-gesture.
                cancel();
                return false;
            }
            if (!consistent(b)) {
                cancel();
                return false;
            }
            int pc = b.pointerCount;
            for (int i = 0; i < pc; i++) {
                props[i].clear();
                props[i].id = b.ids[i];
                props[i].toolType = b.toolTypes[i] == 0 ? MotionEvent.TOOL_TYPE_FINGER : b.toolTypes[i];
            }
            fill(b, 0, pc, w, h);
            int encoded = action;
            if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
                encoded |= b.actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
            }
            MotionEvent ev = MotionEvent.obtain(downTime, t0, encoded, pc, props, coords, 0, 0, 1f, 1f, 0, 0,
                    b.source == 0 ? InputDevice.SOURCE_TOUCHSCREEN : b.source, 0);
            try {
                // Batched samples ride along as history, oldest first.
                for (int s = 1; s < b.sampleCount; s++) {
                    fill(b, s, pc, w, h);
                    ev.addBatch(b.times[s], coords, 0);
                }
                motionDisplay.invoke(ev, display);
                if (!send(ev)) {
                    active = false;
                    return false;
                }
            } catch (Throwable t) {
                active = false;
                return false;
            } finally {
                ev.recycle();
            }
            long delay = now - tn;
            events++;
            delaySumMs += Math.max(0, delay);
            if (delay > delayMaxMs) delayMaxMs = delay;
            lastTime = tn;
            remember(b, action, pc);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) clear();
            return true;
        }

        /** The pointer set must match what is down: DOWN adds one, POINTER_DOWN one more, the rest keep the set. */
        private boolean consistent(TouchBatch b) {
            int pc = b.pointerCount;
            switch (b.action) {
                case MotionEvent.ACTION_DOWN:
                    return pc == 1;
                case MotionEvent.ACTION_POINTER_DOWN: {
                    if (pc != downCount + 1) return false;
                    int added = b.ids[b.actionIndex];
                    for (int i = 0; i < downCount; i++) if (down[i] == added) return false;
                    return containsDown(b, b.actionIndex);
                }
                default:
                    return pc == downCount && containsDown(b, -1);
            }
        }

        private boolean containsDown(TouchBatch b, int skipIndex) {
            for (int i = 0; i < downCount; i++) {
                boolean found = false;
                for (int k = 0; k < b.pointerCount; k++) {
                    if (k != skipIndex && b.ids[k] == down[i]) {
                        found = true;
                        break;
                    }
                }
                if (!found) return false;
            }
            return true;
        }

        private void remember(TouchBatch b, int action, int pc) {
            int s = b.sampleCount - 1;
            if (action == MotionEvent.ACTION_POINTER_UP) {
                int n = 0;
                for (int i = 0; i < pc; i++) {
                    if (i == b.actionIndex) continue;
                    down[n] = b.ids[i];
                    lastX[n] = b.x(s, i);
                    lastY[n] = b.y(s, i);
                    n++;
                }
                downCount = n;
                return;
            }
            for (int i = 0; i < pc; i++) {
                down[i] = b.ids[i];
                lastX[i] = b.x(s, i);
                lastY[i] = b.y(s, i);
            }
            downCount = pc;
        }

        private void fill(TouchBatch b, int s, int pc, int w, int h) {
            for (int i = 0; i < pc; i++) {
                MotionEvent.PointerCoords c = coords[i];
                c.clear();
                c.x = clamp(b.x(s, i), w);
                c.y = clamp(b.y(s, i), h);
                float pr = b.pressure(s, i);
                c.pressure = pr > 0f && pr <= 4f ? pr : 1f;
                c.size = 1f;
            }
        }

        /** Ends the gesture in the app with a CANCEL at the last known positions. */
        void cancel() {
            if (active && downCount > 0 && inject != null && motionDisplay != null) {
                for (int i = 0; i < downCount; i++) {
                    props[i].clear();
                    props[i].id = down[i];
                    props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                    coords[i].clear();
                    coords[i].x = lastX[i];
                    coords[i].y = lastY[i];
                    coords[i].pressure = 1f;
                    coords[i].size = 1f;
                }
                long t = Math.max(lastTime, SystemClock.uptimeMillis());
                MotionEvent ev = MotionEvent.obtain(downTime, t, MotionEvent.ACTION_CANCEL, downCount, props, coords,
                        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
                try {
                    motionDisplay.invoke(ev, displayId);
                    send(ev);
                } catch (Throwable ignored) {
                    // The display is gone; nothing to cancel.
                } finally {
                    ev.recycle();
                }
            }
            clear();
        }

        private void clear() {
            active = false;
            downCount = 0;
            downTime = 0L;
            lastTime = 0L;
        }

        private static float clamp(float v, int size) {
            if (!(v == v)) return 0f;
            if (v < 0f) return 0f;
            float max = size - 1;
            return v > max ? max : v;
        }
    }
}
