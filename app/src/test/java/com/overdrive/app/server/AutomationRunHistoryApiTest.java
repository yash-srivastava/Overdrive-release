package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.AutomationRunHistory;
import com.overdrive.app.automation.Automations;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

/** GET /api/automations/history/{id} and the list's lastRun summary, which never reaches the export. */
public class AutomationRunHistoryApiTest {

    @BeforeClass
    public static void harness() throws Exception {
        System.setProperty("overdrive.automation.home",
                java.nio.file.Files.createTempDirectory("overdrive-run-history-api").toString());
        com.overdrive.app.logging.DaemonLogger.Config config =
                new com.overdrive.app.logging.DaemonLogger.Config();
        config.enableConsoleLog = false;
        config.enableFileLog = false;
        config.enableStdoutLog = true;
        com.overdrive.app.logging.DaemonLogger.configure(config);
    }

    private final String id = "run-history-api-" + Long.toHexString(System.nanoTime());
    private boolean registered;

    @After
    public void cleanup() {
        if (registered) Automations.deleteAutomation(id);
    }

    @Test
    public void historyRouteValidatesTheIdAndClampsTheLimit() throws Exception {
        assertStatus(400, get("/api/automations/history/%20"));
        assertStatus(400, get("/api/automations/history/?limit=5"));
        StringBuilder longId = new StringBuilder();
        while (longId.length() <= 200) longId.append('a');
        assertStatus(400, get("/api/automations/history/" + longId));
        assertStatus(400, get("/api/automations/history/bad%0Aid"));
        assertStatus(404, get("/api/automations/history/" + id));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertFalse(AutomationApiHandler.handle("POST", "/api/automations/history/" + id, "{}", out));
        assertFalse(AuthMiddleware.isPublicPath("/api/automations/history/" + id + "?limit=5"));

        assertTrue(Automations.updateAutomation(id, manualAutomation()));
        registered = true;
        assertStatus(200, get("/api/automations/history/" + id));
        assertEquals(0, body(get("/api/automations/history/" + id)).getJSONArray("entries").length());
        for (int i = 0; i < 3; i++) assertTrue(Automations.triggerExplicitActions(id, false));

        JSONObject all = body(get("/api/automations/history/" + id + "?limit=500"));
        assertTrue(all.getBoolean("success"));
        assertEquals(id, all.getString("id"));
        JSONArray entries = all.getJSONArray("entries");
        assertEquals(3, entries.length());
        assertEquals("test", entries.getJSONObject(0).getString("source"));
        assertEquals("completed", entries.getJSONObject(0).getString("status"));
        assertEquals(1, entries.getJSONObject(0).getJSONArray("steps").length());
        assertEquals(1, body(get("/api/automations/history/" + id + "?limit=1"))
                .getJSONArray("entries").length());
        assertEquals(1, body(get("/api/automations/history/" + id + "?limit=-4"))
                .getJSONArray("entries").length());
        assertEquals(3, body(get("/api/automations/history/" + id + "?limit=abc"))
                .getJSONArray("entries").length());

        assertTrue(Automations.deleteAutomation(id));
        registered = false;
        assertStatus(404, get("/api/automations/history/" + id));
        assertEquals(0, AutomationRunHistory.historyJson(id, 20).length());
    }

    @Test
    public void listCarriesTheLastRunButTheExportDoesNot() throws Exception {
        assertTrue(Automations.updateAutomation(id, manualAutomation()));
        registered = true;
        assertTrue(Automations.triggerExplicitActions(id, false));

        JSONObject listed = body(get("/api/automations/list")).getJSONObject(id);
        JSONObject lastRun = listed.getJSONObject("lastRun");
        assertEquals("test", lastRun.getString("source"));
        assertEquals("completed", lastRun.getString("status"));
        assertFalse(lastRun.has("steps"));

        JSONObject exported = body(get("/api/automations/export"))
                .getJSONObject("automations").getJSONObject(id);
        assertFalse(exported.has("lastRun"));
        assertFalse(exported.has("lastCheck"));
        assertFalse(Automations.toJson().getJSONObject(id).has("lastRun"));
    }

    private JSONObject manualAutomation() throws Exception {
        return new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject().put("type", "variable")
                        .put("variables", new JSONObject().put("name", "api_idle_" + id))))
                .put("conditions", new JSONArray())
                .put("delay", 0)
                .put("actions", new JSONArray().put(new JSONObject().put("type", "setVariable")
                        .put("variables", new JSONObject().put("name", "api_out_" + id).put("value", "x"))))
                .put("name", "run history api probe")
                .put("disabled", true)
                .put("manualOnly", true);
    }

    private static String get(String path) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(path, AutomationApiHandler.handle("GET", path, null, out));
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void assertStatus(int status, String response) {
        assertTrue(response, response.startsWith("HTTP/1.1 " + status + " "));
    }

    private static JSONObject body(String response) throws Exception {
        assertStatus(200, response);
        return new JSONObject(response.substring(response.indexOf("\r\n\r\n") + 4));
    }
}
