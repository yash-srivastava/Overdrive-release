package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * Debug write routes need POST or a bearer token, so the debug handlers must take POST: before,
 * they answered every non-GET with 405 and a signed-in page or tool had no way to write at all.
 * The cabin recorder (api=record) writes nothing and stays reachable by a plain GET.
 */
public class DebugWriteMethodTest {

    @Test
    public void debugRoutesTakeGetAndPostOnly() {
        assertTrue(DebugActuationGate.allowsMethod("GET"));
        assertTrue(DebugActuationGate.allowsMethod("POST"));
        assertFalse(DebugActuationGate.allowsMethod("PUT"));
        assertFalse(DebugActuationGate.allowsMethod("DELETE"));
        assertFalse(DebugActuationGate.allowsMethod(null));
    }

    @Test
    public void everyDebugHandlerUsesTheSharedMethodRule() throws Exception {
        for (String handler : new String[] {"LightDebugApiHandler", "SeatDebugApiHandler",
                "CarPropertyDebugApiHandler", "AutoServiceDebugApiHandler"}) {
            String src = read("app/src/main/java/com/overdrive/app/server/" + handler + ".java");
            assertTrue(handler, src.contains("if (!DebugActuationGate.allowsMethod(method)) {"));
            assertFalse(handler, src.contains("if (!\"GET\".equals(method)) {"));
        }
    }

    @Test
    public void theCabinRecorderStaysReachableByGet() {
        assertFalse(HttpServer.isNavigableWrite("GET", "/api/debug/light/cabin?api=record", null));
        assertTrue(HttpServer.isNavigableWrite("GET", "/api/debug/light/cabin?api=on", null));
        assertTrue(HttpServer.isNavigableWrite("GET", "/api/debug/light/cabin", null));
        assertTrue(HttpServer.isNavigableWrite("GET", "/api/debug/light/fire?api=record", null));
    }

    @Test
    public void aRepeatedApiParameterIsReadTheWayTheHandlerReadsIt() {
        // The handler keeps the last value, so this one writes and must not pass as a recorder GET.
        assertTrue(HttpServer.isNavigableWrite("GET", "/api/debug/light/cabin?api=record&api=on", null));
        assertFalse(HttpServer.isNavigableWrite("GET", "/api/debug/light/cabin?api=on&api=record", null));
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
