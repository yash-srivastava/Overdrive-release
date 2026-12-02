package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.monitor.GearMonitor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * #1001 follow-up: the car-view hold after event 1008 used to end on its timer and once
 * restarted our camera while BYD's factory camera view (com.byd.avc) was still open.
 */
public class FactoryCameraViewHoldTest {

    private static final long EVENT = 100_000L;
    private static final int R = GearMonitor.GEAR_R;
    private static final int D = GearMonitor.GEAR_D;

    @Test
    public void timedHoldNeverAsksTheProbe() {
        AtomicInteger probes = new AtomicInteger();
        assertEquals(CarViewStreamHold.HOLD, CarViewStreamHold.holdDecision(true, EVENT, false, D,
                EVENT + 10_000L, () -> { probes.incrementAndGet(); return true; }));
        assertEquals(0, probes.get());
    }

    @Test
    public void pastTheTimerTheOpenFactoryViewKeepsTheHold() {
        // Field case: hold started in D, the 30 s D cap ran out while AutoVideoActivity was resumed.
        long t = EVENT + CarViewStreamHold.CAR_VIEW_MAX_MS + 1_000L;
        assertEquals(CarViewStreamHold.HOLD_FACTORY_VIEW,
                CarViewStreamHold.holdDecision(true, EVENT, false, D, t, () -> true));
        assertTrue(CarViewStreamHold.holds(CarViewStreamHold.HOLD_FACTORY_VIEW));
    }

    @Test
    public void viewGoneOrUnknownReleasesPromptly() {
        long t = EVENT + CarViewStreamHold.CAR_VIEW_MAX_MS + 1_000L;
        assertEquals(CarViewStreamHold.LAPSED,
                CarViewStreamHold.holdDecision(true, EVENT, false, D, t, () -> false));
        assertEquals(CarViewStreamHold.LAPSED,
                CarViewStreamHold.holdDecision(true, EVENT, false, D, t, () -> null));
        assertFalse(CarViewStreamHold.holds(CarViewStreamHold.LAPSED));
    }

    @Test
    public void absoluteCapEndsAStuckView() {
        long t = EVENT + CarViewStreamHold.FACTORY_VIEW_CAP_MS;
        assertEquals(CarViewStreamHold.CAPPED,
                CarViewStreamHold.holdDecision(true, EVENT, false, R, t, () -> true));
        assertFalse(CarViewStreamHold.holds(CarViewStreamHold.CAPPED));
    }

    @Test
    public void framesBackOrOtherPlatformsNeverHold() {
        long t = EVENT + 1_000L;
        assertEquals(CarViewStreamHold.NO_HOLD,
                CarViewStreamHold.holdDecision(true, EVENT, true, D, t, () -> true));
        assertEquals(CarViewStreamHold.NO_HOLD,
                CarViewStreamHold.holdDecision(false, EVENT, false, D, t, () -> true));
        assertEquals(CarViewStreamHold.NO_HOLD,
                CarViewStreamHold.holdDecision(true, 0L, false, D, t, () -> true));
    }

    @Test
    public void halErrorRestartIsHeldTheSameWay() {
        long word = CarViewStreamState.pack(EVENT, false);
        long t = EVENT + CarViewStreamHold.CAR_VIEW_MAX_MS + 5_000L;
        assertTrue(CarViewStreamHold.errorRestartHeld(true, word, D, t, () -> true));
        assertFalse(CarViewStreamHold.errorRestartHeld(true, word, D, t, () -> false));
        assertFalse(CarViewStreamHold.errorRestartHeld(true, word, D, t));
    }

    @Test
    public void coldOpenWaitsForTheViewButNotForever() {
        assertTrue(CarViewStreamHold.deferOpenForFactoryView(true, true, 0L));
        assertTrue(CarViewStreamHold.deferOpenForFactoryView(true, true,
                CarViewStreamHold.FACTORY_VIEW_OPEN_DEFER_MS - 1));
        assertFalse(CarViewStreamHold.deferOpenForFactoryView(true, true,
                CarViewStreamHold.FACTORY_VIEW_OPEN_DEFER_MS));
        assertFalse(CarViewStreamHold.deferOpenForFactoryView(true, false, 0L));
        assertFalse(CarViewStreamHold.deferOpenForFactoryView(true, null, 0L));
        assertFalse(CarViewStreamHold.deferOpenForFactoryView(false, true, 0L));
    }

    @Test
    public void probeMatchesOnlyTheFactoryCameraPackage() {
        assertTrue(FactoryCameraView.matches("com.byd.avc"));
        assertFalse(FactoryCameraView.matches("com.byd.launcher"));
        assertNull(FactoryCameraView.matches(null));
    }

    @Test
    public void wiring() throws Exception {
        String cam = read("app/src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java");
        assertTrue(cam.contains("ReverseViewCameraGate.freshGear(), now, FactoryCameraView::isTop);"));
        assertTrue(cam.contains("FactoryCameraView::isTop)) {"));
        assertTrue(cam.contains("public boolean isCarViewHoldActive()"));
        String gate = read("app/src/main/java/com/overdrive/app/camera/ReverseViewCameraGate.java");
        assertTrue(gate.contains("return awaitFactoryViewClosed(stillRequired, log);"));
        String rmm = read("app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java");
        assertTrue(rmm.contains("carViewHold = pipeline.isCarViewHoldActive();"));
        assertTrue(rmm.contains("boolean wedgeDetected = wedgeSymptoms && !deferWedgeForCarView(carViewHold);"));
        String probe = read("app/src/main/java/com/overdrive/app/server/GlassWidgetsApiHandler.java");
        assertTrue(probe.contains("public static Top mainDisplayTopActivity()"));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
