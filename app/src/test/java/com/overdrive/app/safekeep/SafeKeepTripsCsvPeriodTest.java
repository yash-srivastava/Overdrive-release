package com.overdrive.app.safekeep;

import static org.junit.Assert.assertArrayEquals;

import org.junit.Test;

/** Period params for GET /api/safekeep/export/trips.csv (#2666). */
public class SafeKeepTripsCsvPeriodTest {

    @Test
    public void daysOnlyIsNotARange() {
        assertArrayEquals(new long[]{0, -1, -1, 7}, SafeKeepApi.tripsCsvPeriod("days=7"));
    }

    @Test
    public void missingOrBadDaysFallsBackToThirty() {
        assertArrayEquals(new long[]{0, -1, -1, 30}, SafeKeepApi.tripsCsvPeriod(""));
        assertArrayEquals(new long[]{0, -1, -1, 30}, SafeKeepApi.tripsCsvPeriod("days=abc"));
    }

    @Test
    public void customRangeWinsOverDays() {
        assertArrayEquals(new long[]{1, 1000, 2000, 7},
                SafeKeepApi.tripsCsvPeriod("days=7&from=1000&to=2000"));
    }

    @Test
    public void openEndedRangeKeepsTheMissingSideUnset() {
        assertArrayEquals(new long[]{1, 1000, -1, 30},
                SafeKeepApi.tripsCsvPeriod("from=1000"));
        assertArrayEquals(new long[]{1, -1, 2000, 30},
                SafeKeepApi.tripsCsvPeriod("to=2000"));
    }
}
