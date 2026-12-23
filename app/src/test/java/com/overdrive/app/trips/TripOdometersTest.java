package com.overdrive.app.trips;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

/** #2598: an odometer is taken as miles only when the trips around it prove it. */
public class TripOdometersTest {
    private static final long H = 3_600_000L;

    private static double[] at(long hours, double km) {
        return new double[] {hours * H, km};
    }

    // Trips ending at 1541.7 km (958 mi) and 1573.9 km (978 mi), given out of order.
    private final TripOdometers miles = new TripOdometers(Arrays.asList(
            at(20, 1541.7), at(21, 1573.9), at(10, 1500.0), at(11, 1541.7)));

    @Test
    public void aMilesReadingBecomesKm() {
        assertEquals(1542, miles.inKm(958, 15 * H));   // between two trips
        assertEquals(1574, miles.inKm(978, 30 * H));   // after the last one: the reporter's case
    }

    @Test
    public void aKmReadingIsNeverTouched() {
        assertEquals(1542, miles.inKm(1542, 15 * H));
        assertEquals(1574, miles.inKm(1574, 30 * H));
        // Running it again on a corrected reading changes nothing.
        assertEquals(1574, miles.inKm(miles.inKm(978, 30 * H), 30 * H));
    }

    @Test
    public void withoutProofItStaysAsItIs() {
        assertEquals(958, miles.inKm(958, 5 * H));     // no trip before the charge
        assertEquals(700, miles.inKm(700, 30 * H));    // 1127 km fits neither as km nor as miles
        assertEquals(-1, miles.inKm(-1, 30 * H));      // odometer unknown
        assertFalse(new TripOdometers(null).hasReadings());
        assertFalse(new TripOdometers(Collections.singletonList(new double[] {H, 0})).hasReadings());
        assertEquals(958, new TripOdometers(null).inKm(958, H));
    }

    @Test
    public void drivingThatNoTripRecordedIsAllowedForWithinReason() {
        assertEquals(1693, miles.inKm(1052, 30 * H));  // 119 km further than the last trip
        assertEquals(1200, miles.inKm(1200, 30 * H));  // 1931 km: 357 km further, not proof enough
    }

    @Test
    public void aCarWhoseTripsWereAlsoCountedInMilesKeepsItsReadings() {
        TripOdometers both = new TripOdometers(Arrays.asList(at(10, 940), at(11, 958)));
        assertEquals(958, both.inKm(958, 20 * H));
    }
}
