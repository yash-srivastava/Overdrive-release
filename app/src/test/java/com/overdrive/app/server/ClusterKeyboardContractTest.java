package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/** The cluster keyboard's wiring: the display it reads, how its service is turned on, and the Settings fallback. */
public class ClusterKeyboardContractTest {

    private static final String HANDLER =
            "app/src/main/java/com/overdrive/app/server/ClusterAppToolsApiHandler.java";

    /** A hosted cast (every Sealion 7 app cast) runs on its content display, not on the panel that shows it. */
    @Test
    public void theKeyboardSessionNamesTheDisplayHoldingTheAppsWindows() throws IOException {
        String snapshot = block(read(HANDLER), "public static JSONObject sessionSnapshot()");
        assertTrue(snapshot.contains("DiLink5ClusterCast.currentContentDisplayId()"));
        assertFalse(snapshot.contains("currentTargetDisplayId()"));
    }

    /** From {@code start} through the brace that closes the first one it opens. */
    static String block(String source, String start) {
        int at = source.indexOf(start);
        assertTrue("missing " + start, at >= 0);
        int open = source.indexOf('{', at);
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return source.substring(at, i + 1);
        }
        throw new AssertionError("unclosed " + start);
    }

    static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate repository file: " + relativePath);
    }
}
