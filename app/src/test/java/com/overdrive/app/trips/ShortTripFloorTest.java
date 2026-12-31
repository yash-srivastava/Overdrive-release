package com.overdrive.app.trips;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.monitor.GearMonitor;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** A short move is a trip when the car's own sensors saw it; GPS alone keeps the 60 s / 0.2 km floors (#2898). */
public class ShortTripFloorTest {
    private Field instance;
    private Object previous;
    private TripDetector detector;
    private TripRecord ended;
    private String discarded;
    private boolean wheelSpeedSeen;
    private double recordedKm;

    @Before
    @SuppressWarnings("unchecked")
    public void useAStubCollector() throws Exception {
        instance = BydDataCollector.class.getDeclaredField("instance");
        instance.setAccessible(true);
        previous = instance.get(null);
        Constructor<BydDataCollector> constructor = BydDataCollector.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        BydDataCollector collector = constructor.newInstance();
        Field initialized = BydDataCollector.class.getDeclaredField("initialized");
        initialized.setAccessible(true);
        initialized.set(collector, true);
        Field snapshot = BydDataCollector.class.getDeclaredField("snapshot");
        snapshot.setAccessible(true);
        ((AtomicReference<BydVehicleData>) snapshot.get(collector))
                .set(new BydVehicleData.Builder().socPercent(60).remainKwh(36).build());
        instance.set(null, collector);

        detector = new TripDetector();
        detector.setListener(new TripDetector.TripListener() {
            @Override public void onTripStarted(TripRecord trip) {}
            @Override public void onTripEnded(TripRecord trip) { ended = trip; }
            @Override public void onTripDiscarded(TripRecord trip, String reason) { discarded = reason; }
            @Override public double getRecordedDistanceKm() { return recordedKm; }
            @Override public boolean sawVehicleSpeed() { return wheelSpeedSeen; }
        });
    }

    @After
    public void restoreTheCollector() throws Exception {
        detector.shutdown();
        instance.set(null, previous);
    }

    @Test
    public void withoutTheCarsSensorsTheFloorsStay() {
        assertFalse(TripDetector.isLongEnough(59_999, 5.0, false));
        assertFalse(TripDetector.isLongEnough(60_000, 0.19, false));
        assertTrue(TripDetector.isLongEnough(60_000, 0.2, false));
    }

    @Test
    public void aMoveTheCarSawCountsFromTenSecondsAndTwentyMetres() {
        assertTrue(TripDetector.isLongEnough(10_000, 0.02, true));
        assertFalse(TripDetector.isLongEnough(9_999, 1.0, true));
        assertFalse(TripDetector.isLongEnough(30_000, 0.019, true));
    }

    @Test
    public void aShortMoveTheWheelSpeedSawIsKept() {
        wheelSpeedSeen = true;
        drive(20_000, 0.05);
        assertNull(discarded);
        assertNotNull(ended);
        assertEquals(0.05, ended.distanceKm, 1e-9);
    }

    @Test
    public void theSameMoveOnGpsAloneIsDropped() {
        drive(20_000, 0.05);
        assertNull(ended);
        assertNotNull(discarded);
        assertTrue(discarded, discarded.startsWith("Duration ") && discarded.endsWith("< minimum 60s"));
    }

    @Test
    public void aJournalProvesAMoveOnlyWithTheCarsOwnSpeed() {
        assertTrue(TripDatabase.journalSawVehicleSpeed(Arrays.asList(
                row(0, TelemetrySample.SPEED_VEHICLE), row(3, TelemetrySample.SPEED_VEHICLE))));
        assertFalse(TripDatabase.journalSawVehicleSpeed(Arrays.asList(
                row(0, TelemetrySample.SPEED_VEHICLE), row(12, TelemetrySample.SPEED_GPS))));
    }

    /** A trip of {@code durationMs} the recorder measured at {@code km}, ended in P. */
    private void drive(long durationMs, double km) {
        recordedKm = km;
        detector.onGearChanged(GearMonitor.GEAR_D);
        detector.getActiveTrip().startTime -= durationMs;
        detector.onGearChanged(GearMonitor.GEAR_P);
        detector.finalizeActiveTrip();
    }

    private static TelemetrySample row(int speedKmh, int speedSource) {
        return new TelemetrySample(1_000L, speedKmh, 0, 0, false, 4, 0, 0, 0, 0, false,
                speedSource, false);
    }
}
