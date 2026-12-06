package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** #1483: a Shortcut token reaches only the exact climate routes; management needs a session. */
public class ShortcutTokenRoutesTest {

    @Test
    public void onlyTheClimateRoutesAcceptAShortcutToken() {
        assertTrue(AuthMiddleware.isShortcutClimateRoute("POST", "/api/vehicle/climate-preset"));
        assertTrue(AuthMiddleware.isShortcutClimateRoute("POST", "/api/vehicle/climate"));
        assertFalse(AuthMiddleware.isShortcutClimateRoute("GET", "/api/vehicle/climate"));
        assertFalse(AuthMiddleware.isShortcutClimateRoute("POST", "/api/vehicle/unlock"));
        assertFalse(AuthMiddleware.isShortcutClimateRoute("POST", "/api/vehicle/climate-schedule"));
        assertFalse(AuthMiddleware.isShortcutClimateRoute("POST", "/api/vehicle/climate/"));
        assertFalse(AuthMiddleware.isShortcutClimateRoute("POST", "/api/auth/shortcut-tokens"));
        assertFalse(AuthMiddleware.isShortcutClimateRoute(null, "/api/vehicle/climate"));
        // A token without the Bearer scheme, or none at all, never authorizes.
        assertFalse(AuthMiddleware.isShortcutAuthorized("POST", "/api/vehicle/climate", null));
        assertFalse(AuthMiddleware.isShortcutAuthorized("POST", "/api/vehicle/climate", "abc.def.ghi"));
        assertFalse(AuthMiddleware.isShortcutAuthorized("POST", "/api/vehicle/unlock", "Bearer abc.def.ghi"));
    }

    @Test
    public void wiringKeepsManagementBehindASessionAndStepUp() throws Exception {
        String server = read("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        assertTrue(server.contains("boolean shortcutAuthorized = AuthMiddleware.isShortcutAuthorized(method, pathOnly, authHeader);"));
        assertTrue(server.contains("|| pathOnly.equals(\"/api/auth/shortcut-tokens\")"));
        String api = read("app/src/main/java/com/overdrive/app/server/AuthApiHandler.java");
        assertTrue(api.contains("StepUpGate.requireWhenEnabled(\"shortcut\", \"Create a Shortcut token\", out)"));
        assertTrue(api.contains("StepUpGate.requireWhenEnabled(\"shortcut\", \"Revoke a Shortcut token\", out)"));
        String auth = read("app/src/main/java/com/overdrive/app/auth/AuthManager.java");
        assertTrue(auth.contains("if (!isSessionTokenType(ShortcutTokenCodec.typOf(jwt))) {"));
        String mw = read("app/src/main/java/com/overdrive/app/server/AuthMiddleware.java");
        assertFalse(mw.contains("PUBLIC_PATHS.add(\"/api/vehicle"));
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
