package com.overdrive.app.rails.bar;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.reflect.Method;

/**
 * fewer-layers: the hidden SurfaceControl.Transaction calls that turn a band's layer opaque together with a frame
 * already queued to it, as this head unit's framework has them. Android 10 builds differ here. AOSP's defers a
 * transaction until a frame of the layer its handle names ({@code deferTransactionUntil(SurfaceControl, IBinder, long)}
 * and {@code SurfaceControl.getHandle()}); BYD's DiLink 3 framework has neither, only Android 11's shape
 * ({@code deferTransactionUntil(SurfaceControl, SurfaceControl, long)}). Both have
 * {@code deferTransactionUntilSurface(SurfaceControl, Surface, long)}, the call their own SurfaceView defers its moves
 * with, so that one is taken first ({@link #SURFACE}); the others only where it is missing. The barrier is always the
 * band's own layer: SurfaceFlinger applies the change with the frame named, never with an older one.
 *
 * <p>Pure over the classes it is given ({@link #find}), so the tests run it on stand-ins of both frameworks.
 */
final class BarLayerCalls {
    /** {@code deferTransactionUntilSurface(sc, surface, frame)}: AOSP's Android 10 and BYD's. */
    static final int SURFACE = 1;
    /** {@code deferTransactionUntil(sc, sc, frame)}: BYD's Android 10, and Android 11. */
    static final int CONTROL = 2;
    /** {@code deferTransactionUntil(sc, sc.getHandle(), frame)}: AOSP's Android 10. */
    static final int HANDLE = 3;

    final int kind;
    private final Method defer;
    @Nullable private final Method handle;
    private final Method setOpaque;

    private BarLayerCalls(int kind, Method defer, @Nullable Method handle, Method setOpaque) {
        this.kind = kind;
        this.defer = defer;
        this.handle = handle;
        this.setOpaque = setOpaque;
    }

    /**
     * The calls on {@code transaction} (SurfaceControl.Transaction) for layers of {@code control} (SurfaceControl) and
     * buffers of {@code surface} (Surface). Throws NoSuchMethodException, naming everything missing, when there is no
     * setOpaque or no way to defer to a frame.
     */
    @NonNull
    static BarLayerCalls find(Class<?> transaction, Class<?> control, Class<?> surface) throws NoSuchMethodException {
        Method opaque = method(transaction, "setOpaque", control, boolean.class);
        Method defer = method(transaction, "deferTransactionUntilSurface", control, surface, long.class);
        if (opaque != null && defer != null) return new BarLayerCalls(SURFACE, defer, null, opaque);
        Method byControl = method(transaction, "deferTransactionUntil", control, control, long.class);
        if (opaque != null && byControl != null) return new BarLayerCalls(CONTROL, byControl, null, opaque);
        Method byHandle = method(transaction, "deferTransactionUntil", control, android.os.IBinder.class, long.class);
        Method handle = method(control, "getHandle");
        if (opaque != null && byHandle != null && handle != null) {
            return new BarLayerCalls(HANDLE, byHandle, handle, opaque);
        }
        throw new NoSuchMethodException((opaque == null ? "no setOpaque(SurfaceControl, boolean); " : "")
                + "no deferTransactionUntilSurface(SurfaceControl, Surface, long), deferTransactionUntil(SurfaceControl, "
                + "SurfaceControl, long) nor deferTransactionUntil(SurfaceControl, IBinder, long) with getHandle()");
    }

    /** Transaction t makes layer sc opaque or not; opaque together with frame (of surface, sc's own buffers). */
    void apply(Object t, Object sc, @Nullable Object surface, boolean opaque, long frame) throws Exception {
        if (opaque) {
            switch (kind) {
                case SURFACE:
                    if (surface == null) throw new IllegalStateException("no surface to defer to");
                    defer.invoke(t, sc, surface, frame);
                    break;
                case CONTROL:
                    defer.invoke(t, sc, sc, frame);
                    break;
                default:
                    defer.invoke(t, sc, handle != null ? handle.invoke(sc) : null, frame);
                    break;
            }
        }
        setOpaque.invoke(t, sc, opaque);
    }

    /** For the debug log: how this head unit defers to a frame. */
    String describe() {
        return kind == SURFACE ? "deferTransactionUntilSurface"
                : kind == CONTROL ? "deferTransactionUntil(SurfaceControl barrier)"
                : "deferTransactionUntil(IBinder handle)";
    }

    @Nullable
    private static Method method(Class<?> c, String name, Class<?>... params) {
        try {
            return c.getMethod(name, params);
        } catch (NoSuchMethodException | SecurityException | LinkageError missing) {
            return null;
        }
    }
}
