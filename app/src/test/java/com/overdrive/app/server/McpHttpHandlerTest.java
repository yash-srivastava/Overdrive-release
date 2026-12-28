package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.mcp.McpCallContext;
import com.overdrive.app.mcp.McpDispatcher;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpSchema;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpTool;
import com.overdrive.app.mcp.McpToolRegistry;
import com.overdrive.app.mcp.McpToolResult;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The HTTP side of /mcp: the order of the checks, the refusals' status and headers, and the token. */
public class McpHttpHandlerTest {

    static String newToken() {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        return "odm_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    static class FakeEnv implements McpHttpHandler.Env {
        boolean enabled = true;
        boolean storeBroken;
        boolean serviceVisit;
        final String validToken = newToken();
        McpScope scope = McpScope.READ;
        final Map<String, Long> waits = new HashMap<>();
        final List<String> acquired = new ArrayList<>();
        final List<String> authLinks = new ArrayList<>();
        int authCalls;
        final List<Integer> bursts = new ArrayList<>();
        final List<Object[]> audits = new ArrayList<>();
        final List<String> logs = new ArrayList<>();
        boolean bound;
        long now = 5_000_000L;

        @Override public boolean enabled() {
            if (storeBroken) throw new IllegalStateException("store unreadable");
            return enabled;
        }

        @Override public McpHttpHandler.Agent authenticate(String bearer, String link, long nowSec) {
            authCalls++;
            authLinks.add(link);
            if (storeBroken) throw new IllegalStateException("store unreadable");
            return bearer.equals(validToken) ? new McpHttpHandler.Agent("tok1", "Muse", scope) : null;
        }

        @Override public void authFailureBurst(int count) {
            bursts.add(count);
        }

        @Override public long wallMs() {
            return 1_766_000_000_000L;
        }

        @Override public String serverVersion() {
            return "1.2.3-test";
        }

        @Override public boolean controlAllowed() {
            return true;
        }

        @Override public boolean serviceVisitActive() {
            return serviceVisit;
        }

        @Override public long acquire(String key, String bucket, long nowMs) {
            acquired.add(key + "|" + bucket);
            Long wait = waits.get(bucket);
            return wait == null ? 0L : wait;
        }

        @Override public void audit(String tokenId, String label, String method, String tool, boolean ok,
                                    String code, long latencyMs, String link, String summary) {
            audits.add(new Object[] {tokenId, label, method, tool, ok, code, latencyMs, link, summary});
        }

        @Override public void controlDone(String tokenLabel, String toolTitle, String summary) {
        }

        @Override public boolean callerBound() {
            return bound;
        }

        @Override public long nowMs() {
            return now;
        }

        @Override public void log(String line) {
            logs.add(line);
        }
    }

    /** A request as HttpServer would build it; defaults are a good one through zrok. */
    final class Req {
        String method = "POST";
        boolean loopback = true;
        long length = 64;
        String auth = "Bearer " + env.validToken;
        String origin;
        String host = "127.0.0.1:8080";
        String forwardedHost = "car.share.zrok.io";
        String protocol;
        boolean proxy;
        boolean cloudflare;

        McpHttpHandler.Request build() {
            return new McpHttpHandler.Request(method, loopback, length, auth, origin, host, forwardedHost, protocol,
                    proxy, cloudflare);
        }
    }

    static final class Res {
        final int status;
        final String head;
        final String body;
        final boolean bodyRead;

        Res(String raw, boolean bodyRead) {
            int split = raw.indexOf("\r\n\r\n");
            this.head = raw.substring(0, split);
            this.body = raw.substring(split + 4);
            this.status = Integer.parseInt(head.substring(9, 12));
            this.bodyRead = bodyRead;
        }

        String header(String name) {
            for (String line : head.split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).equalsIgnoreCase(name)) {
                    return line.substring(colon + 1).trim();
                }
            }
            return null;
        }

        JSONObject json() throws Exception {
            return new JSONObject(body);
        }
    }

    final FakeEnv env = new FakeEnv();
    private final McpHttpHandler handler = new McpHttpHandler(env);
    private String boundBody;

    @After public void restoreTools() {
        McpToolRegistry.setForTest(null);
    }

    private Req valid() {
        return new Req();
    }

    private static String ping() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";
    }

    private Res send(Req r, String body) throws Exception {
        return send(r, max -> body);
    }

    private Res send(Req r, McpHttpHandler.BodyReader reader) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean[] read = {false};
        handler.handle(r.build(), max -> {
            read[0] = true;
            assertEquals(64 * 1024, max);
            return reader.read(max);
        }, out, body -> {
            env.bound = true;
            boundBody = body;
        });
        return new Res(new String(out.toByteArray(), StandardCharsets.UTF_8), read[0]);
    }

    @Test public void theCarsOwnNetworksAreRefusedBeforeTheBodyIsRead() throws Exception {
        Req r = valid();
        r.loopback = false;
        Res res = send(r, ping());
        assertEquals(403, res.status);
        assertFalse(res.bodyRead);
        assertEquals(McpDispatcher.SERVER_ERROR, res.json().getJSONObject("error").getInt("code"));
        assertTrue(res.json().isNull("id"));
        assertEquals(0, env.authCalls);
        assertFalse(env.bound);
        assertEquals(McpHttpHandler.REFUSED_OFF_LINK, env.audits.get(0)[5]);
    }

    @Test public void bodiesOver64KbAre413() throws Exception {
        Req big = valid();
        big.length = 64 * 1024 + 1;
        Res res = send(big, ping());
        assertEquals(413, res.status);
        assertFalse(res.bodyRead);
        assertEquals(0, env.authCalls);

        Req chunked = valid();
        chunked.length = -1;
        assertEquals(413, send(chunked, max -> {
            throw new HttpRequestHead.HeadException(413, "Payload too large");
        }).status);
        assertEquals(400, send(chunked, max -> {
            throw new HttpRequestHead.HeadException(400, "Incomplete request body");
        }).status);

        Req edge = valid();
        edge.length = 64 * 1024;
        assertEquals(200, send(edge, ping()).status);
    }

    @Test public void aWebPageFromAnotherOriginIsRefused() throws Exception {
        Req foreign = valid();
        foreign.origin = "https://pages.example";
        assertEquals(403, send(foreign, ping()).status);
        Req opaque = valid();
        opaque.origin = "null";
        assertEquals(403, send(opaque, ping()).status);
        assertEquals(0, env.authCalls);
        assertEquals(McpHttpHandler.REFUSED_ORIGIN, env.audits.get(0)[5]);

        Req own = valid();
        own.origin = "https://car.share.zrok.io";
        assertEquals(200, send(own, ping()).status);
        assertEquals("no Origin (an agent's client) is fine", 200, send(valid(), ping()).status);
    }

    @Test public void onlyPostIsServed() throws Exception {
        for (String method : new String[] {"GET", "DELETE", "PUT", "OPTIONS"}) {
            Req r = valid();
            r.method = method;
            r.length = 0;
            Res res = send(r, (String) null);
            assertEquals(method, 405, res.status);
            assertEquals(method, "POST", res.header("Allow"));
            assertEquals("application/json", res.header("Content-Type"));
        }
        Req head = valid();
        head.method = "HEAD";
        head.length = 0;
        Res res = send(head, (String) null);
        assertEquals(405, res.status);
        assertEquals("", res.body);
        assertNotNull(res.header("Content-Length"));
        assertFalse(env.bound);
    }

    @Test public void theKillSwitchRefusesBeforeTheTokenIsLookedAt() throws Exception {
        env.enabled = false;
        Res res = send(valid(), ping());
        assertEquals(403, res.status);
        JSONObject error = res.json().getJSONObject("error");
        assertEquals(-32001, error.getInt("code"));
        assertEquals("Agent access is switched off on the car", error.getString("message"));
        assertEquals(0, env.authCalls);
        assertFalse(env.bound);
        assertEquals(McpErrors.DISABLED, env.audits.get(0)[5]);
    }

    @Test public void anUnreadableStoreFailsClosed() throws Exception {
        env.storeBroken = true;
        Res res = send(valid(), ping());
        assertEquals(403, res.status);
        assertEquals(-32001, res.json().getJSONObject("error").getInt("code"));
        assertFalse(env.bound);
    }

    @Test public void aMissingOrBadTokenIs401WithTheBearerChallenge() throws Exception {
        String other = newToken();
        String[] auths = {null, "", "Basic " + other, "Bearer", "Bearer ", "Bearer " + other,
                "Token " + env.validToken, "Bearer " + env.validToken + " extra", "Bearer a.b.c"};
        for (int i = 0; i < auths.length; i++) {
            Req r = valid();
            r.auth = auths[i];
            Res res = send(r, ping());
            assertEquals("case " + i, 401, res.status);
            assertEquals("case " + i, "Bearer realm=\"OverDrive\", error=\"invalid_token\"",
                    res.header("WWW-Authenticate"));
            assertEquals("case " + i, McpDispatcher.SERVER_ERROR, res.json().getJSONObject("error").getInt("code"));
        }
        assertFalse("nothing was dispatched", env.bound);
        assertFalse("a failed check costs no car-wide token", env.acquired.contains("car|car"));
        assertTrue(env.acquired.contains("car|auth_fail"));

        Req lowerCase = valid();
        lowerCase.auth = "bearer   " + env.validToken + "  ";
        assertEquals(200, send(lowerCase, ping()).status);
    }

    @Test public void failedTokensOverTheBudgetAre429AndTellTheOwnerOnce() throws Exception {
        env.waits.put("auth_fail", 30_000L);
        Req r = valid();
        r.auth = "Bearer " + newToken();
        Res first = send(r, ping());
        assertEquals(429, first.status);
        assertEquals("30", first.header("Retry-After"));
        assertNull(first.header("WWW-Authenticate"));
        send(r, ping());
        assertEquals(1, env.bursts.size());
        env.now += 11 * 60_000L;
        send(r, ping());
        assertEquals(2, env.bursts.size());
        assertEquals("the window starts again", Integer.valueOf(1), env.bursts.get(1));
        assertFalse(env.bound);
    }

    @Test public void theCarWideLimitIs429WithRetryAfter() throws Exception {
        env.waits.put("car", 2_500L);
        Res res = send(valid(), ping());
        assertEquals(429, res.status);
        assertEquals("3", res.header("Retry-After"));
        assertFalse("nothing dispatched", env.bound);
        assertTrue(env.acquired.contains("car|car"));
        Object[] audit = env.audits.get(env.audits.size() - 1);
        assertEquals("tok1", audit[0]);
        assertEquals(McpErrors.RATE_LIMITED, audit[5]);
    }

    @Test public void aGoodRequestIsBoundThenDispatched() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2025-06-18\"}}";
        Res res = send(valid(), body);
        assertEquals(200, res.status);
        assertEquals("application/json", res.header("Content-Type"));
        JSONObject result = res.json().getJSONObject("result");
        assertEquals("2025-06-18", result.getString("protocolVersion"));
        assertEquals("1.2.3-test", result.getJSONObject("serverInfo").getString("version"));
        assertTrue(env.bound);
        assertEquals(body, boundBody);
        assertEquals(Collections.singletonList(McpCallContext.LINK_ZROK), env.authLinks);
        assertEquals(String.valueOf(res.body.getBytes(StandardCharsets.UTF_8).length),
                res.header("Content-Length"));
    }

    @Test public void theCallerIsBoundBeforeAnyToolRuns() throws Exception {
        boolean[] boundAtCall = {false};
        McpTool probe = new McpTool() {
            @Override public String name() {
                return "probe_tool";
            }

            @Override public String title() {
                return "Probe";
            }

            @Override public String description() {
                return "Records what it sees.";
            }

            @Override public JSONObject inputSchema() {
                return McpSchema.empty();
            }

            @Override public McpScope scope() {
                return McpScope.READ;
            }

            @Override public McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception {
                boundAtCall[0] = env.bound;
                return McpToolResult.ok(new JSONObject().put("seen", true));
            }
        };
        McpToolRegistry.setForTest(Collections.singletonList(probe));
        Res res = send(valid(), "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"probe_tool\",\"arguments\":{}}}");
        assertEquals(200, res.status);
        assertFalse(res.json().getJSONObject("result").getBoolean("isError"));
        assertTrue(boundAtCall[0]);
    }

    @Test public void notificationsAre202WithAnEmptyBody() throws Exception {
        Res res = send(valid(), "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        assertEquals(202, res.status);
        assertEquals("0", res.header("Content-Length"));
        assertNull(res.header("Content-Type"));
        assertEquals("", res.body);
    }

    @Test public void repliesCarryNoCorsAndTheUsualSecurityHeaders() throws Exception {
        Res res = send(valid(), ping());
        assertNull(res.header("Access-Control-Allow-Origin"));
        assertEquals("no-store", res.header("Cache-Control"));
        assertEquals("nosniff", res.header("X-Content-Type-Options"));
        assertEquals("DENY", res.header("X-Frame-Options"));
        assertEquals("close", res.header("Connection"));
        assertNull("no sessions", res.header("Mcp-Session-Id"));
    }

    @Test public void anUnsupportedProtocolHeaderIs400() throws Exception {
        Req r = valid();
        r.protocol = "2023-01-01";
        assertEquals(400, send(r, ping()).status);
        r.protocol = "2025-11-25";
        assertEquals(200, send(r, ping()).status);
    }

    @Test public void tokensNeverReachTheLogOrTheActivityLog() throws Exception {
        send(valid(), ping());
        Req bad = valid();
        String badToken = newToken();
        bad.auth = "Bearer " + badToken;
        send(bad, ping());
        env.waits.put("auth_fail", 1_000L);
        env.now += 61_000L;
        send(bad, ping());
        env.enabled = false;
        send(valid(), ping());
        assertFalse(env.logs.isEmpty());
        for (String line : env.logs) {
            assertFalse(line.contains(env.validToken));
            assertFalse(line.contains(badToken));
            assertFalse(line.contains("odm_"));
        }
        for (Object[] audit : env.audits) {
            for (Object field : audit) assertFalse(String.valueOf(field).contains("odm_"));
        }
    }

    @Test public void refusalsAreLoggedAndRecordedAtMostOnceAMinute() throws Exception {
        env.enabled = false;
        send(valid(), ping());
        send(valid(), ping());
        send(valid(), ping());
        assertEquals(1, env.audits.size());
        env.now += 60_000L;
        send(valid(), ping());
        assertEquals(2, env.audits.size());
        assertTrue(String.valueOf(env.audits.get(1)[8]), String.valueOf(env.audits.get(1)[8]).contains("(+2 more)"));
        int lines = 0;
        for (String line : env.logs) if (line.startsWith("MCP: refused")) lines++;
        assertEquals(2, lines);
    }

    @Test public void theLinkIsNamedForTheActivityLogOnly() throws Exception {
        assertEquals("tailscale", McpHttpHandler.linkOf(true, false, "127.0.0.1:8080", null));
        assertEquals("cloudflared", McpHttpHandler.linkOf(false, true, "car.example.com", null));
        assertEquals("zrok", McpHttpHandler.linkOf(false, false, "localhost:8080", "mycar.share.zrok.io"));
        assertEquals("zrok", McpHttpHandler.linkOf(false, false, "MyCar.Share.Zrok.IO:443", null));
        assertEquals("zrok", McpHttpHandler.linkOf(false, false, null, "a.share.zrok.io, b.example"));
        assertEquals("tailscale", McpHttpHandler.linkOf(false, false, "car.tail1234.ts.net", null));
        assertEquals("local", McpHttpHandler.linkOf(false, false, "127.0.0.1:8080", null));
        assertEquals("local", McpHttpHandler.linkOf(false, false, "share.zrok.io", null));
        assertEquals("local", McpHttpHandler.linkOf(false, false, "x.share.zrok.io.example.com", null));
        assertEquals("local", McpHttpHandler.linkOf(false, false, null, null));

        Req viaCloudflare = valid();
        viaCloudflare.cloudflare = true;
        viaCloudflare.forwardedHost = null;
        viaCloudflare.host = "car.example.com";
        send(viaCloudflare, ping());
        assertEquals(McpCallContext.LINK_CLOUDFLARED, env.authLinks.get(0));
    }

    @Test public void theBearerCredentialIsParsedStrictly() {
        String t = newToken();
        assertEquals(t, McpHttpHandler.bearerToken("Bearer " + t));
        assertEquals(t, McpHttpHandler.bearerToken("bearer " + t));
        assertEquals(t, McpHttpHandler.bearerToken("  BEARER\t" + t + "  "));
        assertNull(McpHttpHandler.bearerToken(null));
        assertNull(McpHttpHandler.bearerToken("Basic " + t));
        assertNull(McpHttpHandler.bearerToken("Bearer"));
        assertNull(McpHttpHandler.bearerToken("Bearer "));
        assertNull(McpHttpHandler.bearerToken("Bearer" + t));
        assertNull(McpHttpHandler.bearerToken("Bearer " + t + " x"));
        assertNull(McpHttpHandler.bearerToken("Bearer " + t + "\""));
        assertNull(McpHttpHandler.bearerToken("Bearer " + "a".repeat(257)));
    }

    @Test public void onlyTheMcpTargetIsMatched() {
        assertTrue(McpHttpHandler.isMcpRequestLine("POST /mcp HTTP/1.1"));
        assertTrue(McpHttpHandler.isMcpRequestLine("GET /mcp?x=1 HTTP/1.1"));
        assertTrue(McpHttpHandler.isMcpRequestLine("POST /mcp"));
        for (String line : new String[] {"POST /mcp/ HTTP/1.1", "POST /mcpx HTTP/1.1",
                "POST /api/mcp/status HTTP/1.1", "POST /MCP HTTP/1.1", "POST  /mcp HTTP/1.1", "POST", "", null}) {
            assertFalse(String.valueOf(line), McpHttpHandler.isMcpRequestLine(line));
        }
        assertEquals("/mcp?x=1", McpHttpHandler.requestTarget("GET /mcp?x=1 HTTP/1.1"));
    }

    @Test public void theThrottleCountsWhatItDrops() {
        McpHttpHandler.Throttle throttle = new McpHttpHandler.Throttle(1_000L);
        assertEquals(0, throttle.pass("a", 0L));
        assertEquals(-1, throttle.pass("a", 10L));
        assertEquals(-1, throttle.pass("a", 999L));
        assertEquals(0, throttle.pass("b", 999L));
        assertEquals(2, throttle.pass("a", 1_000L));
        assertEquals(0, throttle.pass("a", 2_000L));
    }
}
