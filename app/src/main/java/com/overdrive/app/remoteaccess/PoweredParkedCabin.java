package com.overdrive.app.remoteaccess;

import android.car.Car;
import android.car.VehicleAreaSeat;
import android.car.VehicleGear;
import android.car.VehiclePropertyIds;
import android.car.hardware.CarPropertyValue;
import android.car.hardware.property.CarPropertyManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.os.Process;
import android.os.SystemClock;
import org.json.JSONObject;

/** Ordinary app-UID reads. A missing grant, area, property or value yields no evidence. */
public final class PoweredParkedCabin {
    private Car car;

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

    synchronized JSONObject read(Context context) {
        try {
            if (car == null || !car.isConnected()) {
                close();
                car = Car.createCar(context);
            }
            CarPropertyManager manager = (CarPropertyManager) car.getCarManager(Car.PROPERTY_SERVICE);
            long start = SystemClock.elapsedRealtime();
            int area = value(manager, VehiclePropertyIds.INFO_DRIVER_SEAT, 0).getValue();
            if (area != VehicleAreaSeat.SEAT_ROW_1_LEFT && area != VehicleAreaSeat.SEAT_ROW_1_RIGHT) return null;
            CarPropertyValue<Integer> gear = value(manager, VehiclePropertyIds.GEAR_SELECTION, 0);
            if (knownNonParkGear(gear.getValue())) return new JSONObject().put("leftPark", true).put("readMs", start);
            CarPropertyValue<Integer> seat = value(manager, VehiclePropertyIds.SEAT_OCCUPANCY, area);
            if (gear.getValue() != VehicleGear.GEAR_PARK || !knownOccupancy(seat.getValue())) return null;
            return new JSONObject().put("area", area).put("occupied", seat.getValue() == 2)
                    .put("seatNs", seat.getTimestamp()).put("parkNs", gear.getTimestamp()).put("readMs", start);
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    private static CarPropertyValue<Integer> value(CarPropertyManager manager, int id, int area) {
        CarPropertyValue<Integer> value = manager.getProperty(Integer.class, id, area);
        if (value == null || value.getValue() == null || !propertyAvailable(id, area, value.getPropertyId(),
                value.getAreaId(), value.getStatus(), value.getTimestamp(), SystemClock.elapsedRealtimeNanos()))
            throw new IllegalStateException("Vehicle property unavailable");
        return value;
    }

    synchronized void close() {
        try { if (car != null) car.disconnect(); } catch (RuntimeException unavailable) { /* Already disconnected. */ }
        car = null;
    }
}
