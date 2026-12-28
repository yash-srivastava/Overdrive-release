package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.os.IBinder;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * fewer-layers: the band layers' calls are found on both Android 10 frameworks. AOSP's (the emulator) and BYD's DiLink 3
 * one (its SurfaceControl has no getHandle and no deferTransactionUntil(SurfaceControl, IBinder, long), only Android 11's
 * deferTransactionUntil(SurfaceControl, SurfaceControl, long)) both get the call their own SurfaceView defers with.
 */
public class BarLayerCallsTest {
    /** Stand-ins for SurfaceControl and Surface; every call on a transaction is written down. */
    public static class Control {
        static final IBinder HANDLE = (IBinder) java.lang.reflect.Proxy.newProxyInstance(
                IBinder.class.getClassLoader(), new Class<?>[] {IBinder.class}, (proxy, method, args) -> null);

        public IBinder getHandle() {
            return HANDLE;
        }
    }

    public static class NoHandleControl {
    }

    public static class Buffers {
    }

    static final List<String> calls = new ArrayList<>();

    /** AOSP's Android 10 SurfaceControl.Transaction. */
    public static class Aosp {
        public Aosp setOpaque(Control sc, boolean opaque) {
            calls.add("setOpaque " + opaque);
            return this;
        }

        public Aosp deferTransactionUntil(Control sc, IBinder handle, long frame) {
            calls.add("defer handle " + frame);
            return this;
        }

        public Aosp deferTransactionUntilSurface(Control sc, Buffers barrier, long frame) {
            calls.add("defer surface " + frame + (barrier != null ? "" : " (none)"));
            return this;
        }
    }

    /** BYD's DiLink 3 SurfaceControl.Transaction (Android 10). */
    public static class Byd {
        public Byd setOpaque(NoHandleControl sc, boolean opaque) {
            calls.add("setOpaque " + opaque);
            return this;
        }

        public Byd deferTransactionUntil(NoHandleControl sc, NoHandleControl barrier, long frame) {
            calls.add("defer control " + frame + (barrier == sc ? " (itself)" : ""));
            return this;
        }

        public Byd deferTransactionUntilSurface(NoHandleControl sc, Buffers barrier, long frame) {
            calls.add("defer surface " + frame);
            return this;
        }
    }

    /** Android 11's shape alone. */
    public static class ControlOnly {
        public ControlOnly setOpaque(NoHandleControl sc, boolean opaque) {
            calls.add("setOpaque " + opaque);
            return this;
        }

        public ControlOnly deferTransactionUntil(NoHandleControl sc, NoHandleControl barrier, long frame) {
            calls.add("defer control " + frame + (barrier == sc ? " (itself)" : ""));
            return this;
        }
    }

    /** The handle's shape alone (AOSP's own, without the surface one). */
    public static class HandleOnly {
        public HandleOnly setOpaque(Control sc, boolean opaque) {
            calls.add("setOpaque " + opaque);
            return this;
        }

        public HandleOnly deferTransactionUntil(Control sc, IBinder handle, long frame) {
            calls.add("defer handle " + frame + (handle == Control.HANDLE ? " (its own)" : ""));
            return this;
        }
    }

    /** A framework that can defer but not mark a layer opaque. */
    public static class NoOpaque {
        public NoOpaque deferTransactionUntilSurface(Control sc, Buffers barrier, long frame) {
            return this;
        }
    }

    @Test
    public void aospsAndBydsAndroid10_bothDeferToTheBandsOwnSurface() throws Exception {
        assertEquals(BarLayerCalls.SURFACE, BarLayerCalls.find(Aosp.class, Control.class, Buffers.class).kind);
        assertEquals(BarLayerCalls.SURFACE, BarLayerCalls.find(Byd.class, NoHandleControl.class, Buffers.class).kind);
    }

    @Test
    public void bydsFramework_hasNoneOfTheCallsCoreLookedUpBefore() {
        // What contract 10 looked up: deferTransactionUntil(SurfaceControl, IBinder, long) and getHandle(). Missing on
        // BYD's DiLink 3, so every band layer stayed translucent there (and nothing said so).
        try {
            Byd.class.getMethod("deferTransactionUntil", NoHandleControl.class, IBinder.class, long.class);
            fail("BYD's framework has no handle shape");
        } catch (NoSuchMethodException expected) {
            // as on the car
        }
        try {
            NoHandleControl.class.getMethod("getHandle");
            fail("BYD's SurfaceControl has no getHandle");
        } catch (NoSuchMethodException expected) {
            // as on the car
        }
    }

    @Test
    public void opaque_defersToTheFrame_thenMarksTheLayer() throws Exception {
        calls.clear();
        BarLayerCalls c = BarLayerCalls.find(Aosp.class, Control.class, Buffers.class);
        c.apply(new Aosp(), new Control(), new Buffers(), true, 41L);
        assertEquals(List.of("defer surface 41", "setOpaque true"), calls);
    }

    @Test
    public void translucent_isNeverDeferred() throws Exception {
        calls.clear();
        BarLayerCalls c = BarLayerCalls.find(Byd.class, NoHandleControl.class, Buffers.class);
        c.apply(new Byd(), new NoHandleControl(), null, false, 0L);
        assertEquals(List.of("setOpaque false"), calls);
    }

    @Test
    public void opaqueWithNoSurfaceToDeferTo_throwsBeforeTouchingTheLayer() throws Exception {
        calls.clear();
        BarLayerCalls c = BarLayerCalls.find(Aosp.class, Control.class, Buffers.class);
        try {
            c.apply(new Aosp(), new Control(), null, true, 41L);
            fail("an opaque layer is only ever deferred to a frame");
        } catch (IllegalStateException expected) {
            assertTrue(calls.isEmpty());
        }
    }

    @Test
    public void withoutTheSurfaceShape_android11sControlShape_withTheLayerItselfAsBarrier() throws Exception {
        calls.clear();
        BarLayerCalls c = BarLayerCalls.find(ControlOnly.class, NoHandleControl.class, Buffers.class);
        assertEquals(BarLayerCalls.CONTROL, c.kind);
        c.apply(new ControlOnly(), new NoHandleControl(), null, true, 7L);
        assertEquals(List.of("defer control 7 (itself)", "setOpaque true"), calls);
    }

    @Test
    public void withOnlyTheHandleShape_theLayersOwnHandle() throws Exception {
        calls.clear();
        BarLayerCalls c = BarLayerCalls.find(HandleOnly.class, Control.class, Buffers.class);
        assertEquals(BarLayerCalls.HANDLE, c.kind);
        c.apply(new HandleOnly(), new Control(), null, true, 9L);
        assertEquals(List.of("defer handle 9 (its own)", "setOpaque true"), calls);
    }

    @Test
    public void noWayToDeferOrNoSetOpaque_findsNothing() {
        for (Class<?> t : new Class<?>[] {NoOpaque.class, Object.class}) {
            try {
                BarLayerCalls.find(t, Control.class, Buffers.class);
                fail(t.getSimpleName() + " has no usable calls");
            } catch (NoSuchMethodException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("deferTransactionUntilSurface"));
            }
        }
        // the handle shape needs getHandle on the layer too
        try {
            BarLayerCalls.find(HandleOnly.class, NoHandleControl.class, Buffers.class);
            fail("no getHandle");
        } catch (NoSuchMethodException expected) {
            assertTrue(expected.getMessage().contains("getHandle"));
        }
    }
}
