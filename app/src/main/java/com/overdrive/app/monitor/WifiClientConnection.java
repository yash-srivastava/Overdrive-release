package com.overdrive.app.monitor;

import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;

import com.overdrive.app.camera.dilink5.DiLink5Platform;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/** Select existing Wi-Fi profiles without rewriting their saved configuration. */
public final class WifiClientConnection {
    private WifiClientConnection() {}

    /** The recovery path on DiLink 5 relies on its existing Wi-Fi connection. */
    public static boolean supported() {
        return !DiLink5Platform.isSelected();
    }

    private static boolean selectable(WifiConfiguration config) {
        return config.networkId >= 0 && config.SSID != null && !config.SSID.isEmpty()
                && !config.isPasspoint();
    }

    private static boolean openOrLegacy(WifiConfiguration config) {
        return config.allowedKeyManagement == null || config.allowedKeyManagement.isEmpty()
                || config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE);
    }

    private static boolean ambiguous(WifiConfiguration config, List<?> entries) {
        if (!openOrLegacy(config)) return false;
        for (Object entry : entries) {
            if (!(entry instanceof WifiConfiguration)) continue;
            WifiConfiguration other = (WifiConfiguration) entry;
            if (selectable(other) && config.SSID.equals(other.SSID) && !openOrLegacy(other)) return true;
        }
        return false;
    }

    static boolean matchesScanSsid(String savedSsid, String scanSsid) {
        // Compare the literal quoted profile name, not a trimmed or case-folded display label.
        return scanSsid != null && !scanSsid.isEmpty()
                && ("\"" + scanSsid + "\"").equals(savedSsid);
    }

    private static boolean inRange(WifiConfiguration config, List<?> scans) {
        for (Object scan : scans) {
            if (scan instanceof ScanResult && matchesScanSsid(config.SSID, ((ScanResult) scan).SSID)) {
                return true;
            }
        }
        return false;
    }

    /** Return only profile identity, security and cached visibility, never saved credentials. */
    public static JSONArray savedNetworks() throws Exception {
        Object service = WifiConnectionInfoReader.wifiService();
        List<?> entries = WifiConnectionInfoReader.configuredNetworks(service);
        List<?> scans = WifiConnectionInfoReader.cachedScanResults(service);
        JSONArray networks = new JSONArray();
        for (Object entry : entries) {
            if (!(entry instanceof WifiConfiguration)) continue;
            WifiConfiguration config = (WifiConfiguration) entry;
            if (!selectable(config)) continue;
            networks.put(new JSONObject().put("id", config.networkId).put("ssid", config.SSID)
                    .put("openOrLegacy", openOrLegacy(config)).put("ambiguous", ambiguous(config, entries))
                    .put("inRange", inRange(config, scans)));
        }
        return networks;
    }

    /** Re-read the saved profile before selecting its ID; do not add or update any network. */
    public static boolean connect(int id, String ssid, boolean openOrLegacy, long deadlineNanos)
            throws Exception {
        if (!supported() || expired(deadlineNanos)) return false;
        Object service = WifiConnectionInfoReader.wifiService();
        List<?> entries = WifiConnectionInfoReader.configuredNetworks(service);
        for (Object entry : entries) {
            if (!(entry instanceof WifiConfiguration)) continue;
            WifiConfiguration config = (WifiConfiguration) entry;
            if (!selectable(config) || config.networkId != id || !ssid.equals(config.SSID)
                    || openOrLegacy != openOrLegacy(config) || ambiguous(config, entries)) continue;
            // A stale picker must not authorize a switch to a network absent from the scan cache.
            if (expired(deadlineNanos) || !inRange(config, WifiConnectionInfoReader.cachedScanResults(service))) {
                return false;
            }
            // A stalled read must not cause a late switch after the HTTP request timed out.
            if (!supported() || expired(deadlineNanos)) return false;
            return Boolean.TRUE.equals(Class.forName("android.net.wifi.IWifiManager")
                    .getMethod("enableNetwork", int.class, boolean.class, String.class)
                    .invoke(service, id, true, WifiConnectionInfoReader.SHELL_PACKAGE));
        }
        return false;
    }

    static boolean expired(long deadlineNanos) {
        return Thread.currentThread().isInterrupted() || System.nanoTime() - deadlineNanos >= 0;
    }
}
