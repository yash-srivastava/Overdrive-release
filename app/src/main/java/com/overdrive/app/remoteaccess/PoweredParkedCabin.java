package com.overdrive.app.remoteaccess;

import android.car.Car;
import android.car.VehicleAreaSeat;
import android.car.VehicleGear;
import android.car.VehiclePropertyIds;
import android.car.hardware.CarPropertyConfig;
import android.car.hardware.CarPropertyValue;
import android.car.hardware.property.CarPropertyManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.os.Process;
import android.os.SystemClock;
import android.util.ArraySet;
import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.DriveSide;
import com.overdrive.app.logging.DaemonLogger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

/** Ordinary app-UID reads. A missing grant, area, property or value yields no evidence. */
public final class PoweredParkedCabin {
    // Sealion 7 GEAR_STATUS: 1 P, 2 R, 3 N, 4 D, 5 M, 6 S.
    static final int OEM_GEAR = 0x21406406;
    private static final int INFO = VehiclePropertyIds.INFO_DRIVER_SEAT;
    private static final int GEAR = VehiclePropertyIds.GEAR_SELECTION;
    private static final int SEAT = VehiclePropertyIds.SEAT_OCCUPANCY;
    private final Map<Integer, CarPropertyConfig<?>> configs = new HashMap<>();
    private Car car;
    private CarPropertyManager manager;
    private final long baselineNs = SystemClock.elapsedRealtimeNanos();
    private String previousDiagnostic;
    private final PoweredParkedSdkDiagnostics sdk = new PoweredParkedSdkDiagnostics();

    public static boolean doorPermission(Context context) {
        if (!(context instanceof android.app.Application) || context.getApplicationInfo().uid != Process.myUid())
            return false;
        for (String access : new String[] {"COMMON", "GET", "SET"}) {
            if (context.getPackageManager().checkPermission("android.permission.BYDAUTO_DOOR_LOCK_" + access,
                            context.getPackageName()) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    static boolean knownOccupancy(int value) {
        // VehicleSeatOccupancyState: 0 UNKNOWN, 1 VACANT, 2 OCCUPIED.
        return value == 1 || value == 2;
    }

    static boolean knownNonParkGear(int gear) {
        switch (gear) {
            case VehicleGear.GEAR_REVERSE: case VehicleGear.GEAR_NEUTRAL: case VehicleGear.GEAR_DRIVE:
            case VehicleGear.GEAR_FIRST: case VehicleGear.GEAR_SECOND: case VehicleGear.GEAR_THIRD:
            case VehicleGear.GEAR_FOURTH: case VehicleGear.GEAR_FIFTH: case VehicleGear.GEAR_SIXTH:
            case VehicleGear.GEAR_SEVENTH: case VehicleGear.GEAR_EIGHTH: case VehicleGear.GEAR_NINTH:
                return true;
            default:
                return false;
        }
    }

    static String accessProblem(Context app) {
        try {
            PackageManager pm = app.getPackageManager();
            String seats = Car.PERMISSION_READ_CAR_SEATS;
            if (pm.checkPermission(seats, app.getPackageName()) != PackageManager.PERMISSION_GRANTED
                    && pm.checkPermission(Car.PERMISSION_CONTROL_CAR_SEATS, app.getPackageName()) != PackageManager.PERMISSION_GRANTED) {
                try {
                    PermissionInfo permission = pm.getPermissionInfo(seats, 0);
                    if ((permission.protectionLevel & PermissionInfo.PROTECTION_MASK_BASE) == PermissionInfo.PROTECTION_DANGEROUS)
                        return "seat_permission";
                } catch (PackageManager.NameNotFoundException olderPlatform) {
                    // Older systems may expose seat data under an OEM grant.
                }
            }
            return doorPermission(app) ? null : "door_permission";
        } catch (RuntimeException unavailable) { return "unavailable"; }
    }

    static boolean propertyAvailable(int expectedId, int expectedArea, int id, int area, int status,
                                     long nativeNanos, long nowNanos) {
        return id == expectedId && area == expectedArea && status == CarPropertyValue.STATUS_AVAILABLE
                && nativeNanos >= 0 && (nativeNanos > 0 || id == VehiclePropertyIds.INFO_DRIVER_SEAT)
                && nativeNanos <= nowNanos;
    }

    static int driverArea(boolean infoListed, Integer infoArea, Boolean wheelRight) {
        int wheel = wheelRight == null ? 0 : wheelRight ? VehicleAreaSeat.SEAT_ROW_1_RIGHT : VehicleAreaSeat.SEAT_ROW_1_LEFT;
        if (!infoListed) return wheel;
        if (infoArea == null || (infoArea != VehicleAreaSeat.SEAT_ROW_1_LEFT && infoArea != VehicleAreaSeat.SEAT_ROW_1_RIGHT))
            return 0;
        return wheel == 0 || infoArea == wheel ? infoArea : 0;
    }

    private void connect(Context context) {
        if (manager != null && car.isConnected()) return;
        close();
        car = Car.createCar(context);
        if (car == null) return;
        CarPropertyManager properties = (CarPropertyManager) car.getCarManager(Car.PROPERTY_SERVICE);
        if (properties == null) return;
        ArraySet<Integer> requested = new ArraySet<>();
        for (int id : new int[]{INFO, GEAR, OEM_GEAR, SEAT}) requested.add(id);
        for (CarPropertyConfig<?> config : properties.getPropertyList(requested))
            configs.put(config.getPropertyId(), config);
        manager = properties;
    }

    synchronized JSONObject read(Context context, String problem, boolean learning) {
        if (!(context instanceof android.app.Application) || context.getApplicationInfo().uid != Process.myUid())
            return null;
        long start = SystemClock.elapsedRealtime();
        try { connect(context); }
        catch (RuntimeException | LinkageError unavailable) { close(); }
        StringBuilder details = learning ? new StringBuilder() : null;
        CarPropertyValue<Integer> info = sample(INFO, 0, details);
        Boolean wheel = DriveSide.steeringWheelRight();
        int area = driverArea(configs.containsKey(INFO), info == null ? null : info.getValue(), wheel);
        CarPropertyValue<Integer> standardGear = sample(GEAR, 0, details);
        boolean oem = !configs.containsKey(GEAR);
        CarPropertyValue<Integer> oemGear = oem || learning ? sample(OEM_GEAR, 0, details) : null;
        CarPropertyValue<Integer> gear = oem ? oemGear : standardGear;
        CarPropertyValue<Integer> seat = area == 0 ? null : sample(SEAT, area, details);
        if (learning) {
            if (area == 0) {
                sample(SEAT, VehicleAreaSeat.SEAT_ROW_1_LEFT, details);
                sample(SEAT, VehicleAreaSeat.SEAT_ROW_1_RIGHT, details);
            }
            BydDataCollector collector = BydDataCollector.getInstance();
            details.append(" wheelRight=").append(wheel).append(" area=").append(area)
                    .append(" access=").append(problem == null ? "granted" : problem)
                    .append(" configuredDoorArea=").append(collector.configuredDriverDoorSeatArea())
                    .append(sdk.read(context))
                    .append(" doorsByArea=").append(Arrays.toString(collector.observedDiLink5DoorsByArea()));
            String diagnostic = details.toString();
            if (!diagnostic.equals(previousDiagnostic)) {
                previousDiagnostic = diagnostic;
                DaemonLogger.getInstance("PoweredParkedCabin").info("Learning +"
                        + (SystemClock.elapsedRealtimeNanos() - baselineNs) / 1_000_000L + "ms" + diagnostic);
            }
        }
        return evidence(problem, area, oem, gear == null ? null : gear.getValue(), gear == null ? 0 : gear.getTimestamp(),
                seat == null ? null : seat.getValue(), seat == null ? 0 : seat.getTimestamp(), start);
    }

    static JSONObject evidence(String problem, int area, boolean oem, Integer gear, long gearNs,
                               Integer seat, long seatNs, long start) {
        try {
            if (problem != null) return new JSONObject().put("unavailable", problem);
            if (gear == null || gearNs <= 0) return null;
            if (oem ? gear >= 2 && gear <= 6 : knownNonParkGear(gear))
                return new JSONObject().put("leftPark", true).put("readMs", start);
            if (gear != (oem ? 1 : VehicleGear.GEAR_PARK) || seat == null || !knownOccupancy(seat)
                    || (area != VehicleAreaSeat.SEAT_ROW_1_LEFT && area != VehicleAreaSeat.SEAT_ROW_1_RIGHT)
                    || seatNs <= 0) return null;
            return new JSONObject().put("area", area).put("occupied", seat == 2)
                    .put("seatNs", seatNs).put("parkNs", gearNs).put("readMs", start);
        } catch (org.json.JSONException invalid) { return null; }
    }

    private CarPropertyValue<Integer> sample(int id, int area, StringBuilder details) {
        CarPropertyConfig<?> config = configs.get(id);
        if (details != null) details.append(" 0x").append(Integer.toHexString(id)).append('[').append(area).append("]=");
        if (config == null) {
            if (details != null) details.append(manager == null ? "service_unavailable" : "not_listed");
            return null;
        }
        try {
            if (details != null) details.append("mode:").append(config.getChangeMode()).append(',');
            if (config.getPropertyType() != Integer.class || !Arrays.stream(config.getAreaIds()).anyMatch(a -> a == area)) {
                if (details != null) details.append("unsupported_type_or_area");
                return null;
            }
            CarPropertyValue<Integer> value = manager.getProperty(Integer.class, id, area);
            if (value == null) {
                if (details != null) details.append("no_value");
                return null;
            }
            if (details != null) details.append("status:").append(value.getStatus()).append(",raw:").append(value.getValue())
                    .append(",eventOffsetNs:").append(value.getTimestamp() == 0 ? "none" : value.getTimestamp() - baselineNs);
            if (id != INFO && config.getChangeMode() != CarPropertyConfig.VEHICLE_PROPERTY_CHANGE_MODE_ONCHANGE) return null;
            return value.getValue() != null && propertyAvailable(id, area, value.getPropertyId(), value.getAreaId(),
                    value.getStatus(), value.getTimestamp(), SystemClock.elapsedRealtimeNanos()) ? value : null;
        } catch (RuntimeException | LinkageError unavailable) {
            if (details != null) details.append(unavailable.getClass().getSimpleName());
            return null;
        }
    }

    synchronized void close() {
        manager = null;
        configs.clear();
        try { if (car != null) car.disconnect(); } catch (RuntimeException unavailable) { /* Already disconnected. */ }
        car = null;
    }
}
