package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** HttpServer's /mcp and /api/mcp wiring that a socket test can't see. */
public class McpHttpServerWiringTest {

    private static final String SERVER = "app/src/main/java/com/overdrive/app/server/HttpServer.java";

    @Test public void anAgentTokenInARequestLineIsNotLogged() {
        String token = McpHttpHandlerTest.newToken();
        String line = HttpServer.redactQueryToken("POST /mcp?access_token=" + token + " HTTP/1.1");
        assertFalse(line.contains(token));
        assertTrue(line, line.contains("odm_<redacted>"));
        assertFalse(HttpServer.redactQueryToken("GET /x/" + token + " HTTP/1.1").contains(token));
        assertFalse(HttpServer.redactQueryToken("GET /mcp?token=" + token + " HTTP/1.1").contains(token));
        assertEquals("POST /mcp HTTP/1.1", HttpServer.redactQueryToken("POST /mcp HTTP/1.1"));
        assertEquals("GET /api/odm_short HTTP/1.1", HttpServer.redactQueryToken("GET /api/odm_short HTTP/1.1"));
    }

    @Test public void mcpIsServedAfterTheHeadersAndBeforeTheBodyReadAndEverySessionTier() throws Exception {
        String server = read(SERVER);
        int handle = server.indexOf("private void handleClient(Socket client)");
        int headers = server.indexOf("while (!(line = head.readHeaderLine()).isEmpty())", handle);
        int mcp = server.indexOf("if (McpHttpHandler.isMcpRequestLine(requestLine)) {", handle);
        int body = server.indexOf("int contentLength = framing.contentLength();", handle);
        int ws = server.indexOf("if (isWebSocketUpgrade(wsPathOnly, websocketKey, upgradeHeader)) {", handle);
        int auth = server.indexOf("boolean authenticated =", handle);
        assertTrue(handle > 0 && headers > handle && mcp > headers && body > mcp && ws > body && auth > ws);
        String block = server.substring(mcp, body);
        assertTrue(block.contains("serveMcp("));
        assertTrue(block.contains("return;"));
        assertFalse(block.contains("AuthMiddleware"));
    }

    @Test public void theAgentIsBoundAsARemoteCallerWithoutASession() throws Exception {
        String server = read(SERVER);
        int start = server.indexOf("private void serveMcp(");
        int end = server.indexOf("static boolean mcpCallerBound()", start);
        assertTrue(start > 0 && end > start);
        String serve = server.substring(start, end);
        assertTrue(serve.contains("new CallerContext(true, null, null, loopback, agentHost, null,"));
        assertTrue(serve.contains("agentCaller.agent = true;"));
        assertTrue(serve.contains("CALLER.set(agentCaller);"));
        assertFalse(serve.contains("AuthMiddleware"));
        assertFalse(serve.contains("cookieHeader"));

        int route = server.indexOf("public McpInternalApi.Response mcpRoute(");
        String mcpRoute = server.substring(route, server.indexOf("return McpInternalApi.Response.parse(", route));
        int bound = mcpRoute.indexOf("if (!mcpCallerBound())");
        int denied = mcpRoute.indexOf("McpInternalApi.hardRefusal(");
        int routed = mcpRoute.indexOf("routeToHandlers(");
        assertTrue(bound > 0 && denied > bound && routed > denied);
    }

    @Test public void aLargeMcpBodyIsNeverAdmittedBySessionCredentials() throws Exception {
        String server = read(SERVER);
        int decide = server.indexOf("private int decide() {");
        int guard = server.indexOf("if (McpHttpHandler.PATH.equals(pathOnly)) {", decide);
        int ws = server.indexOf("if (isWebSocketUpgrade(pathOnly, websocketKey, upgradeHeader)) {", decide);
        int session = server.indexOf("AuthMiddleware.isShortcutAuthorized(method, pathOnly, authHeader)", decide);
        assertTrue(decide > 0 && guard > decide && ws > guard && session > guard);
        assertTrue(server.substring(guard, ws).contains("return REFUSED;"));
    }

    @Test public void museSettingsNeedASessionAndSameOriginChanges() throws Exception {
        String server = read(SERVER);
        int sessions = server.indexOf("boolean sessionsRequest =");
        int originCheck = server.indexOf("if (sessionsRequest && !method.equals(\"GET\")", sessions);
        assertTrue(sessions > 0 && originCheck > sessions);
        assertTrue(server.substring(sessions, originCheck)
                .contains("pathOnly.equals(\"/api/mcp\") || pathOnly.startsWith(\"/api/mcp/\")"));
        int strict = server.indexOf("? AuthMiddleware.checkJwtOnly(path, cookieHeader, authHeader, out)");
        int list = server.lastIndexOf("boolean authenticated =", strict);
        assertTrue(server.substring(list, strict).contains("|| sessionsRequest"));
        int routed = server.indexOf("return McpSettingsApiHandler.handle(method, path, body, out);");
        assertTrue(routed > strict);
        int allowStart = server.indexOf("AUTOMATION_ALLOWED_PREFIXES = {");
        assertFalse(server.substring(allowStart, server.indexOf("};", allowStart)).contains("/api/mcp"));
        assertNotNull(McpInternalApi.hardRefusal("GET", "/api/mcp/status"));
    }

    @Test public void theRouteHelperRefusesOffAnAgentsRequestThread() throws Exception {
        assertFalse(HttpServer.mcpCallerBound());
        McpInternalApi.Response refused = new HttpServer(8080).mcpRoute("GET", "/status", null);
        assertEquals(403, refused.status);
        assertFalse(refused.json().getBoolean("success"));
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
