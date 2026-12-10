package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * A feature's phone control, {@code /api/feature/<name>}: no route at all while nothing is registered; a 401 without a
 * session token, from the car itself too (no loopback or app pass); changes only from this site's pages; never
 * reachable by automations; and a registered handler hears exactly the authenticated request.
 */
public class FeatureControlsAuthTest {
    private static final String PATH = FeatureControls.PREFIX + "test-feature";

    @After
    public void unregister() {
        FeatureControls.unregister("test-feature");
        OverDriveApps.setPackagesForTest(null);
    }

    @Test
    public void withoutASessionTokenItIs401EvenFromTheCarsOwnApp() throws Exception {
        FeatureControls.register("test-feature", (m, q, b) -> FeatureControls.Reply.ok(new JSONObject()));
        // (A three-part token would need the daemon's signing secret, which a JVM test does not have.)
        for (String auth : new String[] {null, "", "Bearer ", "Bearer forged", "Bearer abc.def", "abc.def.ghi"}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertFalse(String.valueOf(auth), AuthMiddleware.checkJwtOnly(PATH, null, auth, out));
            String reply = out.toString("UTF-8");
            assertTrue(reply, reply.startsWith("HTTP/1.1 401"));
            assertTrue(reply, reply.contains("\"error\":\"Unauthorized\""));
        }
        ByteArrayOutputStream cookie = new ByteArrayOutputStream();
        assertFalse(AuthMiddleware.checkJwtOnly(PATH, "byd_session=forged", null, cookie));
        assertTrue(cookie.toString("UTF-8").startsWith("HTTP/1.1 401"));
        // The loopback tier that lets OverDrive's own app in without a token is not this check: the server never
        // uses it for these routes (below), though that tier would admit the app.
        OverDriveApps.setPackagesForTest(new LoopbackPeerAuthTest.FakePackages());
        InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 50123);
        assertTrue(AuthMiddleware.checkAuth(PATH, null, null, new ByteArrayOutputStream(), loopback, false,
                null, 8080, "127.0.0.1:8080", () -> LoopbackPeerAuthTest.MAIN_APP));
        assertFalse(AuthMiddleware.isPublicPath(PATH));
    }

    @Test
    public void theServerSendsTheseRoutesThroughTheSessionOnlyCheck() throws Exception {
        String server = read("src/main/java/com/overdrive/app/server/HttpServer.java");
        assertTrue(server.contains("boolean featureRequest = FeatureControls.matches(pathOnly);"));
        int strict = server.indexOf("? AuthMiddleware.checkJwtOnly(path, cookieHeader, authHeader, out)");
        int list = server.lastIndexOf("boolean authenticated =", strict);
        assertTrue(strict > 0 && list > 0);
        assertTrue(server.substring(list, strict).contains("|| featureRequest"));
        // Changes only from this site's own pages, checked before authentication.
        int origin = server.indexOf("if (featureRequest && !method.equals(\"GET\") && !method.equals(\"OPTIONS\")\n"
                + "                    && !GenAiRequestSecurity.isAllowedOrigin(originHeader, hostHeader, forwardedHostHeader)) {");
        assertTrue(origin > 0 && origin < list);
        // Routed only after authentication, and never on the automations' in-process allowlist.
        int routed = server.indexOf("return FeatureControls.handle(method, path, body, out);");
        assertTrue(routed > strict);
        int allowStart = server.indexOf("AUTOMATION_ALLOWED_PREFIXES = {");
        int allowEnd = server.indexOf("};", allowStart);
        assertFalse(server.substring(allowStart, allowEnd).contains("/api/feature"));
        assertFalse(server.contains("PUBLIC_PREFIXES.add(\"/api/feature"));
    }

    @Test
    public void withNothingRegisteredThereIsNoRoute() throws Exception {
        for (String method : new String[] {"GET", "POST", "PUT", "DELETE"}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertFalse(FeatureControls.handle(method, PATH, "{}", out));
            assertEquals("nothing written: the server's 404 follows", 0, out.size());
        }
        FeatureControls.register("test-feature", (m, q, b) -> FeatureControls.Reply.ok(new JSONObject()));
        FeatureControls.unregister("test-feature");
        assertFalse(FeatureControls.handle("GET", PATH, null, new ByteArrayOutputStream()));
    }

    @Test
    public void aRegisteredHandlerHearsTheRequest() throws Exception {
        List<String> heard = new ArrayList<>();
        FeatureControls.register("test-feature", (method, query, body) -> {
            heard.add(method + " " + query + " " + body);
            return FeatureControls.Reply.ok(new JSONObject().put("state", "on"));
        });
        ByteArrayOutputStream get = new ByteArrayOutputStream();
        assertTrue(FeatureControls.handle("GET", PATH + "?x=1", null, get));
        String reply = get.toString("UTF-8");
        assertTrue(reply, reply.startsWith("HTTP/1.1 200"));
        assertTrue(reply, reply.contains("{\"state\":\"on\"}"));
        assertTrue(FeatureControls.handle("POST", PATH, "{\"set\":\"on\"}", new ByteArrayOutputStream()));
        assertEquals(List.of("GET x=1 null", "POST null {\"set\":\"on\"}"), heard);

        ByteArrayOutputStream put = new ByteArrayOutputStream();
        assertTrue(FeatureControls.handle("PUT", PATH, "{}", put));
        assertTrue(put.toString("UTF-8").startsWith("HTTP/1.1 405"));
        ByteArrayOutputStream big = new ByteArrayOutputStream();
        assertTrue(FeatureControls.handle("POST", PATH, "x".repeat(FeatureControls.MAX_BODY + 1), big));
        assertTrue(big.toString("UTF-8").startsWith("HTTP/1.1 413"));
        assertEquals(2, heard.size());
    }

    @Test
    public void aFailingHandlerIsA500AndNamesAreChecked() throws Exception {
        FeatureControls.register("test-feature", (m, q, b) -> {
            throw new IllegalStateException("feature bug");
        });
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(FeatureControls.handle("GET", PATH, null, out));
        assertTrue(out.toString("UTF-8").startsWith("HTTP/1.1 500"));
        for (String bad : new String[] {"", "Mode", "../x", "a/b", "a b", null}) {
            assertFalse(String.valueOf(bad), FeatureControls.register(bad, (m, q, b) -> null));
        }
        assertFalse(FeatureControls.handle("GET", FeatureControls.PREFIX + "../test-feature", null,
                new ByteArrayOutputStream()));
        assertFalse(FeatureControls.handle("GET", FeatureControls.PREFIX + "test-feature/extra", null,
                new ByteArrayOutputStream()));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            for (Path candidate : new Path[] {current.resolve(relativePath), current.resolve("app").resolve(relativePath)}) {
                if (Files.isRegularFile(candidate)) {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
