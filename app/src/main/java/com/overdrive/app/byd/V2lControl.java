package com.overdrive.app.byd;

import android.content.Context;

import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * V2L (vehicle to load) through the charging device: a cheap status read and a start or stop
 * write. Both must run where the charging device answers, which on DiLink 5 is the app process
 * (the API reaches it over the actuator bridge). Feature ids are looked up by name in the
 * runtime BYDAutoFeatureIds table, so the same code serves cars whose ids differ.
 */
public final class V2lControl {

    private static final DaemonLogger logger = DaemonLogger.getInstance("V2lControl");

    static final String CHARGING_DEVICE_CLASS =
            "android.hardware.bydauto.charging.BYDAutoChargingDevice";
    private static final String FEATURE_TABLE = "android.hardware.bydauto.BYDAutoFeatureIds";
    private static final String ADAPTER_GETTER = "getChargingAdapterManager";
    private static final String ADAPTER_KEY = "charging";

    private V2lControl() {}

    /**
     * State, adapter and time left: {@code state} (off, starting, running, stopping or unknown),
     * {@code adapterConnected} (null when unknown) and {@code remainingMinutes} on the car's own
     * timer. A few binder calls, reads only.
     */
    public static JSONObject status(Context context) {
        JSONObject json = new JSONObject();
        try {
            boolean diLink5 = DiLink5Platform.isSelected();
            Object device = chargingDevice(context);
            json.put("supported", device != null);
            if (device == null) return json.put("state", "unknown");
            Object adapter = diLink5 ? adapter(context, device) : null;
            boolean zeroTrusted = !diLink5
                    || BydDeviceHelper.isDiLink5AdapterReady(context, device, ADAPTER_GETTER);
            int gun = gunState(device, diLink5, zeroTrusted);
            int state = V2lControlPolicy.state(
                    readFeature(device, diLink5, V2lControlPolicy.VTOL_STATE),
                    intOrNull(BydDeviceHelper.callGetter(device, "getDischargeToggle")),
                    adapter != null
                            ? intOrNull(BydDeviceHelper.callGetter(adapter, "getDischargeToggle"))
                            : null,
                    zeroTrusted);
            Object time = BydDeviceHelper.callGetter(device, "getDischargeTime");
            Integer minutes = V2lControlPolicy.remainingMinutes(
                    time instanceof Number ? (Number) time : null,
                    readFeature(device, diLink5, V2lControlPolicy.REMAINING_HOUR),
                    readFeature(device, diLink5, V2lControlPolicy.REMAINING_MINUTE));
            json.put("state", V2lControlPolicy.stateName(state))
                    .put("adapterConnected", gun == V2lControlPolicy.UNKNOWN
                            ? JSONObject.NULL : gun == V2lControlPolicy.GUN_STATE_V2L)
                    .put("gunState", gun == V2lControlPolicy.UNKNOWN ? JSONObject.NULL : gun)
                    .put("remainingMinutes", minutes != null ? minutes : JSONObject.NULL);
        } catch (Throwable t) {
            logger.warn("V2L status read failed: " + t.getMessage());
            try {
                json.put("state", "unknown");
            } catch (JSONException ignored) {
            }
        }
        return json;
    }

    /**
     * Writes {@code CHARGING_VTOL_SET} 1 (start) or 2 (stop) as an event value. True only when
     * the car's software accepted the write; the state read shows whether V2L actually changed.
     */
    public static boolean write(Context context, boolean start) {
        Object device = chargingDevice(context);
        if (device == null) return false;
        int id = featureId(device, V2lControlPolicy.VTOL_SET);
        if (BydDeviceHelper.isForeignDiLink5FeatureId(id)
                || VehicleActuatorBridge.isDiLink5RequestExpired()) {
            logger.warn("V2L " + (start ? "start" : "stop") + " not sent (id " + id + ")");
            return false;
        }
        Integer raw = BydDeviceHelper.sendSetCommandIntegerResult(device, id,
                start ? V2lControlPolicy.START_VALUE : V2lControlPolicy.STOP_VALUE);
        logger.info("V2L " + (start ? "start" : "stop") + " id=" + id + " raw=" + raw);
        return raw != null && raw >= 0;
    }

    /** Legacy gun state (5 is the V2L adapter), or UNKNOWN. */
    static int gunState(Object device, boolean diLink5, boolean zeroTrusted) {
        return V2lControlPolicy.legacyGunState(
                intOrNull(BydDeviceHelper.callGetter(device, "getChargingGunState")),
                diLink5, zeroTrusted);
    }

    static Object chargingDevice(Context context) {
        if (context == null) return null;
        try {
            return BydDeviceHelper.getDevice(CHARGING_DEVICE_CLASS, context);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /** DiLink 5: a short wait for the charging adapter, so the read stays cheap. */
    private static Object adapter(Context context, Object device) {
        try {
            return BydDeviceHelper.awaitDiLink5CarAdapter(context, device, ADAPTER_GETTER,
                    ADAPTER_KEY, 2, 100L);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /** DiLink 5 answers an event read first; both fall back to the plain int read. */
    private static Integer readFeature(Object device, boolean diLink5, String name) {
        int id = featureId(device, name);
        int value = Integer.MIN_VALUE;
        if (diLink5) {
            value = BydDeviceHelper.getIntValue(BydDeviceHelper.callGetEventValue(device, id));
        }
        if (value == Integer.MIN_VALUE) {
            value = BydDeviceHelper.getIntValue(BydDeviceHelper.callGet(device, id, Integer.TYPE));
        }
        return value == Integer.MIN_VALUE ? null : value;
    }

    /** The id the runtime feature table gives the name (nested classes too), else the fallback. */
    static int featureId(Object device, String name) {
        try {
            Class<?> table = Class.forName(FEATURE_TABLE, false,
                    device != null ? device.getClass().getClassLoader()
                            : V2lControl.class.getClassLoader());
            Integer id = constant(table, name);
            for (Class<?> nested : table.getDeclaredClasses()) {
                if (id == null) id = constant(nested, name);
            }
            if (id != null) return id;
        } catch (Throwable ignored) {
        }
        return V2lControlPolicy.fallbackFeatureId(name);
    }

    private static Integer constant(Class<?> type, String name) {
        try {
            Field field = type.getDeclaredField(name);
            if (field.getType() != int.class || !Modifier.isStatic(field.getModifiers())) {
                return null;
            }
            field.setAccessible(true);
            return field.getInt(null);
        } catch (Throwable missing) {
            return null;
        }
    }

    private static Integer intOrNull(Object raw) {
        return raw instanceof Number ? ((Number) raw).intValue() : null;
    }
}
