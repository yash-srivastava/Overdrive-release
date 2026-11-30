package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.json.JSONObject;
import org.junit.Test;

/** Preserve request matching and error responses while sharing the API plumbing. */
public class AutomationApiRoutingTest {
    @Test
    public void unsupportedMethodOrOverlappingRunSuffixDoesNotClaimRequest() throws Exception {
        assertUnhandled("POST", "/api/action-groups/run");
        assertUnhandled("GET", "/api/action-groups/example/run");
        assertUnhandled("POST", "/api/action-groups/example");
        assertUnhandled("GET", "/api/automations/mode/example");
        assertUnhandled("PUT", "/api/automations/import");
        assertUnhandled("GET", "/api/automations/schema/extra");
        assertUnhandled("PATCH", "/api/automations/settings");
    }

    @Test
    public void blankIdsAreRejectedBeforeBodiesOrStoreAccess() throws Exception {
        for (String method : new String[] {"PUT", "DELETE"}) {
            assertError(method, "/api/automations/automation/%20", "{}", "Missing automation id.");
            assertError(method, "/api/action-groups/", "{}", "Missing automation id.");
        }
        for (String route : new String[] {"test/", "mode/", "disable/"}) {
            assertError("POST", "/api/automations/" + route, "{}", "Missing automation id.");
        }
        assertError("POST", "/api/action-groups//run", "{}", "Missing automation id.");
    }

    @Test
    public void mutationAndImportBodyErrorsRetainTheirDifferentContracts() throws Exception {
        for (String path : new String[] {"/api/automations/automation", "/api/action-groups",
                "/api/automations/mode/example", "/api/automations/disable/example"}) {
            assertError("POST", path, null, "Missing body.");
            assertError("POST", path, "{", "Malformed JSON body.");
        }
        for (String path : new String[] {"/api/automations/import", "/api/action-groups/import"}) {
            String response = request("POST", path, " ");
            assertTrue(response.startsWith("HTTP/1.1 200 "));
            JSONObject body = new JSONObject(response.substring(response.indexOf("\r\n\r\n") + 4));
            assertFalse(body.getBoolean("success"));
            assertEquals("Empty request body", body.getString("error"));
            assertError("POST", path, "{", "Malformed JSON body.");
        }
    }

    private static void assertUnhandled(String method, String path) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertFalse(AutomationApiHandler.handle(method, path, null, out));
        assertEquals(0, out.size());
    }

    private static void assertError(String method, String path, String body, String message) throws Exception {
        String response = request(method, path, body);
        assertTrue(response.startsWith("HTTP/1.1 400 "));
        assertEquals(message, response.substring(response.indexOf("\r\n\r\n") + 4));
    }

    private static String request(String method, String path, String body) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(AutomationApiHandler.handle(method, path, body, out));
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
