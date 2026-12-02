package com.overdrive.app.byd.assist;

import android.content.Context;

import com.overdrive.app.byd.BydDeviceHelper;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.logging.DaemonLogger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Live app-process stationary-evidence reader for {@link DiLink5AssistOffApplier}.
 *
 * <p>On DiLink 5 (e.g. Sealion 7), {@code CarSvcTelemetry.currentDynamics()} cannot run
 * {@code dumpsys car_service} from the unprivileged app process ({@code u0_a*}), while
 * {@code BydDataCollector} skips legacy {@code collectSpeed()}/{@code collectGearbox()} on DiLink 5
 * and invalidates driving fields at ACC OFF. Without an app-process fallback, the collector
 * snapshot holds {@code speedKmh=NaN} and {@code gearMode=UNAVAILABLE} throughout the 90 s
 * readiness window and {@link DiLink5AssistOffApplier} skips every ignition cycle.
 *
 * <p>This helper resolves BYD's already-bound {@code CarAdapterService} sub-managers via
 * {@link BydDeviceHelper#acquireDiLink5CarAdapter} — {@code CarCabinAdapterManager.getGear()} and
 * {@code CarSensorAdapterManager.getCurrentSpeed()} — and combines them fail-closed with the
 * collector snapshot:
 * <ul>
 *   <li>A finite moving speed ({@code > STATIONARY_MAX_KMH}) from either source always wins.</li>
 *   <li>A known live gear other than {@code P} ({@code R/N/D/M/S}) vetoes any stationary snapshot
 *       or adapter speed ({@code <= STATIONARY_MAX_KMH}), returning {@code NaN} speed with that
 *       live gear so {@link DiLink5AssistOffPlan#motion} yields {@code NO_EVIDENCE}.</li>
 *   <li>An adapter speed at or below {@code STATIONARY_MAX_KMH} is only trusted as a known
 *       stationary speed when corroborated by a live {@code getGear() == P (1)}, so an unhydrated
 *       {@code CarPropertyService} default of {@code 0.0f} (or a firmware whose
 *       {@code getCurrentSpeed()} stays {@code 0} while driving in D) can never authorize a
 *       write.</li>
 *   <li>A known live gear ({@code 1..6}) overrides a stale or unknown snapshot gear, while
 *       {@code 0} / out-of-range / dead-binder reads stay {@link BydVehicleData#UNAVAILABLE}.</li>
 * </ul>
 */
public final class DiLink5AssistOffStationaryReader {

    static final double MAX_VALID_SPEED_KMH = 300.0;

    private static final String CABIN_TS_GETTER = "getCarCabinAdapterManager";
    private static final String CABIN_ADAPTER_KEY = "cabin";
    private static final String SENSOR_TS_GETTER = "getCarSensorAdapterManager";
    private static final String SENSOR_ADAPTER_KEY = "sensor";

    private static final DaemonLogger logger =
            DaemonLogger.getInstance("DiLink5AssistOff");

    private DiLink5AssistOffStationaryReader() {}

    /** Coherent (speed, gear) evidence pair fed directly into {@link DiLink5AssistOffPlan#motion}. */
    public static final class Reading {
        public final double speedKmh;
        public final int gearMode;

        public Reading(double speedKmh, int gearMode) {
            this.speedKmh = speedKmh;
            this.gearMode = gearMode;
        }
    }

    interface AdapterLookup {
        Object acquire(Context context, String tsAdapterGetter, String carAdapterKey);
    }

    /**
     * Resolves stationary evidence from the collector snapshot plus a live DiLink 5
     * {@code CarAdapterService} check. If the snapshot already proves the vehicle is moving,
     * returns immediately without making Binder calls.
     */
    public static Reading resolve(Context context, double snapshotSpeedKmh, int snapshotGearMode) {
        return resolve(
                context,
                snapshotSpeedKmh,
                snapshotGearMode,
                (ctx, tsGetter, key) -> BydDeviceHelper.acquireDiLink5CarAdapter(
                        ctx, null, tsGetter, key));
    }

    static Reading resolve(
            Context context,
            double snapshotSpeedKmh,
            int snapshotGearMode,
            AdapterLookup adapterLookup) {
        double snapSpeed = sanitizeSpeed(snapshotSpeedKmh);
        int snapGear = sanitizeGear(snapshotGearMode);
        if (Double.isFinite(snapSpeed) && snapSpeed > DiLink5AssistOffPlan.STATIONARY_MAX_KMH) {
            return new Reading(snapSpeed, snapGear);
        }
        if (context == null || adapterLookup == null) {
            return new Reading(snapSpeed, snapGear);
        }
        int adapterGear = readLiveAdapterGear(context, adapterLookup);
        double adapterSpeed = readLiveAdapterSpeedKmh(context, adapterLookup);
        return combine(snapSpeed, snapGear, adapterSpeed, adapterGear);
    }

    /**
     * Pure fail-closed combination of collector snapshot evidence and live adapter evidence.
     */
    public static Reading combine(
            double snapshotSpeedKmh,
            int snapshotGearMode,
            double adapterSpeedKmh,
            int adapterGearMode) {
        double snapSpeed = sanitizeSpeed(snapshotSpeedKmh);
        int snapGear = sanitizeGear(snapshotGearMode);
        double liveSpeed = sanitizeSpeed(adapterSpeedKmh);
        int liveGear = sanitizeGear(adapterGearMode);

        // Prefer a live known gear over a potentially stale snapshot gear so a shift out of P is
        // observed immediately at the pre-write gate.
        int resolvedGear = liveGear != BydVehicleData.UNAVAILABLE ? liveGear : snapGear;

        // 1. Moving speed from either source always wins (never weaken a MOVING verdict).
        boolean snapMoving = Double.isFinite(snapSpeed)
                && snapSpeed > DiLink5AssistOffPlan.STATIONARY_MAX_KMH;
        boolean liveMoving = Double.isFinite(liveSpeed)
                && liveSpeed > DiLink5AssistOffPlan.STATIONARY_MAX_KMH;
        if (snapMoving || liveMoving) {
            double movingSpeed;
            if (snapMoving && liveMoving) {
                movingSpeed = Math.max(snapSpeed, liveSpeed);
            } else {
                movingSpeed = liveMoving ? liveSpeed : snapSpeed;
            }
            return new Reading(movingSpeed, resolvedGear);
        }

        // 2. A known live gear other than P vetoes any stationary snapshot or adapter speed so a
        // stale 0.0 km/h snapshot (or 0.0f adapter speed in R/N/D/M/S) yields NO_EVIDENCE.
        if (liveGear != BydVehicleData.UNAVAILABLE
                && liveGear != DiLink5AssistOffPlan.GEAR_PARK) {
            return new Reading(Double.NaN, liveGear);
        }

        // 3. Keep a finite stationary collector snapshot speed when no live non-P gear vetoes it.
        if (Double.isFinite(snapSpeed)) {
            return new Reading(snapSpeed, resolvedGear);
        }

        // 4. Only promote an adapter stationary speed (<= STATIONARY_MAX_KMH) when corroborated by
        // live gear == P. An unhydrated 0.0f default (gear unknown) never authorizes a write on
        // its own.
        if (Double.isFinite(liveSpeed) && liveGear == DiLink5AssistOffPlan.GEAR_PARK) {
            return new Reading(liveSpeed, liveGear);
        }

        // 5. Otherwise speed remains unknown (NaN) and gear decides (P -> STATIONARY, else
        // NO_EVIDENCE).
        return new Reading(Double.NaN, resolvedGear);
    }

    static double sanitizeSpeed(double speedKmh) {
        return Double.isFinite(speedKmh) && speedKmh >= 0.0 && speedKmh <= MAX_VALID_SPEED_KMH
                ? speedKmh
                : Double.NaN;
    }

    static int sanitizeGear(int gearMode) {
        return DiLink5AssistOffPlan.isKnownGear(gearMode)
                ? gearMode
                : BydVehicleData.UNAVAILABLE;
    }

    static int parseGearResult(Object raw) {
        if (!(raw instanceof Number)) return BydVehicleData.UNAVAILABLE;
        return sanitizeGear(((Number) raw).intValue());
    }

    static double parseSpeedResult(Object raw) {
        if (!(raw instanceof Number)) return Double.NaN;
        return sanitizeSpeed(((Number) raw).doubleValue());
    }

    private static int readLiveAdapterGear(Context context, AdapterLookup adapterLookup) {
        try {
            Object adapter = adapterLookup.acquire(context, CABIN_TS_GETTER, CABIN_ADAPTER_KEY);
            if (adapter == null) return BydVehicleData.UNAVAILABLE;
            Object raw = invokeDirectOrVerifiedWrapper(adapter, "getGear");
            return parseGearResult(raw);
        } catch (Throwable failure) {
            logger.debug("DI5 assist-off live gear lookup failed: " + failure.getMessage());
            return BydVehicleData.UNAVAILABLE;
        }
    }

    private static double readLiveAdapterSpeedKmh(Context context, AdapterLookup adapterLookup) {
        try {
            Object adapter = adapterLookup.acquire(context, SENSOR_TS_GETTER, SENSOR_ADAPTER_KEY);
            if (adapter == null) return Double.NaN;
            Object raw = invokeDirectOrVerifiedWrapper(adapter, "getCurrentSpeed");
            return parseSpeedResult(raw);
        } catch (Throwable failure) {
            logger.debug("DI5 assist-off live speed lookup failed: " + failure.getMessage());
            return Double.NaN;
        }
    }

    /**
     * Calls {@code methodName()} on the adapter's underlying Binder proxy ({@code mService}) when
     * accessible so a Binder failure throws instead of letting the SDK wrapper return a default
     * zero. Falls back to the wrapper method only when the underlying Binder is alive both before
     * and after the call.
     */
    static Object invokeDirectOrVerifiedWrapper(Object adapter, String methodName) {
        return invokeDirectOrVerifiedWrapper(
                adapter, methodName, BydDeviceHelper::isDiLink5BinderServiceAlive);
    }

    interface AliveCheck {
        boolean isAlive(Object adapter);
    }

    static Object invokeDirectOrVerifiedWrapper(
            Object adapter, String methodName, AliveCheck aliveCheck) {
        if (adapter == null || methodName == null || aliveCheck == null) return null;
        try {
            Object service = readServiceField(adapter);
            if (service != null) {
                Method direct = findNoArgMethod(service.getClass(), methodName);
                if (direct != null) {
                    direct.setAccessible(true);
                    return direct.invoke(service);
                }
            }
            if (!aliveCheck.isAlive(adapter)) return null;
            Method wrapper = findNoArgMethod(adapter.getClass(), methodName);
            if (wrapper == null) return null;
            wrapper.setAccessible(true);
            Object result = wrapper.invoke(adapter);
            return aliveCheck.isAlive(adapter) ? result : null;
        } catch (Throwable failure) {
            logger.debug("DI5 assist-off live " + methodName + " read failed: "
                    + failure.getMessage());
            return null;
        }
    }

    private static Object readServiceField(Object adapter) {
        Class<?> type = adapter.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField("mService");
                field.setAccessible(true);
                return field.get(adapter);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static Method findNoArgMethod(Class<?> type, String name) {
        try {
            return type.getMethod(name);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }
}
