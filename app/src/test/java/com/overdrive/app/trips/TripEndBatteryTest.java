package com.overdrive.app.trips;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.monitor.GearMonitor;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** A trip ends with the battery as the car stopped in P, not as it reads after the park debounce. */
public class TripEndBatteryTest {
    private Field instance;
    private Object previous;
    private AtomicReference<BydVehicleData> snapshots;
    private TripDetector detector;
    private TripRecord ended;

    @Before
    @SuppressWarnings("unchecked")
    public void startATrip() throws Exception {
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
        snapshots = (AtomicReference<BydVehicleData>) snapshot.get(collector);
        instance.set(null, collector);

        detector = new TripDetector();
        // too short to be kept, so the finished record arrives here
        detector.setListener(new TripDetector.TripListener() {
            @Override public void onTripStarted(TripRecord trip) {}
            @Override public void onTripEnded(TripRecord trip) { ended = trip; }
            @Override public void onTripDiscarded(TripRecord trip, String reason) { ended = trip; }
        });
        battery(60, 36);
        detector.onGearChanged(GearMonitor.GEAR_D);
    }

    @After
    public void restoreTheCollector() throws Exception {
        detector.shutdown();
        instance.set(null, previous);
    }

    @Test
    public void chargingDuringTheParkDebounceIsNotPartOfTheTrip() {
        battery(50, 30);
        detector.onGearChanged(GearMonitor.GEAR_P);
        battery(55, 33);
        detector.finalizeActiveTrip();
        assertEnd(50, 30);
    }

    @Test
    public void drivingOnDropsTheReadingTakenInPark() {
        battery(50, 30);
        detector.onGearChanged(GearMonitor.GEAR_P);
        detector.onGearChanged(GearMonitor.GEAR_D);
        battery(40, 24);
        detector.finalizeActiveTrip();
        assertEnd(40, 24);
    }

    @Test
    public void noReadingInParkLeavesTheOneAtTheEnd() {
        battery(Double.NaN, Double.NaN);
        detector.onGearChanged(GearMonitor.GEAR_P);
        battery(50, 30);
        detector.finalizeActiveTrip();
        assertEnd(50, 30);
    }

    private void battery(double soc, double kwh) {
        snapshots.set(new BydVehicleData.Builder().socPercent(soc).remainKwh(kwh).build());
    }

    private void assertEnd(double soc, double kwh) {
        assertEquals(soc, ended.socEnd, 0.001);
        assertEquals(kwh, ended.kwhEnd, 0.001);
    }
}
