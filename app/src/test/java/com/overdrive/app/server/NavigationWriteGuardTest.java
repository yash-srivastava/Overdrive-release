package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

/**
 * Camera start and stop, arming or disarming sentry and changing saved seat positions need POST,
 * or a bearer token for a GET.
 */
public class NavigationWriteGuardTest {

    private static final String[] WRITES = {
        "/api/surveillance/enable", "/api/surveillance/disable",
        "/api/positions/apply", "/api/positions/delete", "/api/positions/rename",
        "/api/positions/capture", "/api/positions/create", "/api/positions/save",
        "/api/positions/alias", "/api/positions/ambient-colour",
        "/api/stopall", "/api/stop/0", "/api/start/1", "/api/view/2",
        "/api/debug/light/fire", "/api/debug/light/fire-all", "/api/debug/light/cabin",
        "/api/debug/car-property/set", "/api/debug/autoservice/remote-control",
        "/api/debug/autoservice/sdk-remote-control", "/api/debug/seat/write",
    };

    @After
    public void restorePeers() {
        PeerUid.setTablesForTest((String[]) null);
        OverDriveApps.setPackagesForTest(null);
    }

    @Test
    public void aGetWithoutABearerTokenCannotWrite() {
        for (String path : WRITES) {
            for (String auth : new String[] {null, "", "Basic fakeTokenValue", "bearer fakeTokenValue"}) {
                assertTrue(path + " " + auth, HttpServer.isNavigableWrite("GET", path, auth));
            }
            assertTrue(path, HttpServer.isNavigableWrite("HEAD", path, null));
        }
    }

    @Test
    public void postsBearerScriptsAndReadsAreUnchanged() {
        for (String path : WRITES) {
            assertFalse(path, HttpServer.isNavigableWrite("POST", path, null));
            assertFalse(path, HttpServer.isNavigableWrite("GET", path, "Bearer fakeTokenValue"));
        }
        for (String read : new String[] {"/api/positions", "/api/positions/current", "/api/status",
                "/api/surveillance/status", "/api/surveillance/config", "/api/surveillance/camera-preview",
                "/api/debug/light/resolve", "/api/debug/autoservice/get-int", "/api/debug/seat/read"}) {
            assertFalse(read, HttpServer.isNavigableWrite("GET", read, null));
        }
    }

    @Test
    public void theServerRefusesThemAfterAuthAndBeforeRouting() throws Exception {
        String server = read("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        int auth = server.indexOf("if (!authenticated) {");
        int guard = server.indexOf("if (isNavigableWrite(method, pathOnly, authHeader)) {", auth);
        int route = server.indexOf("routeToHandlers(method, path, body, rangeHeader", auth);
        assertTrue(auth > 0 && guard > auth && route > guard);
        assertTrue(server.substring(guard, route).contains("HttpResponse.sendJson(out, 405,"));
        JSONObject en = new JSONObject(read("app/src/main/assets/server-i18n/en.json"));
        assertTrue(en.getJSONObject("errors").getString("post_required").length() > 0);
    }

    @Test
    public void anAdmittedGetWithACookieGets405AndNeverReachesTheRoute() throws Exception {
        // A JVM test cannot sign a session token; OverDrive's own app over loopback is admitted without one.
        HttpServerPreAuthBodyTest.peerOwnedBy(LoopbackPeerAuthTest.MAIN_APP);
        for (String path : new String[] {"/api/surveillance/disable", "/api/positions/apply", "/api/stopall"}) {
            String reply = HttpServerPreAuthBodyTest.serve(new HttpServerPreAuthBodyTest.Wire("GET " + path
                    + " HTTP/1.1\r\nHost: 127.0.0.1:8080\r\nCookie: byd_session=not-a-jwt\r\n\r\n", 0),
                    "127.0.0.1").reply();
            assertTrue(reply, reply.startsWith("HTTP/1.1 405 "));
            assertTrue(reply, reply.contains(Messages.get("errors.post_required")));
        }
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
