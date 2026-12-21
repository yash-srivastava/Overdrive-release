package com.overdrive.app.network;

import java.lang.reflect.Method;

/**
 * The hotspot's own network name and passphrase, read from Android's Wi-Fi service (#2524).
 *
 * <p>Some cars (DiLink 5) have no {@code persist.sys.ap.*} properties. The Wi-Fi service's
 * {@code getSoftApConfiguration()} (Android 11+) answers callers that hold NETWORK_SETTINGS or
 * OVERRIDE_WIFI_CONFIG, which stock Android grants the shell UID that the daemon runs as. The
 * service is reached through its binder, so no Context is needed.
 */
public final class SoftApCredentials {
    private SoftApCredentials() {}

    /** A read: the name and passphrase ("" when absent), or why it could not be read. */
    public static final class Result {
        public final String ssid;
        public final String passphrase;
        /** Null when the read worked; else a short reason without any credential in it. */
        public final String failure;

        Result(String ssid, String passphrase, String failure) {
            this.ssid = ssid == null ? "" : ssid;
            this.passphrase = passphrase == null ? "" : passphrase;
            this.failure = failure;
        }
    }

    /** Reads the current hotspot configuration from the Wi-Fi service. Never throws. */
    public static Result read() {
        if (android.os.Build.VERSION.SDK_INT < 30) return new Result("", "", "sdk " + android.os.Build.VERSION.SDK_INT);
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            Object binder = serviceManager.getMethod("getService", String.class).invoke(null, "wifi");
            if (binder == null) return new Result("", "", "no wifi service");
            Class<?> stub = Class.forName("android.net.wifi.IWifiManager$Stub");
            Object wifi = stub.getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
            Object config = wifi.getClass().getMethod("getSoftApConfiguration").invoke(wifi);
            if (config == null) return new Result("", "", "no hotspot configuration");
            return fromConfiguration(config);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            return new Result("", "", cause.getClass().getSimpleName() + ": " + cause.getMessage());
        } catch (Throwable t) {
            return new Result("", "", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * Name and passphrase of a {@code SoftApConfiguration}: {@code getSsid()}, else
     * {@code getWifiSsid()}, and {@code getPassphrase()} (null for an open network).
     */
    static Result fromConfiguration(Object config) {
        String ssid = clean(call(config, "getSsid"));
        if (ssid.isEmpty()) ssid = clean(call(config, "getWifiSsid"));
        String passphrase = clean(call(config, "getPassphrase"));
        return new Result(ssid, passphrase, null);
    }

    /**
     * {@code activeSsid} / {@code activePassword} of a daemon {@code GET /api/hotspot} answer, for
     * the app process, which cannot read Android's hotspot settings itself. Null when the answer
     * names neither.
     */
    public static Result fromHotspotStatus(String body) {
        if (body == null || body.isEmpty()) return null;
        try {
            org.json.JSONObject status = new org.json.JSONObject(body).optJSONObject("status");
            if (status == null) return null;
            String ssid = clean(status.optString("activeSsid", ""));
            String passphrase = clean(status.optString("activePassword", ""));
            if (ssid.isEmpty() && passphrase.isEmpty()) return null;
            return new Result(ssid, passphrase, null);
        } catch (Exception e) {
            return null;
        }
    }

    private static String call(Object target, String name) {
        try {
            Method m = target.getClass().getMethod(name);
            Object value = m.invoke(target);
            return value == null ? "" : value.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** Trimmed, without the quotes a WifiSsid prints; "" for nothing or the masked "*". */
    static String clean(String value) {
        if (value == null) return "";
        String v = value.trim();
        if ("*".equals(v) || "<unknown ssid>".equals(v)) return "";
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
        return v;
    }
}
