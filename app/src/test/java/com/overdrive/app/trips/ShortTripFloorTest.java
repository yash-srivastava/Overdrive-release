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
    private double vehicleKm;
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
            @Override public double getVehicleDistanceKm() { return vehicleKm; }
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
        vehicleKm = 0.05;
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
    public void gpsJitterAndOneSlowTickDoNotMakeAMove() {
        // GPS jitter alone adds no car speed; a single 3 km/h tick is under 20 m.
        double km = TripTelemetryRecorder.addVehicleKm(0, 3, 1_000);
        assertTrue(km > 0 && km < 0.02);
        assertFalse(TripDetector.isLongEnough(10_000, 0.05,
                km >= TripDetector.MIN_SENSED_TRIP_DISTANCE_KM));
        assertTrue(TripTelemetryRecorder.addVehicleKm(km, 0, 5_000) == km);
    }

    @Test
    public void aWholeKilometreOdometerPairIsNotTrusted() {
        assertFalse(TripDetector.odometerPairTrusted(100.0, 1.0, 101.0, 1.0));
        assertFalse(TripDetector.odometerPairTrusted(100.0, 1.0, 100.5, 0.1));
        assertTrue(TripDetector.odometerPairTrusted(100.0, 0.1, 100.05, 0.1));
    }

    @Test
    public void aJitterJournalIsNotRecoveredButCarSpeedCounts() {
        java.util.List<TelemetrySample> jitter = Arrays.asList(
                rowAt(0, 20, TelemetrySample.SPEED_GPS),
                rowAt(1000, 25, TelemetrySample.SPEED_GPS),
                rowAt(2000, 3, TelemetrySample.SPEED_VEHICLE));
        assertTrue(TripDatabase.journalVehicleKm(jitter) < 0.02);
        assertFalse(TripDatabase.recoveredTripLongEnough(20_000, 0.05, jitter));

        java.util.List<TelemetrySample> moving = Arrays.asList(
                rowAt(0, 20, TelemetrySample.SPEED_VEHICLE),
                rowAt(1000, 20, TelemetrySample.SPEED_VEHICLE),
                rowAt(2000, 20, TelemetrySample.SPEED_VEHICLE),
                rowAt(3000, 20, TelemetrySample.SPEED_VEHICLE),
                rowAt(4000, 20, TelemetrySample.SPEED_VEHICLE));
        assertTrue(TripDatabase.recoveredTripLongEnough(20_000, 0.05, moving));
    }

    /** A trip of {@code durationMs} the recorder measured at {@code km}, ended in P. */
    private void drive(long durationMs, double km) {
        recordedKm = km;
        detector.onGearChanged(GearMonitor.GEAR_D);
        detector.getActiveTrip().startTime -= durationMs;
        detector.onGearChanged(GearMonitor.GEAR_P);
        detector.finalizeActiveTrip();
    }

    private static TelemetrySample rowAt(long tsMs, int speedKmh, int speedSource) {
        return new TelemetrySample(tsMs, speedKmh, 0, 0, false, 4, 0, 0, 0, 0, false,
                speedSource, false);
    }
}
