package com.overdrive.app.streaming;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * The legacy live-view stream server (8887) listens on loopback only and keeps its session
 * check; nothing in the tree connects to it from another device.
 */
public class WebSocketStreamServerBindTest {

    @Test public void listensOnLoopbackAndStillRequiresASession() throws Exception {
        String server = read("app/src/main/java/com/overdrive/app/streaming/WebSocketStreamServer.java");
        assertTrue(server.contains(
                "super(new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), PORT));"));
        assertFalse(server.contains("super(new InetSocketAddress(PORT));"));
        assertTrue(server.contains("if (!com.overdrive.app.server.AuthMiddleware.hasValidJwt(cookie, auth)) {"));
    }

    @Test public void thePagesUseTheAuthenticatedSocketOnTheDashboardPort() throws Exception {
        for (String page : new String[] {"app/src/main/assets/web/shared/stream.js",
                "app/src/main/assets/web/local/live-view.html"}) {
            String text = read(page);
            assertFalse(page, text.contains(":8887/") || text.contains(":8887'") || text.contains(":8887\""));
        }
    }

    private static String read(String relative) throws Exception {
        Path path = Paths.get(System.getProperty("user.dir"), relative);
        if (!Files.exists(path)) {
            path = Paths.get(System.getProperty("user.dir")).getParent().resolve(relative);
        }
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
