package com.overdrive.app.daemon;

import android.net.wifi.WifiManager;

/** Decides whether a parked keep-alive tick runs the Wi-Fi enable command. Pure, JVM-testable. */
final class WifiKeepAliveGate {
    /** The Wi-Fi state could not be read: the command runs, as before this gate. */
    static final int STATE_UNREADABLE = -1;
    /** Blind run on the first tick and then every 90 ticks (15 min at the 10 s tick). */
    static final long BLIND_EVERY_TICKS = 90;

    private WifiKeepAliveGate() {}

    static boolean isOnOrEnabling(int wifiState) {
        return wifiState == WifiManager.WIFI_STATE_ENABLED
                || wifiState == WifiManager.WIFI_STATE_ENABLING;
    }

    static boolean shouldRunEnable(int wifiState, long tick) {
        return tick % BLIND_EVERY_TICKS == 0 || !isOnOrEnabling(wifiState);
    }

    static String stateName(int wifiState) {
        switch (wifiState) {
            case WifiManager.WIFI_STATE_DISABLING: return "disabling";
            case WifiManager.WIFI_STATE_DISABLED: return "disabled";
            case WifiManager.WIFI_STATE_ENABLING: return "enabling";
            case WifiManager.WIFI_STATE_ENABLED: return "enabled";
            case WifiManager.WIFI_STATE_UNKNOWN: return "unknown";
            case STATE_UNREADABLE: return "unreadable";
            default: return String.valueOf(wifiState);
        }
    }
}
