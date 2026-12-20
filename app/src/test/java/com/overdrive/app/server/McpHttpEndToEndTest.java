package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.mcp.McpCallContext;
import com.overdrive.app.mcp.McpSchema;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpTool;
import com.overdrive.app.mcp.McpToolRegistry;
import com.overdrive.app.mcp.McpToolResult;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * POST /mcp through HttpServer.handleClient: served before the session tiers, refused on the car's own networks with
 * the body unread, and every tool runs with the agent bound as a remote caller that has no session and can't answer
 * the owner's lock.
 */
public class McpHttpEndToEndTest {

    /** The test's env, except that "bound" is HttpServer's own caller state. */
    static final class ServerEnv extends McpHttpHandlerTest.FakeEnv {
        @Override public boolean callerBound() {
            return HttpServer.mcpCallerBound();
        }
    }

    private final ServerEnv env = new ServerEnv();
    private final Map<String, Object> seen = new HashMap<>();

    @Before public void install() {
        McpHttpHandler.setLiveForTest(new McpHttpHandler(env));
        McpTool probe = new McpTool() {
            @Override public String name() {
                return "probe_tool";
            }

            @Override public String title() {
                return "Probe";
            }

            @Override public String description() {
                return "Records the caller it runs for.";
            }

            @Override public JSONObject inputSchema() {
                return McpSchema.empty();
            }

            @Override public McpScope scope() {
                return McpScope.READ;
            }

            @Override public McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception {
                HttpServer.CallerFacts f = HttpServer.callerFacts();
                seen.put("bound", HttpServer.mcpCallerBound());
                seen.put("facts", f != null);
                if (f != null) {
                    seen.put("loopback", f.loopback);
                    seen.put("tunnel", f.tunnelRelayed);
                    seen.put("session", f.sessionToken);
                    seen.put("stepUp", f.stepUpHeader);
                    seen.put("method", f.method);
                    seen.put("path", f.path);
                }
                seen.put("exempt", StepUpGate.callerExempt());
                seen.put("hasSession", HttpServer.callerHasSession());
                seen.put("link", ctx.link);
                return McpToolResult.ok(new JSONObject().put("ok", true));
            }
        };
        McpToolRegistry.setForTest(Collections.singletonList(probe));
    }

    @After public void restore() {
        McpHttpHandler.setLiveForTest(null);
        McpToolRegistry.setForTest(null);
    }

    private static final String CALL =
            "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"probe_tool\"}}";

    private static byte[] request(String method, String headers, String body) throws Exception {
        byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String head = method + " /mcp HTTP/1.1\r\nHost: 127.0.0.1:8080\r\n" + headers
                + (body == null ? "" : "Content-Type: application/json\r\nContent-Length: " + payload.length + "\r\n")
                + "\r\n";
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        wire.write(head.getBytes(StandardCharsets.ISO_8859_1));
        wire.write(payload);
        return wire.toByteArray();
    }

    private static HttpServerPreAuthBodyTest.FakeSocket serve(byte[] wire, String peer) throws Exception {
        return HttpServerPreAuthBodyTest.serve(new HttpServerPreAuthBodyTest.Wire(wire), peer);
    }

    private String bearer() {
        return "Authorization: Bearer " + env.validToken + "\r\n";
    }

    private static String randomWord() {
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        StringBuilder hex = new StringBuilder();
        for (byte b : raw) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    private static int status(String reply) {
        return Integer.parseInt(reply.substring(9, 12));
    }

    private static String body(String reply) {
        return reply.substring(reply.indexOf("\r\n\r\n") + 4);
    }

    @Test public void aToolRunsForARemoteCallerWithNoSessionThatCantAnswerTheLock() throws Exception {
        assertFalse(HttpServer.mcpCallerBound());
        HttpServerPreAuthBodyTest.FakeSocket socket = serve(request("POST", bearer()
                + "X-Forwarded-Host: car.share.zrok.io\r\nX-Forwarded-For: 203.0.113.7\r\n"
                + "Cookie: byd_session=" + randomWord() + "\r\nX-OD-StepUp: e30\r\n", CALL), "127.0.0.1");
        String reply = socket.reply();
        assertTrue(reply, reply.startsWith("HTTP/1.1 200 OK\r\nX-OverDrive: 1\r\n"));
        JSONObject response = new JSONObject(body(reply));
        assertEquals(7, response.getInt("id"));
        assertFalse(response.getJSONObject("result").getBoolean("isError"));

        assertEquals(Boolean.TRUE, seen.get("bound"));
        assertEquals(Boolean.TRUE, seen.get("facts"));
        assertEquals(Boolean.TRUE, seen.get("loopback"));
        assertEquals("an agent is always remote", Boolean.TRUE, seen.get("tunnel"));
        assertNull("the agent's token or a cookie is no session", seen.get("session"));
        assertNull("an agent can't answer the lock", seen.get("stepUp"));
        assertEquals("POST", seen.get("method"));
        assertEquals("/mcp", seen.get("path"));
        assertEquals(Boolean.FALSE, seen.get("exempt"));
        assertEquals(Boolean.FALSE, seen.get("hasSession"));
        assertEquals(McpCallContext.LINK_ZROK, seen.get("link"));
        assertFalse("unbound once the request ends", HttpServer.mcpCallerBound());
    }

    @Test public void theCarsOwnNetworksAreRefusedWithTheBodyUnread() throws Exception {
        String head = "POST /mcp HTTP/1.1\r\nHost: 192.168.43.1:8080\r\n" + bearer()
                + "Content-Type: application/json\r\nContent-Length: 4000\r\n\r\n";
        HttpServerPreAuthBodyTest.Wire wire = new HttpServerPreAuthBodyTest.Wire(head, 4000);
        HttpServerPreAuthBodyTest.FakeSocket socket = HttpServerPreAuthBodyTest.serve(wire, "192.168.43.20");
        String reply = socket.reply();
        assertTrue(reply, reply.startsWith("HTTP/1.1 403 Forbidden\r\nX-OverDrive: 1\r\n"));
        assertTrue("consumed " + wire.consumed,
                wire.consumed <= wire.headLength() + HttpServer.REQUEST_INPUT_BUFFER_BYTES);
        assertEquals(0, env.authCalls);
        assertTrue(seen.isEmpty());
    }

    @Test public void aBodyOver64KbIs413Unread() throws Exception {
        long declared = 70_000;
        String head = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:8080\r\n" + bearer()
                + "Content-Type: application/json\r\nContent-Length: " + declared + "\r\n\r\n";
        HttpServerPreAuthBodyTest.Wire wire = new HttpServerPreAuthBodyTest.Wire(head, declared);
        String reply = HttpServerPreAuthBodyTest.serve(wire, "127.0.0.1").reply();
        assertTrue(reply, reply.startsWith("HTTP/1.1 413 "));
        assertTrue(wire.consumed <= wire.headLength() + HttpServer.REQUEST_INPUT_BUFFER_BYTES);
        assertEquals(0, env.authCalls);

        ByteArrayOutputStream chunked = new ByteArrayOutputStream();
        chunked.write(("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:8080\r\n" + bearer()
                + "Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        byte[] chunk = new byte[30_000];
        java.util.Arrays.fill(chunk, (byte) ' ');
        for (int i = 0; i < 3; i++) {
            chunked.write("7530\r\n".getBytes(StandardCharsets.ISO_8859_1));
            chunked.write(chunk);
            chunked.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        chunked.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        String chunkedReply = serve(chunked.toByteArray(), "127.0.0.1").reply();
        assertTrue(chunkedReply, chunkedReply.startsWith("HTTP/1.1 413 "));
        assertTrue(seen.isEmpty());
    }

    @Test public void noSessionCookieOrLoopbackTierSpeaksForAnAgent() throws Exception {
        String local = serve(request("POST", "", CALL), "127.0.0.1").reply();
        assertEquals(local, 401, status(local));
        assertTrue(local.contains("WWW-Authenticate: Bearer realm=\"OverDrive\", error=\"invalid_token\"\r\n"));
        String cookie = serve(request("POST", "Cookie: byd_session=" + randomWord() + "\r\n", CALL), "127.0.0.1")
                .reply();
        assertEquals(401, status(cookie));
        assertEquals("no bearer, so the store was never asked", 0, env.authCalls);
        assertTrue(seen.isEmpty());
    }

    @Test public void theAgentHeadersReachTheHandler() throws Exception {
        serve(request("POST", bearer() + "Cf-Ray: 8a1b2c3d4e5f-AMS\r\nCf-Connecting-Ip: 198.51.100.4\r\n", CALL),
                "127.0.0.1");
        assertEquals(McpCallContext.LINK_CLOUDFLARED, env.authLinks.get(0));
        assertEquals(McpCallContext.LINK_CLOUDFLARED, seen.get("link"));

        String oldProtocol = serve(request("POST", bearer() + "MCP-Protocol-Version: 1999-01-01\r\n", CALL),
                "127.0.0.1").reply();
        assertEquals(400, status(oldProtocol));

        String get = serve(request("GET", bearer(), null), "127.0.0.1").reply();
        assertEquals(405, status(get));
        assertTrue(get.contains("\r\nAllow: POST\r\n"));
        assertTrue(get.startsWith("HTTP/1.1 405 Method Not Allowed\r\nX-OverDrive: 1\r\n"));
    }

    @Test public void aNotificationIs202WithTheMarker() throws Exception {
        String reply = serve(request("POST", bearer(),
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"), "127.0.0.1").reply();
        assertTrue(reply, reply.startsWith("HTTP/1.1 202 Accepted\r\nX-OverDrive: 1\r\n"));
        assertEquals("", body(reply));
    }
}
