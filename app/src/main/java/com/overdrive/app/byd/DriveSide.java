package com.overdrive.app.byd;

import java.lang.reflect.Method;

/**
 * Which side the driver sits on, as the car itself says, for the seat climate controls (#1844).
 *
 * <p>The car numbers its seats driver (1) and passenger (2) whichever side the wheel is on, so a control laid out by
 * side needs the drive side. The app's own {@code vehicle.driveSide} can't decide it: it defaults to "rhd" (and owners
 * set it to fix door notifications), so it would move the driver's seat to the right on every left-hand-drive car
 * that never changed it. The car's answer:
 * <ul>
 *   <li>DiLink 5: {@value #STEERING_WHEEL_POSITION}, "1" right-hand drive, "0" left (a Thai Sealion 7 reads 1).</li>
 *   <li>DiLink 3: no such setting; BYD's own DiCar service decides it from the market. Its
 *       {@code CountryCodeUtils.getDriveSeat} reads {@value #COUNTRY_CODE} and seats the driver on the right (4) for
 *       {@link #RHD_COUNTRIES}, on the left (1) for any other code and for "-1"; its car settings'
 *       {@code RightRudderHelper.isRightDriver()} is that seat being 4 (decompiled from a DiLink 3 Seal's
 *       DiCarServer).</li>
 * </ul>
 */
public final class DriveSide {
    public static final String STEERING_WHEEL_POSITION = "persist.vendor.byd.cfg.huc.steering.wheel.position";
    public static final String COUNTRY_CODE = "sys.byd.countrycode";
    public static final String PERSIST_COUNTRY_CODE = "persist.sys.byd.countrycode";

    /** The calling codes DiCar's getDriveSeat answers 4 (the driver on the right) for, in its order. */
    static final int[] RHD_COUNTRIES = {
            27, 44, 60, 61, 62, 64, 65, 66, 81, 91, 92, 94, 230, 248, 254, 255, 256, 258, 260, 263, 264, 267,
            353, 356, 357, 592, 597, 673, 852, 853, 880, 960, 975, 977, 1246, 1268, 1345, 1758, 1868, 1876,
    };

    private static volatile Method get;

    private DriveSide() {}

    /** TRUE right-hand drive, FALSE left-hand drive, null when the car says neither. */
    public static Boolean carRightHandDrive() {
        return resolve(property(STEERING_WHEEL_POSITION), property(COUNTRY_CODE), property(PERSIST_COUNTRY_CODE));
    }

    /** The explicit DiLink 5 steering-wheel setting, or null when the vehicle does not expose it. */
    public static Boolean steeringWheelRight() {
        return resolve(property(STEERING_WHEEL_POSITION), null, null);
    }

    /** The car's answer, else {@code fallback} (each caller keeps what it showed before for a car that says nothing). */
    public static boolean rightHandDrive(boolean fallback) {
        Boolean car = carRightHandDrive();
        return car != null ? car.booleanValue() : fallback;
    }

    /**
     * The steering-wheel setting when it says 1 or 0; else the market code, from the live property then the persisted
     * one; else null. Pure, for the tests.
     */
    static Boolean resolve(String steeringWheelPosition, String countryCode, String persistCountryCode) {
        String wheel = steeringWheelPosition != null ? steeringWheelPosition.trim() : "";
        if ("1".equals(wheel)) return Boolean.TRUE;
        if ("0".equals(wheel)) return Boolean.FALSE;
        int code = countryCode(countryCode);
        if (code < 0) code = countryCode(persistCountryCode);
        if (code < 0) return null;
        return rhdCountry(code);
    }

    static boolean rhdCountry(int code) {
        for (int c : RHD_COUNTRIES) if (c == code) return true;
        return false;
    }

    /** A calling code, or -1 for none ("-1", empty, not a number). */
    private static int countryCode(String raw) {
        if (raw == null) return -1;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 6) return -1;
        try {
            int code = Integer.parseInt(s);
            return code > 0 ? code : -1;
        } catch (NumberFormatException notACode) {
            return -1;
        }
    }

    private static String property(String key) {
        try {
            Method m = get;
            if (m == null) {
                m = Class.forName("android.os.SystemProperties").getMethod("get", String.class, String.class);
                get = m;
            }
            Object value = m.invoke(null, key, "");
            return value instanceof String ? (String) value : null;
        } catch (Throwable unreadable) {
            return null;
        }
    }
}
