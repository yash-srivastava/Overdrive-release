package com.overdrive.app.byd.assist;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.assist.DiLink5AssistOffPlan.Motion;
import com.overdrive.app.byd.assist.DiLink5AssistOffStationaryReader.Reading;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;

public class DiLink5AssistOffStationaryReaderTest {

    private static final int UNAVAILABLE = BydVehicleData.UNAVAILABLE;
    private static final int GEAR_P = DiLink5AssistOffPlan.GEAR_PARK;
    private static final int GEAR_D = 4;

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
    public void adapterZeroSpeedInDriveIsNotPromotedToStationary() {
        Reading r = DiLink5AssistOffStationaryReader.combine(
                Double.NaN, UNAVAILABLE, 0.0, GEAR_D);
        assertTrue(Double.isNaN(r.speedKmh));
        assertEquals(GEAR_D, r.gearMode);
        assertEquals(Motion.NO_EVIDENCE, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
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
        Reading r = DiLink5AssistOffStationaryReader.combine(Double.NaN, GEAR_P, Double.NaN, GEAR_D);
        assertTrue(Double.isNaN(r.speedKmh));
        assertEquals(GEAR_D, r.gearMode);
        assertEquals(Motion.NO_EVIDENCE, DiLink5AssistOffPlan.motion(r.speedKmh, r.gearMode));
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
    public void resolveShortCircuitsWithoutContextWhenSnapshotProvesMovingOrMissingContext() {
        Reading moving = DiLink5AssistOffStationaryReader.resolve(null, 20.0, GEAR_D);
        assertEquals(20.0, moving.speedKmh, 0.001);
        assertEquals(Motion.MOVING, DiLink5AssistOffPlan.motion(moving.speedKmh, moving.gearMode));

        Reading parked = DiLink5AssistOffStationaryReader.resolve(null, Double.NaN, GEAR_P);
        assertTrue(Double.isNaN(parked.speedKmh));
        assertEquals(GEAR_P, parked.gearMode);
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
