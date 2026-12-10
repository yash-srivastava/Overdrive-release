package com.overdrive.app.byd;

import android.os.IBinder;

import java.lang.reflect.Method;
import java.util.List;

/**
 * The front seats' cooling range as the car service reports it ({@code HVAC_SEAT_VENTILATION}).
 * Read through the car_service binder, which the shell daemon can use without the Car API.
 */
final class SeatVentilationRange {

    static final int HVAC_SEAT_VENTILATION = 0x15400513;
    static final int ROW_1_LEFT = 0x1;
    static final int ROW_1_RIGHT = 0x4;
    /** The service answered, but without a usable range for both front seats. */
    static final int NO_RANGE = -1;
    /** The service could not be asked; try again later. */
    static final int NOT_READ = -2;

    private SeatVentilationRange() {
    }

    /** Highest cooling level of the front seats (0 = off), NO_RANGE, or NOT_READ. */
    static int readFrontMax() {
        try {
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "car_service");
            if (binder == null) return NOT_READ;
            Object car = Class.forName("android.car.ICar$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            IBinder propertyBinder = (IBinder) car.getClass()
                    .getMethod("getCarService", String.class).invoke(car, "property");
            if (propertyBinder == null) return NOT_READ;
            Object property = Class.forName("android.car.hardware.property.ICarProperty$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, propertyBinder);
            Object list = property.getClass().getMethod("getPropertyConfigList", int[].class)
                    .invoke(property, (Object) new int[]{HVAC_SEAT_VENTILATION});
            if (list == null) return NO_RANGE;
            List<?> configs = (List<?>) list.getClass().getMethod("getConfigs").invoke(list);
            if (configs == null || configs.isEmpty()) return NO_RANGE;
            Object config = configs.get(0);
            Method max = config.getClass().getMethod("getMaxValue", int.class);
            int[] areas = (int[]) config.getClass().getMethod("getAreaIds").invoke(config);
            Integer left = null;
            Integer right = null;
            for (int area : areas) {
                Object value = max.invoke(config, area);
                if (!(value instanceof Integer)) continue;
                if (area == ROW_1_LEFT) left = (Integer) value;
                else if (area == ROW_1_RIGHT) right = (Integer) value;
            }
            return frontMax(left, right);
        } catch (Throwable t) {
            return NOT_READ;
        }
    }

    /** Both front seats must report the same range, so the driver's side does not matter. */
    static int frontMax(Integer left, Integer right) {
        if (left == null || right == null || !left.equals(right) || left < 1) return NO_RANGE;
        return left;
    }
}
