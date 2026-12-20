package com.overdrive.app.server;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** An agent tool reaches a route only when its own list names it and the hard denylist doesn't. */
public class McpInternalApiTest {

    private final List<String> routed = new ArrayList<>();
    private final List<String> logs = new ArrayList<>();

    @Before public void install() {
        McpInternalApi.setForTest((method, path, body) -> {
            routed.add(method + " " + path + (body == null ? "" : " " + body));
            return new McpInternalApi.Response(200, "application/json",
                    "{\"success\":true}".getBytes(StandardCharsets.UTF_8));
        }, logs::add);
    }

    @After public void restore() {
        McpInternalApi.setForTest(null, null);
    }

    private static Set<String> allow(String... entries) {
        return new HashSet<>(Arrays.asList(entries));
    }

    private static McpInternalApi.Response call(Set<String> allowed, String method, String path) {
        return McpInternalApi.call(allowed, method, path, null);
    }

    @Test public void anExactEntryRunsTheRouteInProcessAndTheQueryIsNotMatched() throws Exception {
        McpInternalApi.Response r = McpInternalApi.call(allow("GET /api/vehicle/status"), "GET",
                "/api/vehicle/status?fresh=1", null);
        assertEquals(200, r.status);
        assertTrue(r.json().getBoolean("success"));
        McpInternalApi.call(allow("POST /api/vehicle/climate"), "POST", "/api/vehicle/climate", "{\"on\":true}");
        assertEquals(Arrays.asList("GET /api/vehicle/status?fresh=1", "POST /api/vehicle/climate {\"on\":true}"),
                routed);
    }

    @Test public void aPrefixEntryCoversWhatStartsWithIt() {
        Set<String> allowed = allow("GET /api/recordings*", "POST /api/vehicle/climate");
        assertEquals(200, call(allowed, "GET", "/api/recordings/events/abc").status);
        assertEquals(200, call(allowed, "GET", "/api/recordings").status);
        assertEquals("the method is part of the entry", 403, call(allowed, "POST", "/api/recordings/x").status);
        assertEquals("an exact entry is exact", 403, call(allowed, "POST", "/api/vehicle/climate-preset").status);
        assertEquals(403, call(allowed, "GET", "/api/vehicle/climate").status);
        assertEquals(2, routed.size());
    }

    @Test public void aRouteOffTheToolsListIsRefusedWithoutRunning() throws Exception {
        McpInternalApi.Response r = call(allow("GET /api/vehicle/status"), "GET", "/api/vehicle/lock");
        assertEquals(403, r.status);
        assertFalse(r.json().getBoolean("success"));
        assertEquals(403, call(Collections.<String>emptySet(), "GET", "/status").status);
        assertEquals(403, call(null, "GET", "/status").status);
        assertEquals(403, call(allow("", "*x"), "GET", "/status").status);
        assertTrue(routed.isEmpty());
        assertTrue(logs.get(0), logs.get(0).contains("not on the tool's allowlist"));
        assertTrue(logs.get(0).contains("GET /api/vehicle/lock"));
    }

    @Test public void theDenylistBeatsAnyAllowlist() {
        String[] denied = {"/api/debug/seat/write", "/api/debug", "/api/backup/export", "/api/update/install",
                "/api/auth/regenerate", "/api/auth/shortcut-tokens", "/api/mcp/tokens", "/api/mcp",
                "/api/settings/unified", "/api/stepup/settings", "/api/remote-dev/start", "/api/dev-view/start",
                "/api/wireguard/config", "/api/telegram/config", "/api/logs/upload",
                "/api/storage/external/format", "/api/recordings/batch-delete", "/api/recordings/delete-events"};
        for (String path : denied) {
            Set<String> everything = allow("GET *", "POST *", "PUT *", "GET " + path, "POST " + path);
            assertEquals(path, 403, call(everything, "POST", path).status);
            assertEquals(path, 403, call(everything, "GET", path + "?x=1").status);
            assertEquals(path, 403, call(everything, "GET", path.toUpperCase(Locale.ROOT)).status);
            assertNotNull(path, McpInternalApi.hardRefusal("GET", path));
        }
        assertTrue(routed.isEmpty());
        assertNull(McpInternalApi.hardRefusal("GET", "/api/recordings/events"));
        assertNull(McpInternalApi.hardRefusal("POST", "/api/vehicle/climate"));
    }

    @Test public void everyRouteHandleClientKeepsToASessionIsRefused() throws Exception {
        String server = read("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        String head = "boolean authenticated = shortcutAuthorized || (";
        int start = server.indexOf(head);
        int end = server.indexOf("? AuthMiddleware.checkJwtOnly(path, cookieHeader, authHeader, out)", start);
        assertTrue(start > 0 && end > start);
        Set<String> sessionOnly = new TreeSet<>();
        for (String part : server.substring(start + head.length(), end).split("\\|\\|")) sessionOnly.add(part.trim());

        // One request per variable of handleClient's checkJwtOnly list.
        Map<String, String[]> samples = new TreeMap<>();
        samples.put("remoteDevRequest", new String[] {"GET", "/api/dev-view/sessions"});
        samples.put("genAiRequest", new String[] {"GET", "/api/genai/config"});
        samples.put("wireGuardRequest", new String[] {"GET", "/api/wireguard"});
        samples.put("remoteAccessRequest", new String[] {"GET", "/api/remote-access/config"});
        samples.put("widgetWriteRequest", new String[] {"POST", "/api/widgets/custom/abc"});
        samples.put("dashboardBuilderRequest", new String[] {"GET", "/api/custom-layouts/dashboards"});
        samples.put("briefingRequest", new String[] {"GET", "/api/briefing/places"});
        samples.put("secretRequest", new String[] {"POST", "/api/auth/handoff"});
        samples.put("sessionsRequest", new String[] {"GET", "/api/auth/sessions"});
        samples.put("factoryDvrRequest", new String[] {"GET", "/api/factory-dvr/clips"});
        samples.put("rangeCalibrationWrite", new String[] {"POST", "/api/trips/range/calibration"});
        samples.put("serviceModeRequest", new String[] {"GET", "/api/service-mode/status"});
        samples.put("storageFormatApi", new String[] {"GET", "/api/storage/external/format/status"});
        samples.put("adasCaptureWrite", new String[] {"POST", AdasDebugApiHandler.CAN_CAPTURE_PATH});
        samples.put("featureRequest", new String[] {"GET", FeatureControls.PREFIX + "thing"});
        assertEquals("handleClient's session-only list changed: update HttpServer.agentRouteRefused and this table",
                samples.keySet(), sessionOnly);
        for (Map.Entry<String, String[]> sample : samples.entrySet()) {
            String method = sample.getValue()[0];
            String path = sample.getValue()[1];
            assertTrue(sample.getKey(), HttpServer.agentRouteRefused(method, path));
            assertNotNull(sample.getKey(), McpInternalApi.hardRefusal(method, path));
            assertEquals(sample.getKey(), 403, call(allow(method + " *"), method, path).status);
        }
        assertTrue(routed.isEmpty());
    }

    @Test public void localOnlySameSiteAndGetWriteRoutesAreRefusedToo() {
        String[][] refused = {
            {"POST", "/api/remote-access/relay"}, {"GET", "/api/custom-layouts/state"},
            {"POST", "/api/community/widgets/publish"}, {"GET", "/api/community/dashboards/list"},
            {"POST", "/api/network/wifi/connect"}, {"POST", "/api/network/wifi/saved"},
            {"GET", "/api/surveillance/enable"}, {"HEAD", "/api/surveillance/disable"}, {"GET", "/api/stopall"},
            {"GET", "/api/start/1"}, {"GET", "/api/positions/apply?id=1"},
            {"GET", "/API/Briefing/places"}, {"GET", "/Api/Service-Mode/status"},
            {"POST", "/api/keymap/fire"}, {"POST", "/api/oem-dashcam/native-dvr"}, {"POST", "/api/system/ivi-reboot"},
        };
        Set<String> everything = allow("GET *", "POST *", "HEAD *");
        for (String[] r : refused) {
            assertNotNull(r[0] + " " + r[1], McpInternalApi.hardRefusal(r[0], r[1]));
            assertEquals(r[0] + " " + r[1], 403, call(everything, r[0], r[1]).status);
        }
        assertTrue(routed.isEmpty());
        assertNull("a read of the calibration stays open",
                McpInternalApi.hardRefusal("GET", "/api/trips/range/calibration"));
        assertNull("so do widget reads", McpInternalApi.hardRefusal("GET", "/api/widgets/custom"));
    }

    @Test public void theRoutesTheToolsUseStillRun() {
        String[][] used = {
            {"POST", "/api/surveillance/enable"}, {"POST", "/api/surveillance/disable"},
            {"POST", "/api/automations/test/morning_climate"}, {"GET", "/api/daemons"},
        };
        Set<String> tools = allow("POST /api/surveillance/enable", "POST /api/surveillance/disable",
                "POST /api/automations/test/*", "GET /api/daemons");
        for (String[] u : used) {
            assertNull(u[0] + " " + u[1], McpInternalApi.hardRefusal(u[0], u[1]));
            assertFalse(u[0] + " " + u[1], HttpServer.agentRouteRefused(u[0], u[1]));
            assertEquals(u[0] + " " + u[1], 200, call(tools, u[0], u[1]).status);
        }
        assertEquals(4, routed.size());
    }

    @Test public void anyDeleteAndANonGetDaemonsCallAreRefused() {
        Set<String> all = allow("DELETE /api/recordings/abc", "DELETE *", "POST /api/daemons", "GET /api/daemons");
        assertEquals(403, call(all, "DELETE", "/api/recordings/abc").status);
        assertEquals(403, call(all, "POST", "/api/daemons").status);
        assertEquals(200, call(all, "GET", "/api/daemons").status);
        assertEquals(1, routed.size());
    }

    @Test public void aPathNoFixedTemplateWouldBuildIsRefused() {
        Set<String> all = allow("GET *", "POST *");
        String[] bad = {"/api/vehicle/../backup/export", "/api/vehicle/%2e%2e/backup", "//api/vehicle",
                "/api/vehicle\\x", "/api/vehicle status", "/api/vehicle\n", "/api/vehicle#x", "api/vehicle", "",
                "/api/vehicle;jsessionid=1", "/api/véhicule", "/status?q=a b"};
        for (String path : bad) assertEquals(path, 403, call(all, "GET", path).status);
        assertEquals(403, call(all, "get", "/status").status);
        assertEquals(403, call(all, null, "/status").status);
        assertEquals(403, call(all, "GET", null).status);
        assertTrue(routed.isEmpty());
        // A query may carry an encoded value; only the path is held to a template's characters.
        assertEquals(200, call(all, "GET", "/api/trips?since=2026-12-19T10%3A00%3A00Z").status);
    }

    @Test public void aFailingRouteIs500AndTheLogNamesNoArgumentsOrExceptionText() {
        McpInternalApi.setForTest((method, path, body) -> {
            throw new IllegalStateException("boom");
        }, logs::add);
        McpInternalApi.Response r = McpInternalApi.call(allow("POST /api/vehicle/climate"), "POST",
                "/api/vehicle/climate", "{\"secret\":1}");
        assertEquals(500, r.status);
        assertFalse(logs.isEmpty());
        for (String line : logs) {
            assertFalse(line, line.contains("boom"));
            assertFalse(line, line.contains("secret"));
        }
    }

    @Test public void aHandlersReplyIsParsedIntoStatusTypeAndBody() throws Exception {
        ByteArrayOutputStream json = new ByteArrayOutputStream();
        HttpResponse.sendJson(json, 409, "{\"success\":false,\"error\":\"busy\"}");
        McpInternalApi.Response r = McpInternalApi.Response.parse(json.toByteArray());
        assertEquals(409, r.status);
        assertEquals("application/json", r.contentType);
        assertEquals("busy", r.json().getString("error"));
        assertTrue(r.text().startsWith("{"));

        // Some routes send a JSON body as text/plain; it still reads as JSON.
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        HttpResponse.sendError(plain, 400, "{\"error\":\"bad\"}");
        McpInternalApi.Response p = McpInternalApi.Response.parse(plain.toByteArray());
        assertEquals(400, p.status);
        assertTrue(p.contentType.startsWith("text/plain"));
        assertEquals("bad", p.json().getString("error"));

        ByteArrayOutputStream text = new ByteArrayOutputStream();
        HttpResponse.sendError(text, 404, "Not Found");
        assertNull(McpInternalApi.Response.parse(text.toByteArray()).json());

        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, 0, 1, 2, (byte) 0xFF, (byte) 0xD9};
        ByteArrayOutputStream image = new ByteArrayOutputStream();
        HttpResponse.sendImageBytes(image, jpeg, "image/jpeg");
        image.write("trailing".getBytes(StandardCharsets.US_ASCII));
        McpInternalApi.Response i = McpInternalApi.Response.parse(image.toByteArray());
        assertEquals(200, i.status);
        assertEquals("image/jpeg", i.contentType);
        assertArrayEquals(jpeg, i.body);
        assertNull(i.json());

        McpInternalApi.Response lf = McpInternalApi.Response.parse(
                "HTTP/1.1 201 Created\nContent-Type: text/plain\n\nhello".getBytes(StandardCharsets.US_ASCII));
        assertEquals(201, lf.status);
        assertEquals("hello", lf.text());
    }

    @Test public void silenceOrGarbageFromARouteIsA502() {
        assertEquals(502, McpInternalApi.Response.parse(new byte[0]).status);
        assertEquals(502, McpInternalApi.Response.parse(null).status);
        assertEquals(502, McpInternalApi.Response.parse("not http".getBytes(StandardCharsets.US_ASCII)).status);
        assertEquals(502, McpInternalApi.Response.parse(
                "HTTP/1.1 abc\r\n\r\n".getBytes(StandardCharsets.US_ASCII)).status);
        assertEquals(0, new McpInternalApi.Response(204, null, null).body.length);
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            for (Path candidate : new Path[] {current.resolve(relativePath),
                    current.resolve(relativePath.replaceFirst("^app/", ""))}) {
                if (Files.isRegularFile(candidate)) {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
