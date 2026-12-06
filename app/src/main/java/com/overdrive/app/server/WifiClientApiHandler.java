package com.overdrive.app.server;

import com.overdrive.app.byd.RadioControl;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.monitor.BoundedShell;
import com.overdrive.app.monitor.NetworkMonitor;
import com.overdrive.app.network.ParkedWifiRejoin;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * The car's Wi-Fi client radio for the web dashboard (not the hotspot): GET /api/network/wifi
 * reports radio state, GET /api/network/wifi/auto-enable reports the persisted keep-alive intent,
 * and POST {enabled} switches it through {@link RadioControl}, which also keeps the Wi-Fi
 * keep-alive in step so an "off" isn't turned back on. GET /api/network/wifi/diagnostics reports,
 * read only, whether the radio is connected, the saved networks and which are in range, and the
 * parked rejoin's last check.
 */
final class WifiClientApiHandler {

    private static final long SHELL_DEADLINE_MS = 1500L;
    private static final long DIAGNOSTICS_DEADLINE_MS = 3000L;

    private WifiClientApiHandler() {}

    static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        if ("/api/network/wifi/auto-enable".equals(path)) {
            if (!"GET".equals(method)) {
                HttpResponse.sendJsonNoCors(out, 405,
                        "{\"success\":false,\"error\":\"Method not allowed\"}");
                return true;
            }
            HttpResponse.sendJsonNoCors(out, new JSONObject()
                    .put("success", true)
                    .put("autoEnable", UnifiedConfigManager.isWifiAutoEnableEnabled()).toString());
            return true;
        }
        if ("/api/network/wifi/diagnostics".equals(path)) {
            if (!"GET".equals(method)) {
                HttpResponse.sendJsonNoCors(out, 405,
                        "{\"success\":false,\"error\":\"Method not allowed\"}");
                return true;
            }
            HttpResponse.sendJsonNoCors(out, diagnostics().toString());
            return true;
        }
        if (!"/api/network/wifi".equals(path)) return false;
        if ("GET".equals(method)) {
            NetworkMonitor.getNetworkInfo(); // Refresh stale cache before reading the network type.
            boolean connected = "wifi".equals(NetworkMonitor.getNetworkType());
            Boolean enabled = connected ? Boolean.TRUE : readWifiOn();
            HttpResponse.sendJsonNoCors(out, new JSONObject()
                    .put("success", true)
                    .put("connected", connected)
                    .put("enabled", enabled == null ? JSONObject.NULL : enabled).toString());
            return true;
        }
        if ("POST".equals(method)) {
            Object requested = null;
            try {
                requested = new JSONObject(body == null ? "" : body).opt("enabled");
            } catch (Exception ignored) {}
            if (!(requested instanceof Boolean)) {
                HttpResponse.sendJsonNoCors(out, 400,
                        "{\"success\":false,\"error\":\"enabled must be true or false\"}");
                return true;
            }
            boolean ok = RadioControl.set(RadioControl.Radio.WIFI, (Boolean) requested);
            HttpResponse.sendJsonNoCors(out, ok ? 200 : 500, new JSONObject()
                    .put("success", ok)
                    .put("enabled", requested)
                    .put("autoEnable", UnifiedConfigManager.isWifiAutoEnableEnabled()).toString());
            return true;
        }
        HttpResponse.sendJsonNoCors(out, 405, "{\"success\":false,\"error\":\"Method not allowed\"}");
        return true;
    }

    /**
     * Read only Wi-Fi diagnostics: the client radio state from {@code cmd wifi status} (the lines
     * before WifiInfo, so no addresses), the saved networks, the strongest sighting of each saved
     * network in the last scan results, and the parked rejoin's last check. Changes nothing.
     */
    private static JSONObject diagnostics() throws Exception {
        String status = outputOf(BoundedShell.run(ParkedWifiRejoin.CMD_STATUS, DIAGNOSTICS_DEADLINE_MS));
        List<ParkedWifiRejoin.Saved> saved =
                ParkedWifiRejoin.parseSaved(outputOf(BoundedShell.run(ParkedWifiRejoin.CMD_SAVED, DIAGNOSTICS_DEADLINE_MS)));
        List<ParkedWifiRejoin.Seen> seen =
                ParkedWifiRejoin.parseScan(outputOf(BoundedShell.run(ParkedWifiRejoin.CMD_SCAN_RESULTS, DIAGNOSTICS_DEADLINE_MS)));

        JSONArray statusLines = new JSONArray();
        if (status != null) {
            for (String line : status.split("\r?\n")) {
                if (line.startsWith("WifiInfo:")) break;
                if (!line.trim().isEmpty()) statusLines.put(line.trim());
            }
        }
        JSONArray savedJson = new JSONArray();
        for (ParkedWifiRejoin.Saved network : saved) {
            savedJson.put(new JSONObject()
                    .put("networkId", network.networkId)
                    .put("ssid", network.ssid)
                    .put("security", network.security));
        }
        JSONArray inRange = new JSONArray();
        for (ParkedWifiRejoin.Seen ap : ParkedWifiRejoin.savedInRange(saved, seen)) {
            inRange.put(new JSONObject()
                    .put("ssid", ap.ssid)
                    .put("rssi", ap.rssi)
                    .put("frequency", ap.frequency)
                    .put("ageSeconds", ap.ageSeconds < 0 ? JSONObject.NULL : ap.ageSeconds));
        }
        double newest = -1;
        for (ParkedWifiRejoin.Seen ap : seen) {
            if (ap.ageSeconds >= 0 && (newest < 0 || ap.ageSeconds < newest)) newest = ap.ageSeconds;
        }
        return new JSONObject()
                .put("success", true)
                .put("readOnly", true)
                .put("state", ParkedWifiRejoin.parseState(status).name().toLowerCase(java.util.Locale.US))
                .put("status", statusLines)
                .put("savedNetworks", savedJson)
                .put("scanResults", seen.size())
                .put("newestScanAgeSeconds", newest < 0 ? JSONObject.NULL : newest)
                .put("savedInRange", inRange)
                .put("parkedRejoin", readRejoinRecord());
    }

    /** The parked rejoin's last check, written by the keep-alive daemon; null before the first. */
    private static Object readRejoinRecord() {
        try {
            File file = new File(ScratchRoot.path(ParkedWifiRejoin.RECORD_FILE));
            if (!file.isFile()) return JSONObject.NULL;
            return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return JSONObject.NULL;
        }
    }

    /** A shell command's output, or null when it failed. */
    private static String outputOf(BoundedShell.Result result) {
        return result != null && result.ok() ? result.output : null;
    }

    /** settings global wifi_on: 1/2 on, 0 off; null when it can't be read. */
    private static Boolean readWifiOn() {
        BoundedShell.Result result = BoundedShell.run("settings get global wifi_on", SHELL_DEADLINE_MS);
        if (result == null || !result.ok() || result.output == null) return null;
        String value = result.output.trim();
        if ("1".equals(value) || "2".equals(value)) return Boolean.TRUE;
        if ("0".equals(value)) return Boolean.FALSE;
        return null;
    }
}
