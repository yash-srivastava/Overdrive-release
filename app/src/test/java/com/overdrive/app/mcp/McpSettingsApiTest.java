package com.overdrive.app.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.server.McpSettingsApiHandler;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The settings page's links and endpoint, and its request parsing. */
public class McpSettingsApiTest {

    private static final String ZROK = "https://overdrivetest.share.zrok.io";
    private static final String NAMED = "https://car.example.com";
    private static final String TAILNET = "https://car.tail-test.ts.net";
    /** Notes come back as their keys. */
    private static final McpLinks.Text KEYS = key -> key;

    private final Map<String, Boolean> stableHosts = new HashMap<>();
    private final List<String> asked = new ArrayList<>();
    private final McpLinks.StableHosts hosts = host -> {
        asked.add(host);
        return stableHosts.get(host);
    };

    private static JSONObject tunnel(String type, boolean running, String url) throws Exception {
        JSONObject t = new JSONObject().put("type", type).put("running", running);
        if (url != null) t.put("url", url);
        return t;
    }

    private static JSONObject daemons(boolean hidden, JSONObject... tunnels) throws Exception {
        return new JSONObject().put("status", "ok").put("urlsHidden", hidden)
                .put("tunnels", new JSONArray(Arrays.asList(tunnels)));
    }

    private McpLinks.Snapshot links(JSONObject... tunnels) throws Exception {
        return McpLinks.from(daemons(false, tunnels), hosts, KEYS);
    }

    @Test
    public void aReservedZrokShareIsTheEndpoint() throws Exception {
        stableHosts.put("overdrivetest.share.zrok.io", Boolean.TRUE);
        McpLinks.Snapshot s = links(tunnel("zrok", true, ZROK + "/"));
        assertEquals(ZROK + "/mcp", s.endpointUrl);
        assertEquals("zrok", s.endpointKind);
        JSONObject endpoint = s.endpointJson();
        assertEquals(ZROK + "/mcp", endpoint.getString("url"));
        assertEquals("zrok", endpoint.getString("kind"));
        assertTrue(endpoint.getBoolean("stable"));
        assertEquals("", endpoint.getString("note"));
        JSONObject link = s.linksJson().getJSONObject(0);
        assertEquals(ZROK, link.getString("url"));
        assertTrue(link.getBoolean("stable"));
        assertEquals(4, link.length());
    }

    @Test
    public void zrokThenCloudflareThenTailscale() throws Exception {
        stableHosts.put("overdrivetest.share.zrok.io", Boolean.FALSE);
        McpLinks.Snapshot s = links(tunnel("cloudflared", true, NAMED), tunnel("tailscale", true, TAILNET),
                tunnel("zrok", true, ZROK));
        assertEquals("a public zrok share is skipped", NAMED + "/mcp", s.endpointUrl);
        assertEquals("cloudflared", s.endpointKind);
        assertEquals("zrok first in the list", "zrok", s.links.get(0).kind);
        assertEquals(McpLinks.NOTE_ZROK_PUBLIC, s.links.get(0).note);

        stableHosts.put("overdrivetest.share.zrok.io", Boolean.TRUE);
        assertEquals(ZROK + "/mcp", links(tunnel("cloudflared", true, NAMED), tunnel("zrok", true, ZROK))
                .endpointUrl);

        McpLinks.Snapshot tailnet = links(tunnel("tailscale", true, TAILNET));
        assertEquals(TAILNET + "/mcp", tailnet.endpointUrl);
        assertEquals("tailscale", tailnet.endpointKind);
        assertEquals("tailnet only", McpLinks.NOTE_TAILNET, tailnet.endpointNote);
    }

    @Test
    public void quickTunnelsAndPlainHttpAreNeverTheEndpoint() throws Exception {
        McpLinks.Snapshot quick = links(tunnel("cloudflared", true, "https://four-random-test-words.trycloudflare.com"));
        assertNull(quick.endpointUrl);
        assertEquals("cloudflared", quick.endpointKind);
        assertEquals(McpLinks.ENDPOINT_NO_STABLE, quick.endpointNote);
        assertFalse(quick.links.get(0).stable);
        assertEquals(McpLinks.NOTE_QUICK_TUNNEL, quick.links.get(0).note);
        JSONObject endpoint = quick.endpointJson();
        assertTrue(endpoint.isNull("url"));
        assertFalse(endpoint.getBoolean("stable"));

        McpLinks.Snapshot http = links(tunnel("tailscale", true, "http://100.101.102.103:8080"));
        assertNull(http.endpointUrl);
        assertEquals("http://100.101.102.103:8080", http.links.get(0).url);
        assertEquals(McpLinks.NOTE_TAILSCALE_HTTP, http.links.get(0).note);
        assertTrue("only zrok asks the daemon", asked.isEmpty());
    }

    @Test
    public void anUnknownZrokShareIsBeingChecked() throws Exception {
        McpLinks.Snapshot s = links(tunnel("zrok", true, ZROK));
        assertNull(s.endpointUrl);
        assertEquals(McpLinks.NOTE_CHECKING, s.links.get(0).note);
        assertEquals(McpLinks.ENDPOINT_CHECKING, s.endpointNote);
        assertEquals(Arrays.asList("overdrivetest.share.zrok.io"), asked);
    }

    @Test
    public void noTunnelOrNoAddressYet() throws Exception {
        McpLinks.Snapshot none = McpLinks.from(null, hosts, KEYS);
        assertTrue(none.links.isEmpty());
        assertNull(none.endpointUrl);
        assertNull(none.endpointKind);
        assertEquals(McpLinks.ENDPOINT_NO_TUNNEL, none.endpointNote);
        assertTrue(none.endpointJson().isNull("kind"));
        assertEquals(0, none.linksJson().length());
        assertTrue("WireGuard isn't an agent link",
                links(tunnel("wireguard", true, "http://10.0.0.2:8080")).links.isEmpty());

        McpLinks.Snapshot starting = links(tunnel("zrok", false, null), tunnel("cloudflared", true, null));
        assertEquals(McpLinks.NOTE_RECONNECTING, starting.links.get(0).note);
        assertEquals(McpLinks.NOTE_WAITING, starting.links.get(1).note);
        assertTrue(starting.linksJson().getJSONObject(1).isNull("url"));
        assertEquals(McpLinks.ENDPOINT_NO_STABLE, starting.endpointNote);

        McpLinks.Snapshot hidden = McpLinks.from(daemons(true, tunnel("zrok", true, null)), hosts, KEYS);
        assertEquals(McpLinks.NOTE_HIDDEN, hidden.links.get(0).note);
        assertEquals(McpLinks.NOTE_HIDDEN, hidden.endpointNote);
    }

    @Test
    public void onlyBareOriginsAreLinks() {
        assertEquals(NAMED, McpLinks.cleanUrl("HTTPS://Car.Example.com/"));
        assertEquals("http://100.101.102.103:8080", McpLinks.cleanUrl("http://100.101.102.103:8080"));
        assertNull(McpLinks.cleanUrl(NAMED + "/dash"));
        assertNull(McpLinks.cleanUrl(NAMED + "?x=1"));
        assertNull(McpLinks.cleanUrl("https://user@car.example.com"));
        assertNull(McpLinks.cleanUrl("javascript:alert(1)"));
        assertNull(McpLinks.cleanUrl("https://-bad.example.com"));
        assertNull(McpLinks.cleanUrl(42));
        assertNull(McpLinks.cleanUrl(null));
        assertEquals("car.example.com", McpLinks.hostOf(NAMED));
        assertEquals("100.101.102.103", McpLinks.hostOf("http://100.101.102.103:8080"));
    }

    @Test
    public void readsTheDaemonsReply() throws Exception {
        String reply = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n"
                + daemons(false, tunnel("zrok", true, ZROK));
        JSONObject parsed = McpLinks.jsonBody(reply.getBytes(StandardCharsets.UTF_8));
        assertEquals(ZROK, parsed.getJSONArray("tunnels").getJSONObject(0).getString("url"));
        assertNull(McpLinks.jsonBody("garbage".getBytes(StandardCharsets.UTF_8)));
        assertNull(McpLinks.jsonBody("HTTP/1.1 200 OK\r\n\r\nnot json".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    public void expiryIsOneOfTheOfferedChoices() {
        for (int days : new int[] {0, 7, 30, 90, 365}) {
            assertEquals(days, McpSettingsApiHandler.expiryDays(days));
        }
        assertEquals(30, McpSettingsApiHandler.expiryDays("30"));
        assertEquals(30, McpSettingsApiHandler.expiryDays(30.0d));
        assertEquals(90, McpSettingsApiHandler.expiryDays(90L));
        assertEquals(-1, McpSettingsApiHandler.expiryDays(31));
        assertEquals(-1, McpSettingsApiHandler.expiryDays(-7));
        assertEquals(-1, McpSettingsApiHandler.expiryDays(7.5d));
        assertEquals(-1, McpSettingsApiHandler.expiryDays(Double.NaN));
        assertEquals(-1, McpSettingsApiHandler.expiryDays(null));
        assertEquals(-1, McpSettingsApiHandler.expiryDays(true));
        assertEquals(-1, McpSettingsApiHandler.expiryDays("abc"));
        assertEquals(-1, McpSettingsApiHandler.expiryDays(""));
    }

    @Test
    public void auditLimitIsClamped() {
        assertEquals(200, McpSettingsApiHandler.auditLimit(null));
        assertEquals(200, McpSettingsApiHandler.auditLimit(""));
        assertEquals(50, McpSettingsApiHandler.auditLimit("limit=50"));
        assertEquals(500, McpSettingsApiHandler.auditLimit("x=1&limit=9999"));
        assertEquals(1, McpSettingsApiHandler.auditLimit("limit=0"));
        assertEquals(200, McpSettingsApiHandler.auditLimit("limit=abc"));
        assertEquals(200, McpSettingsApiHandler.auditLimit("limit="));
    }

    @Test
    public void theGuideIsThePublicOne() {
        assertEquals("https://overdrive-5lc.pages.dev/guide/muse/", McpSettingsApiHandler.GUIDE_URL);
    }

    @Test
    public void turningASwitchOnAlwaysAsksTheLock() throws Exception {
        // Never skipped because the switch reads on already: the owner may turn it off in between.
        String src = read("app/src/main/java/com/overdrive/app/server/McpSettingsApiHandler.java");
        String settings = body(src, "private static void settings(String body, OutputStream out) throws Exception {");
        int gate = settings.indexOf("if (Boolean.TRUE.equals(enabled) || Boolean.TRUE.equals(allow)) {");
        int ask = settings.indexOf("StepUpGate.requireWhenEnabled(GATE, what, out)");
        assertTrue(gate > 0 && ask > gate);
        assertTrue("asked before anything is switched", ask < settings.indexOf("McpStore.setEnabled("));
        assertFalse(settings.contains("!McpStore.isEnabled()"));
        assertFalse(settings.contains("!McpStore.isControlAllowed()"));
    }

    @Test
    public void aScopeRequestNeedsAnIdAndAScope() throws Exception {
        String id = "0123456789ab";
        assertEquals("mcp.invalid_request", McpSettingsApiHandler.scopeRequestProblem(null));
        assertEquals("mcp.invalid_request",
                McpSettingsApiHandler.scopeRequestProblem(new JSONObject().put("scope", "read")));
        assertEquals("mcp.invalid_request",
                McpSettingsApiHandler.scopeRequestProblem(new JSONObject().put("id", 5).put("scope", "read")));
        assertEquals("mcp.invalid_scope", McpSettingsApiHandler.scopeRequestProblem(new JSONObject().put("id", id)));
        assertEquals("mcp.invalid_scope",
                McpSettingsApiHandler.scopeRequestProblem(new JSONObject().put("id", id).put("scope", "admin")));
        assertEquals("mcp.invalid_scope",
                McpSettingsApiHandler.scopeRequestProblem(new JSONObject().put("id", id).put("scope", 1)));
        assertNull(McpSettingsApiHandler.scopeRequestProblem(new JSONObject().put("id", id).put("scope", "read")));
        assertNull(McpSettingsApiHandler.scopeRequestProblem(new JSONObject().put("id", id).put("scope", "control")));
    }

    @Test
    public void scopeChangeAnswers() throws Exception {
        assertEquals(200, McpSettingsApiHandler.scopeStatus(McpStore.ScopeChange.Outcome.OK));
        assertEquals("unknown, expired, another secret's or signed out", 404,
                McpSettingsApiHandler.scopeStatus(McpStore.ScopeChange.Outcome.NOT_FOUND));
        assertEquals("read-only for now", 503,
                McpSettingsApiHandler.scopeStatus(McpStore.ScopeChange.Outcome.PENDING));
        assertEquals("still read-only", 503, McpSettingsApiHandler.scopeStatus(McpStore.ScopeChange.Outcome.NOT_SAVED));
        assertEquals(503, McpSettingsApiHandler.scopeStatus(McpStore.ScopeChange.Outcome.UNAVAILABLE));

        assertEquals("mcp.token_not_found",
                McpSettingsApiHandler.scopeErrorKey(McpStore.ScopeChange.Outcome.NOT_FOUND));
        assertEquals("mcp.scope_not_saved", McpSettingsApiHandler.scopeErrorKey(McpStore.ScopeChange.Outcome.PENDING));
        assertEquals("mcp.scope_control_not_saved",
                McpSettingsApiHandler.scopeErrorKey(McpStore.ScopeChange.Outcome.NOT_SAVED));
        assertEquals("mcp.scope_unavailable",
                McpSettingsApiHandler.scopeErrorKey(McpStore.ScopeChange.Outcome.UNAVAILABLE));
        // Every answer and the step-up line have their English text.
        JSONObject en = new JSONObject(read("app/src/main/assets/server-i18n/en.json"));
        for (McpStore.ScopeChange.Outcome o : McpStore.ScopeChange.Outcome.values()) {
            if (o == McpStore.ScopeChange.Outcome.OK) continue;
            String key = McpSettingsApiHandler.scopeErrorKey(o);
            assertTrue(key, en.getJSONObject("mcp").optString(key.substring("mcp.".length())).length() > 0);
        }
        assertTrue(en.getJSONObject("stepup").optString("allow_token_control").length() > 0);
        assertTrue(en.getJSONObject("mcp").optString("invalid_scope").length() > 0);
    }

    @Test
    public void givingATokenControlAsksTheLockEveryTimeMakingItReadOnlyNever() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/server/McpSettingsApiHandler.java");
        assertTrue(src.contains("case \"/api/mcp/tokens/scope\":\n                if (only(\"POST\", method, out)) setTokenScope(body, out);"));
        String route = body(src, "private static void setTokenScope(String body, OutputStream out) throws Exception {");
        int control = route.indexOf("if (scope == McpScope.CONTROL) {");
        int ask = route.indexOf("StepUpGate.requireWhenEnabled(GATE, Messages.get(\"stepup.allow_token_control\"), out)");
        int change = route.indexOf("McpStore.setScope(id, scope, now)");
        assertTrue("asked inside the control branch, before the change", control > 0 && ask > control && ask < change);
        assertEquals("never anywhere else", ask, route.lastIndexOf("StepUpGate."));
        assertTrue("checked before asking", route.indexOf("scopeRequestProblem(req)") < control);
        assertTrue(route.contains("McpAudit.record(change.info.id, change.info.label, \"settings\""));
        assertTrue(route.contains("\"access set to read + control\" : \"access set to read-only\""));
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

    private static String body(String src, String declaration) {
        int from = src.indexOf(declaration);
        if (from < 0) throw new AssertionError("not found: " + declaration);
        int end = src.indexOf("\n    }\n", from);
        if (end < 0) throw new AssertionError("no end: " + declaration);
        return src.substring(from, end);
    }
}
