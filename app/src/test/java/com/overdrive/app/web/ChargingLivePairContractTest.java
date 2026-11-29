package com.overdrive.app.web;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

public class ChargingLivePairContractTest {

    @Test
    public void overviewRenderFailuresDoNotUseLivePairCatch() throws IOException {
        String source = read("app/src/main/assets/web/shared/charging.js");
        int method = source.indexOf("_loadCurrentLivePair: function");
        assertTrue(method > 0);
        int renderTry = source.indexOf("overview render failed", method);
        assertTrue(renderTry > method);
        assertTrue(renderTry < source.indexOf("_failCloseLivePresentation", method));
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6; depth++) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
            if (current == null) break;
        }
        throw new IOException("Could not locate " + relativePath);
    }
}