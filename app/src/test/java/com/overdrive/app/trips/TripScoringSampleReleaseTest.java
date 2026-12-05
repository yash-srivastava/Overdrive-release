package com.overdrive.app.trips;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** An ended trip's 5Hz scoring samples go to its scoring and are not kept through the night. */
public class TripScoringSampleReleaseTest {

    @Test
    public void takingTheSamplesLeavesTheRecorderEmpty() throws Exception {
        TripTelemetryRecorder recorder = new TripTelemetryRecorder(null);
        ArrayList<TelemetrySample> held = samples(recorder);
        for (int i = 0; i < 3; i++) {
            held.add(new TelemetrySample(1_000L * i, 40, 10, 0, false, 4, 13.0, 77.0, 900.0, 5.0, true));
        }
        List<TelemetrySample> copy = recorder.getSamplesForScoring();
        assertEquals(3, copy.size());
        assertEquals("a copy leaves the recorder's samples in place", 3, samples(recorder).size());

        List<TelemetrySample> taken = recorder.takeSamplesForScoring();
        assertSame(held, taken);
        assertEquals(3, taken.size());
        assertTrue(samples(recorder).isEmpty());
        assertTrue(recorder.getSamplesForScoring().isEmpty());
    }

    @SuppressWarnings("unchecked")
    private static ArrayList<TelemetrySample> samples(TripTelemetryRecorder recorder) throws Exception {
        Field f = TripTelemetryRecorder.class.getDeclaredField("allSamples");
        f.setAccessible(true);
        return (ArrayList<TelemetrySample>) f.get(recorder);
    }
}
