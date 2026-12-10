package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * The raw ADAS CAN capture route: status reads follow the other debug routes, while starting or stopping a capture
 * (which writes to the scratch root and, in debug builds, the shared CAN receive table) needs a real session and a
 * same-site origin, loopback callers included.
 */
public class AdasCanCaptureRouteContractTest {
    private static final String PATH = AdasDebugApiHandler.CAN_CAPTURE_PATH;

    @Test
    public void writesAreDeniedWithoutAValidSessionEvenOnLoopback() throws Exception {
        // Token verification itself needs the daemon's AuthManager state, which a JVM test does not have.
        ByteArrayOutputStream none = new ByteArrayOutputStream();
        assertFalse(AuthMiddleware.checkJwtOnly(PATH, null, null, none));
        assertTrue(none.toString("UTF-8").contains("401 Unauthorized"));
        ByteArrayOutputStream empty = new ByteArrayOutputStream();
        assertFalse(AuthMiddleware.checkJwtOnly(PATH, "byd_session=", "", empty));
        assertTrue(empty.toString("UTF-8").contains("401 Unauthorized"));

        // A status read keeps the same-device tier every other debug route has: OverDrive's own app.
        InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 54321);
        OverDriveApps.setPackagesForTest(new LoopbackPeerAuthTest.FakePackages());
        try {
            assertTrue(AuthMiddleware.checkAuth(PATH, null, null, new ByteArrayOutputStream(), loopback, false,
                    null, 8080, "127.0.0.1:8080", () -> LoopbackPeerAuthTest.MAIN_APP));
            assertFalse(AuthMiddleware.checkAuth(PATH, null, null, new ByteArrayOutputStream(), loopback, false,
                    null, 8080, "127.0.0.1:8080", () -> OverDriveApps.SHELL_UID));
        } finally {
            OverDriveApps.setPackagesForTest(null);
        }
    }

    @Test
    public void theServerSendsCaptureWritesThroughTheSessionOnlyCheckAndTheOriginCheck() throws Exception {
        String server = read("src/main/java/com/overdrive/app/server/HttpServer.java");
        assertTrue(server.contains("boolean adasCaptureWrite = pathOnly.equals(AdasDebugApiHandler.CAN_CAPTURE_PATH)\n"
                + "                    && !method.equals(\"GET\") && !method.equals(\"OPTIONS\");"));
        assertTrue(server.contains("if (adasCaptureWrite\n"
                + "                    && !GenAiRequestSecurity.isAllowedOrigin(originHeader, hostHeader, forwardedHostHeader)) {"));
        int strict = server.indexOf("? AuthMiddleware.checkJwtOnly(path, cookieHeader, authHeader, out)");
        int list = server.lastIndexOf("boolean authenticated =", strict);
        assertTrue(strict > 0 && list > 0);
        assertTrue(server.substring(list, strict).contains("|| adasCaptureWrite"));
        // The origin check runs before authentication, and automations can never reach a debug route.
        assertTrue(server.indexOf("if (adasCaptureWrite\n") < list);
        int allowStart = server.indexOf("AUTOMATION_ALLOWED_PREFIXES = {");
        assertFalse(server.substring(allowStart, server.indexOf("};", allowStart)).contains("/api/debug"));

        String handler = read("src/main/java/com/overdrive/app/server/AdasDebugApiHandler.java");
        assertTrue(handler.contains("HttpResponse.sendJsonNoCors(out, response.status, response.json);"));
    }

    private static String read(String moduleRelative) throws Exception {
        Path here = Paths.get("").toAbsolutePath();
        Path path = Files.exists(here.resolve(moduleRelative)) ? here.resolve(moduleRelative) : here.resolve("app").resolve(moduleRelative);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
