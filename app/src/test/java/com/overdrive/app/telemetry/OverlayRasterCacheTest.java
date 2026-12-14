package com.overdrive.app.telemetry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.junit.Test;

public class OverlayRasterCacheTest {
    private static final TelemetryFields LEGACY = TelemetryFields.legacyDefault();
    private static final TelemetrySnapshot STEADY = snapshot(false, true, true, true, 9_000L, 9_000L);

    @Test
    public void reuseRequiresThePublishedSnapshotSelectionAppearanceSecondAndGeneration() {
        OverlayRasterCache cache = new OverlayRasterCache();
        int state = appearance(STEADY, LEGACY, false, false);
        assertFalse(cache.matches(STEADY, LEGACY, state, 10, 0));
        cache.remember(STEADY, LEGACY, state, 10, 0);
        assertTrue(cache.matches(STEADY, TelemetryFields.legacyDefault(), state, 10, 0));
        assertFalse(cache.matches(snapshot(false, true, true, true, 9_000L, 9_000L), LEGACY, state, 10, 0));
        assertFalse(cache.matches(STEADY, TelemetryFields.none(), state, 10, 0));
        assertFalse(cache.matches(STEADY, LEGACY, state, 11, 0));
        assertFalse(cache.matches(STEADY, LEGACY, state, 9, 0));
        assertFalse(cache.matches(STEADY, LEGACY, state, 10, 1));

        assertFalse(cache.matches(STEADY, LEGACY,
                OverlayRasterCache.appearance(STEADY, LEGACY, true, false, false, false, true), 10, 0));
        assertFalse(cache.matches(STEADY, LEGACY,
                OverlayRasterCache.appearance(STEADY, LEGACY, false, false, false, false, false), 10, 0));
        assertFalse(cache.matches(STEADY, LEGACY,
                OverlayRasterCache.appearance(STEADY, LEGACY, true, false, false, true, false), 10, 0));
        assertFalse(cache.matches(STEADY, LEGACY, appearance(STEADY, LEGACY, false, true), 10, 0));

        cache.clear();
        assertFalse(cache.matches(STEADY, LEGACY, state, 10, 0));
    }

    @Test
    public void blinkOnlyInvalidatesWhenTheSelectedAndVisibleIndicatorsBlink() {
        assertEquals(appearance(STEADY, LEGACY, false, false), appearance(STEADY, LEGACY, true, false));

        TelemetrySnapshot turn = snapshot(true, true, true, true, 9_000L, 9_000L);
        assertNotEquals(appearance(turn, LEGACY, false, false), appearance(turn, LEGACY, true, false));
        assertEquals(appearance(turn, TelemetryFields.none(), false, false),
                appearance(turn, TelemetryFields.none(), true, false));

        TelemetrySnapshot unbuckled = snapshot(false, false, true, true, 9_000L, 9_000L);
        assertNotEquals(appearance(unbuckled, LEGACY, false, false), appearance(unbuckled, LEGACY, true, false));
        assertEquals(appearance(unbuckled, LEGACY, false, true), appearance(unbuckled, LEGACY, true, true));

        TelemetrySnapshot unknown = snapshot(false, false, false, true, 9_000L, 9_000L);
        assertEquals(appearance(unknown, LEGACY, false, false), appearance(unknown, LEGACY, true, false));
    }

    @Test
    public void passengerBlinkIsIndependentAndMissingSeatArraysDoNotBlink() {
        TelemetryFields passengerOnly = fields("seatbeltPassenger");
        TelemetrySnapshot passenger = belts(new boolean[]{true, false}, new boolean[]{true, true});
        assertNotEquals(appearance(passenger, passengerOnly, false, false),
                appearance(passenger, passengerOnly, true, false));
        TelemetryFields driverOnly = fields("seatbeltDriver");
        assertEquals(appearance(passenger, driverOnly, false, false), appearance(passenger, driverOnly, true, false));
        TelemetrySnapshot[] absent = {belts(null, null), belts(new boolean[0], new boolean[0]),
                belts(new boolean[]{false}, new boolean[]{true}),
                belts(new boolean[]{true, false}, new boolean[]{true})};
        for (TelemetrySnapshot snap : absent) {
            assertEquals(appearance(snap, passengerOnly, false, false),
                    appearance(snap, passengerOnly, true, false));
        }
    }

    @Test
    public void diLink5ReuseStopsAtTheHeartbeatBoundaryEvenWithFreshReadings() {
        TelemetrySnapshot allFresh = di5Readings(true, 10_000, true, 10_000, 10_000, 10_000);
        assertTrue(OverlayBitmapRenderer.hasFreshDiLink5Inputs(allFresh, LEGACY, 13_000L));
        assertFalse(OverlayBitmapRenderer.hasFreshDiLink5Inputs(allFresh, LEGACY, 13_001L));
    }

    @Test
    public void diLink5SpeedAndGearIndependentlyRequireValidAndFreshReadings() {
        long fresh = 10_000L, stale = 5_999L;
        assertFalse(OverlayBitmapRenderer.hasFreshDiLink5Inputs(
                di5Readings(false, fresh, true, fresh, fresh, fresh), LEGACY, fresh));
        assertFalse(OverlayBitmapRenderer.hasFreshDiLink5Inputs(
                di5Readings(true, stale, true, fresh, fresh, fresh), LEGACY, fresh));
        assertFalse(OverlayBitmapRenderer.hasFreshDiLink5Inputs(
                di5Readings(true, fresh, false, fresh, fresh, fresh), LEGACY, fresh));
        assertFalse(OverlayBitmapRenderer.hasFreshDiLink5Inputs(
                di5Readings(true, fresh, true, stale, fresh, fresh), LEGACY, fresh));
    }

    @Test
    public void diLink5PedalAgesOnlyMatterForEachSelectedPedal() {
        long fresh = 10_000L, stale = 5_999L;
        TelemetrySnapshot oldAccel = di5Readings(true, fresh, true, fresh, stale, fresh);
        TelemetrySnapshot oldBrake = di5Readings(true, fresh, true, fresh, fresh, stale);
        TelemetryFields accel = fields("accelPedal");
        TelemetryFields brake = fields("brakePedal");
        assertFalse(OverlayBitmapRenderer.hasFreshDiLink5Inputs(oldAccel, accel, fresh));
        assertFalse(OverlayBitmapRenderer.hasFreshDiLink5Inputs(oldBrake, brake, fresh));
        assertTrue(OverlayBitmapRenderer.hasFreshDiLink5Inputs(oldAccel, brake, fresh));
        assertTrue(OverlayBitmapRenderer.hasFreshDiLink5Inputs(oldBrake, accel, fresh));
    }

    private static int appearance(TelemetrySnapshot snap, TelemetryFields fields, boolean blink, boolean parked) {
        return OverlayRasterCache.appearance(snap, fields, true, blink, parked, false, false);
    }

    private static TelemetrySnapshot snapshot(boolean turn, boolean buckled, boolean beltKnown,
                                              boolean speedValid, long snapshotAt, long readingAt) {
        return new TelemetrySnapshot(33, 0, 0, false, 4, turn, false,
                new boolean[]{buckled, true}, 0, snapshotAt, speedValid, readingAt,
                true, readingAt, true, readingAt, true, readingAt, true, readingAt,
                new boolean[]{beltKnown, true});
    }

    private static TelemetrySnapshot belts(boolean[] buckled, boolean[] known) {
        return new TelemetrySnapshot(33, 0, 0, false, 4, false, false, buckled, 0, 10_000L,
                true, 10_000L, true, 10_000L, true, 10_000L, true, 10_000L, true, 10_000L, known);
    }

    private static TelemetrySnapshot di5Readings(boolean speedValid, long speedAt, boolean gearValid, long gearAt,
                                                 long accelAt, long brakeAt) {
        return new TelemetrySnapshot(33, 22, 16, false, 4, false, false, null, 0, 10_000L,
                speedValid, speedAt, true, accelAt, true, brakeAt, true, 10_000L, gearValid, gearAt);
    }

    private static TelemetryFields fields(String field) {
        return TelemetryFields.fromJsonArray(new JSONArray().put(field));
    }
}
