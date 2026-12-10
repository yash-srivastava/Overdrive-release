package com.overdrive.app.remoteaccess;

import android.content.Context;
import android.content.pm.PackageManager;
import com.overdrive.app.byd.BydDeviceHelper;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;

/** Learning-only SDK reads. No candidate becomes cabin evidence. */
final class PoweredParkedSdkDiagnostics {
    private static final String SDK = "android.hardware.bydauto.";
    private final Getter driverBelt = new Getter("INSTRUMENT", "instrument.BYDAutoInstrumentDevice", "getSafetyBeltStatus");
    private final Getter passenger = new Getter("SAFETY_BELT", "safetybelt.BYDAutoSafetyBeltDevice", "getPassengerStatus");
    private final Getter oms = new Getter("ADAS", "adas.BYDAutoADASDevice", "get");

    String read(Context context) {
        return " driverBeltRaw=" + driverBelt.read(context)
                + " passengerSeatRaw=" + passenger.read(context) + " omsDriverRaw=" + oms.read(context);
    }

    private static final class Getter {
        final String permission, deviceName, methodName;
        Object device;
        Method method;
        int[] arguments;
        String unsupported;

        Getter(String permission, String deviceName, String methodName) {
            this.permission = "android.permission.BYDAUTO_" + permission + "_GET";
            this.deviceName = SDK + deviceName;
            this.methodName = methodName;
        }

        String read(Context context) {
            if (context.getPackageManager().checkPermission(permission, context.getPackageName())
                    != PackageManager.PERMISSION_GRANTED) return "permission_denied";
            if (unsupported != null) return unsupported;
            try {
                if (method == null) {
                    ClassLoader loader = context.getClassLoader();
                    Class<?> type = loader.loadClass(deviceName);
                    device = type.getMethod("getInstance", Context.class).invoke(null, context);
                    if (device == null) return "no_device";
                    if ("get".equals(methodName)) {
                        int feature = loader.loadClass(SDK + "BYDAutoFeatureIds$Adas")
                                .getField("OMS_DRIVER_DETECTION_RESULT").getInt(null);
                        Object list = type.getMethod("getFeatureList").invoke(device);
                        if (!(list instanceof int[])) return "no_feature_list";
                        if (Arrays.stream((int[]) list).noneMatch(id -> id == feature)) return "not_advertised";
                        int deviceType = BydDeviceHelper.deviceTypeOf(device);
                        if (deviceType == Integer.MIN_VALUE) return "no_device_type";
                        arguments = new int[] {deviceType, feature};
                        method = type.getMethod(methodName, int.class, int.class);
                    } else {
                        // Belt area 1 is the driver. Passenger occupancy area 1 is the front passenger.
                        arguments = new int[] {1};
                        method = type.getMethod(methodName, int.class);
                    }
                }
                Object result = arguments.length == 1 ? method.invoke(device, arguments[0])
                        : method.invoke(device, arguments[0], arguments[1]);
                return result instanceof Integer ? result.toString() : "no_value";
            } catch (ClassNotFoundException | NoSuchMethodException | NoSuchFieldException absent) {
                unsupported = absent.getClass().getSimpleName();
                return unsupported;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                method = null;
                Throwable cause = failure instanceof InvocationTargetException ? failure.getCause() : failure;
                return cause == null ? "unavailable" : cause.getClass().getSimpleName();
            }
        }
    }
}
