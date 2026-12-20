package com.overdrive.app.keygrab;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.config.VehicleModelSelection;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

public class KeyGrabGateTest {

    @Test
    public void sealCountsAsConfirmedOnlyWhenPickedOrDetected() {
        assertTrue(SteeringKeys.isModelConfirmed("seal", VehicleModelSelection.SOURCE_USER, false));
        assertTrue(SteeringKeys.isModelConfirmed("seal", VehicleModelSelection.SOURCE_AUTO, false));
        // The historic default of older installs says nothing about the car.
        assertFalse(SteeringKeys.isModelConfirmed("seal", VehicleModelSelection.SOURCE_LEGACY, false));
        assertFalse(SteeringKeys.isModelConfirmed("seal", VehicleModelSelection.SOURCE_UNSET, false));
        assertFalse(SteeringKeys.isModelConfirmed("seal", VehicleModelSelection.SOURCE_USER, true));
        assertFalse(SteeringKeys.isModelConfirmed("atto3", VehicleModelSelection.SOURCE_USER, false));
    }

    @Test
    public void decisionThatNeverStartedIsGivenUpAndNeverRuns() {
        List<Runnable> queued = new ArrayList<>();
        Executor later = queued::add;   // a busy main thread
        AtomicInteger runs = new AtomicInteger();
        assertNull(KeyGrabBridge.runWithin(later, () -> { runs.incrementAndGet(); return true; }, 10, 10));
        // The main thread gets to it afterwards: the decision must not run (no late action).
        for (Runnable r : queued) r.run();
        assertEquals(0, runs.get());
    }

    @Test
    public void decisionThatRanReturnsItsAnswer() {
        assertEquals(Boolean.TRUE, KeyGrabBridge.runWithin(Runnable::run, () -> true, 10, 10));
        assertEquals(Boolean.FALSE, KeyGrabBridge.runWithin(Runnable::run, () -> false, 10, 10));
    }
}
