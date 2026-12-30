package com.overdrive.app.server;

import com.overdrive.app.byd.RadioControl;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.monitor.BoundedShell;
import com.overdrive.app.monitor.NetworkMonitor;
import com.overdrive.app.monitor.WifiClientConnection;
import com.overdrive.app.monitor.WifiStateProbe;
import com.overdrive.app.network.ParkedWifiRejoin;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The car's Wi-Fi client radio for the web dashboard (not the hotspot): GET /api/network/wifi
 * reports radio state, GET /api/network/wifi/auto-enable reports the persisted keep-alive intent,
 * and POST {enabled} switches it through {@link RadioControl}, which also keeps the Wi-Fi
 * keep-alive in step so an "off" isn't turned back on. GET /api/network/wifi/diagnostics reports,
 * read only, whether the radio is connected, the saved networks and which are in range, and the
 * parked rejoin's last check.
 */
final class WifiClientApiHandler {

    private static final long DIAGNOSTICS_DEADLINE_MS = 3000L;

    private static final AtomicBoolean MANUAL_BUSY = new AtomicBoolean();
    // Binder transactions cannot reliably be interrupted. Allow one replacement worker, but never
    // accumulate an unbounded number of blocked threads or queue stale network switches.
    private static final ThreadPoolExecutor MANUAL_WORKERS = new ThreadPoolExecutor(
            0, 2, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), work -> {
                Thread worker = new Thread(work, "WifiClient-manual");
                worker.setDaemon(true);
                return worker;
            });

    private WifiClientApiHandler() {}

    static boolean isManualPath(String path) {
        return "/api/network/wifi/saved".equals(path) || "/api/network/wifi/connect".equals(path);
    }

    private static boolean manual(String method, String path, String body, OutputStream out)
            throws Exception {
        if (!"POST".equals(method)) {
            HttpResponse.sendJsonNoCors(out, 405, "{\"success\":false,\"error\":\"Method not allowed\"}");
            return true;
        }
        if (!WifiClientConnection.supported()) {
            HttpResponse.sendJsonNoCors(out, 403, "{\"success\":false,\"error\":\"Unavailable on DiLink 5\"}");
            return true;
        }
        final boolean list = "/api/network/wifi/saved".equals(path);
        final JSONObject request;
        try {
            request = list ? new JSONObject() : new JSONObject(body == null ? "" : body);
        } catch (Exception invalid) {
            HttpResponse.sendJsonNoCors(out, 400, "{\"success\":false,\"error\":\"Invalid request\"}");
            return true;
        }
        Object id = request.opt("id");
        Object ssid = request.opt("ssid");
        Object open = request.opt("openOrLegacy");
        if (!list && (!(id instanceof Integer) || (Integer) id < 0
                || !(ssid instanceof String) || ((String) ssid).isEmpty() || !(open instanceof Boolean))) {
            HttpResponse.sendJsonNoCors(out, 400, "{\"success\":false,\"error\":\"Invalid saved network\"}");
            return true;
        }
        // The gate reads the authenticated caller from this HTTP request's thread.
        if (!list && !StepUpGate.requireWhenEnabled("wifi", "Join a saved Wi-Fi network", out)) return true;
        if (!MANUAL_BUSY.compareAndSet(false, true)) {
            HttpResponse.sendJsonNoCors(out, 409, "{\"success\":false,\"error\":\"Wi-Fi operation busy\"}");
            return true;
        }
        Future<JSONObject> task = null;
        JSONObject response;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        try {
            task = MANUAL_WORKERS.submit(() -> {
                if (!Boolean.TRUE.equals(WifiStateProbe.readWifiOn()) || Thread.currentThread().isInterrupted()) {
                    return new JSONObject().put("success", false);
                }
                if (list) return new JSONObject().put("success", true)
                        .put("networks", WifiClientConnection.savedNetworks());
                return new JSONObject().put("success", WifiClientConnection.connect(
                        (Integer) id, (String) ssid, (Boolean) open, deadline));
            });
            response = task.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            response = new JSONObject().put("success", false);
        } catch (RejectedExecutionException unavailable) {
            response = new JSONObject().put("success", false);
        } catch (Exception failure) {
            // Never return framework exception details or saved profile data on failure.
            response = new JSONObject().put("success", false);
        } finally {
            if (task != null) task.cancel(true);
            MANUAL_BUSY.set(false);
        }
        HttpResponse.sendJsonNoCors(out, response.optBoolean("success") ? 200 : 503, response.toString());
        return true;
    }

    static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        if (isManualPath(path)) return manual(method, path, body, out);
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
            Boolean enabled = connected ? Boolean.TRUE : com.overdrive.app.monitor.WifiStateProbe.readWifiOn();
            HttpResponse.sendJsonNoCors(out, new JSONObject()
                    .put("success", true)
                    .put("connected", connected)
                    .put("manualJoinAvailable", WifiClientConnection.supported())
                    .put("enabled", enabled == null ? JSONObject.NULL : enabled)
                    // #1860: the saved keep-alive intent, so the dashboard can say when it holds Wi-Fi off.
                    .put("autoEnable", UnifiedConfigManager.isWifiAutoEnableEnabled()).toString());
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

}
