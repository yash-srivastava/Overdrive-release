package com.overdrive.app.byd.assist;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;

import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.assist.DiLink5AssistOffPlan.Motion;
import com.overdrive.app.byd.assist.DiLink5AssistOffStationaryReader.Reading;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class DiLink5AssistOffStationaryReaderTest {

    private static final int UNAVAILABLE = BydVehicleData.UNAVAILABLE;
    private static final int GEAR_P = DiLink5AssistOffPlan.GEAR_PARK;
    private static final int GEAR_R = 2;
    private static final int GEAR_N = 3;
    private static final int GEAR_D = 4;
    private static final int GEAR_M = 5;
    private static final int GEAR_S = 6;

    @Test
    public void sealion7AppProcessParkedUsesLiveAdapterParkAndZeroSpeed() {
        Reading r = DiLink5AssistOffStationaryReader.combine(
                Double.NaN, UNAVAILABLE, 0.0, GEAR_P);
        assertEquals(0.0, r.speedKmh, 0.001);
        assertEquals(GEAR_P, r.gearMode);
        assertEquals(Motion.STATIONARY, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
        assertEquals("stationary (0.0 km/h)",
                DiLink5AssistOffPlan.describeMotion(r.speedKmh, r.gearMode));
    }

    @Test
    public void liveAdapterParkWithoutSensorSpeedIsStillStationary() {
        Reading r = DiLink5AssistOffStationaryReader.combine(
                Double.NaN, UNAVAILABLE, Double.NaN, GEAR_P);
        assertTrue(Double.isNaN(r.speedKmh));
        assertEquals(GEAR_P, r.gearMode);
        assertEquals(Motion.STATIONARY, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
        assertEquals("stationary (gear P)",
                DiLink5AssistOffPlan.describeMotion(r.speedKmh, r.gearMode));
    }

    @Test
    public void unhydratedAdapterZeroSpeedAndZeroGearNeverAuthorizeWrite() {
        Reading r = DiLink5AssistOffStationaryReader.combine(
                Double.NaN, UNAVAILABLE, 0.0, 0);
        assertTrue(Double.isNaN(r.speedKmh));
        assertEquals(UNAVAILABLE, r.gearMode);
        assertEquals(Motion.NO_EVIDENCE, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
    }

    @Test
    public void adapterZeroSpeedInDriveReverseOrNeutralIsNotPromotedToStationary() {
        for (int gear : new int[] {GEAR_R, GEAR_N, GEAR_D}) {
            Reading r = DiLink5AssistOffStationaryReader.combine(
                    Double.NaN, UNAVAILABLE, 0.0, gear);
            assertTrue("gear " + gear, Double.isNaN(r.speedKmh));
            assertEquals(gear, r.gearMode);
            assertEquals(Motion.NO_EVIDENCE, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
        }
    }

    @Test
    public void liveNonParkGearVetoesStationarySnapshotSpeed() {
        // Stale 0.0 km/h snapshot with live D (live speed unavailable or 0.0) must veto -> NO_EVIDENCE.
        Reading snapZeroLiveDNoSpeed = DiLink5AssistOffStationaryReader.combine(
                0.0, GEAR_P, Double.NaN, GEAR_D);
        assertTrue(Double.isNaN(snapZeroLiveDNoSpeed.speedKmh));
        assertEquals(GEAR_D, snapZeroLiveDNoSpeed.gearMode);
        assertEquals(Motion.NO_EVIDENCE,
                DiLink5AssistOffPlan.motion(
                        snapZeroLiveDNoSpeed.speedKmh, snapZeroLiveDNoSpeed.gearMode));

        Reading snapZeroLiveDZeroSpeed = DiLink5AssistOffStationaryReader.combine(
                0.0, GEAR_P, 0.0, GEAR_D);
        assertTrue(Double.isNaN(snapZeroLiveDZeroSpeed.speedKmh));
        assertEquals(GEAR_D, snapZeroLiveDZeroSpeed.gearMode);
        assertEquals(Motion.NO_EVIDENCE,
                DiLink5AssistOffPlan.motion(
                        snapZeroLiveDZeroSpeed.speedKmh, snapZeroLiveDZeroSpeed.gearMode));

        // Same veto for R, N, M, S even at the upper <= 3.0 km/h snapshot boundary.
        for (int gear : new int[] {GEAR_R, GEAR_N, GEAR_M, GEAR_S}) {
            Reading r = DiLink5AssistOffStationaryReader.combine(
                    3.0, UNAVAILABLE, Double.NaN, gear);
            assertTrue("gear " + gear, Double.isNaN(r.speedKmh));
            assertEquals(gear, r.gearMode);
            assertEquals(Motion.NO_EVIDENCE, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
        }
    }

    @Test
    public void liveAdapterMovingSpeedAlwaysAbortsEvenWhenGearIsParkOrUnknown() {
        Reading movingWithPark = DiLink5AssistOffStationaryReader.combine(
                Double.NaN, UNAVAILABLE, 12.5, GEAR_P);
        assertEquals(12.5, movingWithPark.speedKmh, 0.001);
        assertEquals(Motion.MOVING,
                DiLink5AssistOffPlan.motion(movingWithPark.speedKmh, movingWithPark.gearMode));

        Reading movingWithUnknownGear = DiLink5AssistOffStationaryReader.combine(
                Double.NaN, UNAVAILABLE, 18.0, 0);
        assertEquals(18.0, movingWithUnknownGear.speedKmh, 0.001);
        assertEquals(Motion.MOVING,
                DiLink5AssistOffPlan.motion(
                        movingWithUnknownGear.speedKmh, movingWithUnknownGear.gearMode));
    }

    @Test
    public void liveAdapterMovingSpeedVetoesStaleStationarySnapshot() {
        Reading r = DiLink5AssistOffStationaryReader.combine(0.0, GEAR_P, 8.5, GEAR_D);
        assertEquals(8.5, r.speedKmh, 0.001);
        assertEquals(GEAR_D, r.gearMode);
        assertEquals(Motion.MOVING, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
    }

    @Test
    public void snapshotMovingSpeedIsNeverWeakenedByAdapterParkReading() {
        Reading r = DiLink5AssistOffStationaryReader.combine(15.0, GEAR_D, 0.0, GEAR_P);
        assertEquals(15.0, r.speedKmh, 0.001);
        assertEquals(Motion.MOVING, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
    }

    @Test
    public void liveShiftOutOfParkVetoesStaleSnapshotParkWhenSpeedUnknown() {
        for (int gear : new int[] {GEAR_R, GEAR_N, GEAR_D}) {
            Reading r = DiLink5AssistOffStationaryReader.combine(
                    Double.NaN, GEAR_P, Double.NaN, gear);
            assertTrue("gear " + gear, Double.isNaN(r.speedKmh));
            assertEquals(gear, r.gearMode);
            assertEquals(Motion.NO_EVIDENCE, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
        }
    }

    @Test
    public void stationarySnapshotWorksWhenAdapterIsUnavailable() {
        Reading r = DiLink5AssistOffStationaryReader.combine(
                0.0, GEAR_P, Double.NaN, UNAVAILABLE);
        assertEquals(0.0, r.speedKmh, 0.001);
        assertEquals(GEAR_P, r.gearMode);
        assertEquals(Motion.STATIONARY, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
    }

    @Test
    public void outOfBoundsAndSentinelAdapterReadingsAreRejected() {
        assertEquals(UNAVAILABLE, DiLink5AssistOffStationaryReader.parseGearResult(0));
        assertEquals(UNAVAILABLE, DiLink5AssistOffStationaryReader.parseGearResult(-1));
        assertEquals(UNAVAILABLE, DiLink5AssistOffStationaryReader.parseGearResult(7));
        assertEquals(UNAVAILABLE, DiLink5AssistOffStationaryReader.parseGearResult(65535));
        assertEquals(UNAVAILABLE, DiLink5AssistOffStationaryReader.parseGearResult(null));
        assertEquals(GEAR_P, DiLink5AssistOffStationaryReader.parseGearResult(1));

        assertTrue(Double.isNaN(DiLink5AssistOffStationaryReader.parseSpeedResult(-1.0f)));
        assertTrue(Double.isNaN(DiLink5AssistOffStationaryReader.parseSpeedResult(-10011.0f)));
        assertTrue(Double.isNaN(DiLink5AssistOffStationaryReader.parseSpeedResult(301.0f)));
        assertTrue(Double.isNaN(DiLink5AssistOffStationaryReader.parseSpeedResult(Float.NaN)));
        assertTrue(Double.isNaN(DiLink5AssistOffStationaryReader.parseSpeedResult(null)));
        assertEquals(0.0, DiLink5AssistOffStationaryReader.parseSpeedResult(0.0f), 0.001);
    }

    @Test
    public void resolveWithNoContextFailsClosedWhenUnknownAndPreservesKnownSnapshot() {
        Reading unknown = DiLink5AssistOffStationaryReader.resolve(null, Double.NaN, UNAVAILABLE);
        assertTrue(Double.isNaN(unknown.speedKmh));
        assertEquals(UNAVAILABLE, unknown.gearMode);
        assertEquals(Motion.NO_EVIDENCE,
                DiLink5AssistOffPlan.motion(unknown.speedKmh, unknown.gearMode));

        Reading moving = DiLink5AssistOffStationaryReader.resolve(null, 20.0, GEAR_D);
        assertEquals(20.0, moving.speedKmh, 0.001);
        assertEquals(Motion.MOVING, DiLink5AssistOffPlan.motion(moving.speedKmh, moving.gearMode));

        Reading parked = DiLink5AssistOffStationaryReader.resolve(null, Double.NaN, GEAR_P);
        assertTrue(Double.isNaN(parked.speedKmh));
        assertEquals(GEAR_P, parked.gearMode);
        assertEquals(Motion.STATIONARY,
                DiLink5AssistOffPlan.motion(parked.speedKmh, parked.gearMode));

        Reading stationarySpeed = DiLink5AssistOffStationaryReader.resolve(null, 0.0, GEAR_P);
        assertEquals(0.0, stationarySpeed.speedKmh, 0.001);
        assertEquals(GEAR_P, stationarySpeed.gearMode);
        assertEquals(Motion.STATIONARY,
                DiLink5AssistOffPlan.motion(stationarySpeed.speedKmh, stationarySpeed.gearMode));
    }

    @Test
    public void resolveWithNoAdapterFailsClosedWhenUnknownAndPreservesKnownSnapshot() {
        Context context = new ContextWrapper(null);

        // Public resolve() entrypoint with a non-null context and no BYD adapters present on JVM.
        Reading unknownPublic = DiLink5AssistOffStationaryReader.resolve(
                context, Double.NaN, UNAVAILABLE);
        assertTrue(Double.isNaN(unknownPublic.speedKmh));
        assertEquals(UNAVAILABLE, unknownPublic.gearMode);
        assertEquals(Motion.NO_EVIDENCE,
                DiLink5AssistOffPlan.motion(unknownPublic.speedKmh, unknownPublic.gearMode));

        Reading parkedPublic = DiLink5AssistOffStationaryReader.resolve(context, 0.0, GEAR_P);
        assertEquals(0.0, parkedPublic.speedKmh, 0.001);
        assertEquals(GEAR_P, parkedPublic.gearMode);
        assertEquals(Motion.STATIONARY,
                DiLink5AssistOffPlan.motion(parkedPublic.speedKmh, parkedPublic.gearMode));

        // Explicit null-adapter lookup seam: cold adapters fail closed and moving short-circuits.
        AtomicInteger lookupCalls = new AtomicInteger();
        DiLink5AssistOffStationaryReader.AdapterLookup noAdapter = (ctx, tsGetter, key) -> {
            lookupCalls.incrementAndGet();
            return null;
        };

        Reading moving = DiLink5AssistOffStationaryReader.resolve(
                context, 14.0, GEAR_D, noAdapter);
        assertEquals(0, lookupCalls.get());
        assertEquals(Motion.MOVING, DiLink5AssistOffPlan.motion(moving.speedKmh, moving.gearMode));

        Reading unknown = DiLink5AssistOffStationaryReader.resolve(
                context, Double.NaN, UNAVAILABLE, noAdapter);
        assertEquals(2, lookupCalls.get());
        assertTrue(Double.isNaN(unknown.speedKmh));
        assertEquals(UNAVAILABLE, unknown.gearMode);
        assertEquals(Motion.NO_EVIDENCE,
                DiLink5AssistOffPlan.motion(unknown.speedKmh, unknown.gearMode));

        // Live non-P adapter overrides a stale 0.0 km/h snapshot end-to-end through resolve().
        Reading vetoed = DiLink5AssistOffStationaryReader.resolve(
                context,
                0.0,
                GEAR_P,
                (ctx, tsGetter, key) -> "cabin".equals(key)
                        ? new AdapterWithDirectService(new DirectService(GEAR_D, false))
                        : null);
        assertTrue(Double.isNaN(vetoed.speedKmh));
        assertEquals(GEAR_D, vetoed.gearMode);
        assertEquals(Motion.NO_EVIDENCE,
                DiLink5AssistOffPlan.motion(vetoed.speedKmh, vetoed.gearMode));
    }

    static final class DirectService {
        private final int gear;
        private final boolean fail;

        DirectService(int gear, boolean fail) {
            this.gear = gear;
            this.fail = fail;
        }

        public int getGear() {
            if (fail) throw new RuntimeException("binder died");
            return gear;
        }
    }

    static final class AdapterWithDirectService {
        @SuppressWarnings("unused")
        private final DirectService mService;

        AdapterWithDirectService(DirectService service) {
            this.mService = service;
        }

        public int getGear() {
            return 1; // Wrapper fallback must NOT be used when mService threw.
        }
    }

    static final class WrapperOnlyAdapter {
        private final float speed;
        private final Runnable onCall;

        WrapperOnlyAdapter(float speed, Runnable onCall) {
            this.speed = speed;
            this.onCall = onCall;
        }

        public float getCurrentSpeed() {
            if (onCall != null) onCall.run();
            return speed;
        }
    }

    @Test
    public void directServiceCallTakesPrecedenceAndFailsClosedOnBinderException() {
        AdapterWithDirectService live = new AdapterWithDirectService(new DirectService(4, false));
        assertEquals(4, DiLink5AssistOffStationaryReader.invokeDirectOrVerifiedWrapper(
                live, "getGear", a -> true));

        AdapterWithDirectService dead = new AdapterWithDirectService(new DirectService(4, true));
        assertNull(DiLink5AssistOffStationaryReader.invokeDirectOrVerifiedWrapper(
                dead, "getGear", a -> true));
    }

    @Test
    public void wrapperFallbackRequiresAliveBinderBeforeAndAfterCall() {
        WrapperOnlyAdapter ok = new WrapperOnlyAdapter(0.0f, null);
        assertEquals(0.0f, (Float) DiLink5AssistOffStationaryReader.invokeDirectOrVerifiedWrapper(
                ok, "getCurrentSpeed", a -> true), 0.001f);

        assertNull(DiLink5AssistOffStationaryReader.invokeDirectOrVerifiedWrapper(
                ok, "getCurrentSpeed", a -> false));

        AtomicBoolean alive = new AtomicBoolean(true);
        WrapperOnlyAdapter diesDuringCall = new WrapperOnlyAdapter(0.0f, () -> alive.set(false));
        assertNull(DiLink5AssistOffStationaryReader.invokeDirectOrVerifiedWrapper(
                diesDuringCall, "getCurrentSpeed", a -> alive.get()));
    }
}
