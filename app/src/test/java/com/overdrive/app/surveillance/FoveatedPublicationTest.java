package com.overdrive.app.surveillance;

import org.junit.Test;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class FoveatedPublicationTest {
    private static void publish(SurveillanceEngineGpu engine, byte[] bytes, int quadrant, long capture) {
        FoveatedCropper.Result crop = new FoveatedCropper.Result(
                bytes, quadrant, 1, 1, 1f, 0f, 1f, 0f, capture);
        engine.publishFoveatedResult(new SurveillanceEngineGpu.FoveatedServiceResult(true, crop));
    }

    @Test public void exactDeadlineIsInclusive() {
        assertFalse(SurveillanceEngineGpu.foveatedExpired(1, 500_000_000L));
        assertFalse(SurveillanceEngineGpu.foveatedExpired(1, 500_000_001L));
        assertTrue(SurveillanceEngineGpu.foveatedExpired(1, 500_000_002L));
    }

    @Test public void expiredReplacementRetiresOnlyItsOwnSlot() throws Exception {
        SurveillanceEngineGpu engine = new SurveillanceEngineGpu();
        byte[] rgb = {1, 2, 3};
        publish(engine, rgb, 0, 0);
        publish(engine, rgb, 1, 0);
        assertArrayEquals(rgb, engine.pollFoveatedSlot(0));
        long old = System.nanoTime() - 600_000_000L;
        assertTrue(old > 0);
        publish(engine, rgb, 0, old);
        assertNull(engine.pollFoveatedSlot(0));
        Field field = SurveillanceEngineGpu.class.getDeclaredField("foveatedSlots");
        field.setAccessible(true);
        AtomicReference<?>[] slots = (AtomicReference<?>[]) field.get(engine);
        assertNull(slots[0].get());
        assertArrayEquals(rgb, engine.pollFoveatedSlot(1));
        publish(engine, rgb, 0, System.nanoTime());
        assertArrayEquals(rgb, engine.pollFoveatedSlot(0));
    }

    @Test public void freshResultsKeepIndependentPixelsWhenTheCropperReusesItsBuffer() {
        SurveillanceEngineGpu engine = new SurveillanceEngineGpu();
        byte[] borrowed = {0, 2, 3};
        for (int quadrant = 0; quadrant < 4; quadrant++) {
            borrowed[0] = (byte) quadrant;
            publish(engine, borrowed, quadrant, System.nanoTime());
        }
        borrowed[0] = 9;
        for (int quadrant = 0; quadrant < 4; quadrant++) {
            byte[] owned = engine.pollFoveatedSlot(quadrant);
            assertNotSame(borrowed, owned);
            assertArrayEquals(new byte[]{(byte) quadrant, 2, 3}, owned);
        }
    }

    @Test public void legacyTimestampsKeepTheOwnedCopyAcrossEmptyPolls() {
        SurveillanceEngineGpu engine = new SurveillanceEngineGpu();
        for (long stamp : new long[]{0, -1}) {
            byte[] rgb = {1, 2, 3};
            publish(engine, rgb, 2, stamp);
            rgb[0] = 9;
            engine.publishFoveatedResult(null);
            engine.publishFoveatedResult(new SurveillanceEngineGpu.FoveatedServiceResult(true, null));
            assertArrayEquals(new byte[]{1, 2, 3}, engine.pollFoveatedSlot(2));
        }
    }
}
