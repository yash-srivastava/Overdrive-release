package com.overdrive.app.byd;

import com.overdrive.app.logging.DaemonLogger;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * TEST BUILD ONLY (#2212): a read-only look at BYD's official head-unit seatbelt reminder setting.
 * It lists the setting device's methods with "belt" in their name and reads the reminder's current
 * value through the getter and feature id 171154. It never calls a setter. One log line when the
 * daemon starts reading settings, and one more the first time it reads them with the car on.
 */
final class SeatbeltReminderCheck {
    private static final DaemonLogger logger = DaemonLogger.getInstance("SeatbeltReminderCheck");
    /** BYD's feature id for reading the head-unit seatbelt reminder (SET_MMS_BELT). */
    private static final int FEATURE_READ = 171154;

    private static volatile boolean loggedAtStart;
    private static volatile boolean loggedWithAccOn;

    private SeatbeltReminderCheck() {}

    static void maybeLog(Object settingDevice, boolean accOn) {
        if (settingDevice == null) return;
        if (accOn) {
            if (loggedWithAccOn) return;
            loggedWithAccOn = true;
            loggedAtStart = true;
        } else {
            if (loggedAtStart) return;
            loggedAtStart = true;
        }
        try {
            logger.info("Seatbelt reminder check (#2212, read-only, acc=" + (accOn ? "on" : "off") + "): "
                    + describe(settingDevice));
        } catch (Throwable t) {
            logger.warn("Seatbelt reminder check (#2212) failed: " + t.getClass().getSimpleName());
        }
    }

    private static String describe(Object device) {
        List<String> methods = new ArrayList<>();
        Method getter = null;
        for (Method m : device.getClass().getMethods()) {
            String name = m.getName();
            if (!name.toLowerCase(java.util.Locale.ROOT).contains("belt")) continue;
            StringBuilder sig = new StringBuilder(name).append('(');
            Class<?>[] params = m.getParameterTypes();
            for (int i = 0; i < params.length; i++) {
                if (i > 0) sig.append(',');
                sig.append(params[i].getSimpleName());
            }
            methods.add(sig.append(')').toString());
            // Only a no-argument getter is called; a setter is never invoked.
            if (getter == null && params.length == 0 && name.startsWith("get")) getter = m;
        }
        StringBuilder out = new StringBuilder("methods=").append(methods);
        if (getter != null) {
            out.append(", ").append(getter.getName()).append("()=");
            try {
                out.append(getter.invoke(device));
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                out.append("threw ").append(cause.getClass().getSimpleName());
            } catch (Throwable t) {
                out.append("threw ").append(t.getClass().getSimpleName());
            }
        }
        Object feature = BydDeviceHelper.callGet(device, FEATURE_READ, Integer.class);
        out.append(", get(").append(FEATURE_READ).append(")=");
        out.append(feature == null ? "no answer" : String.valueOf(BydDeviceHelper.getIntValue(feature)));
        return out.toString();
    }
}
