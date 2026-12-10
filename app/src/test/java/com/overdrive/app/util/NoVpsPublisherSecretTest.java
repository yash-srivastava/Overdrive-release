package com.overdrive.app.util;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * The legacy VPS relay's publisher credential and address stay out of the public sources: the
 * relay is gone from the app, and its shared publisher password was rotated out of public code.
 */
public class NoVpsPublisherSecretTest {

    @Test public void publicSourcesNameNoPublisherPasswordOrRelayAddress() throws IOException {
        Path root = Paths.get(System.getProperty("user.dir"));
        Path main = root.resolve("src/main/java");
        if (!Files.exists(main)) main = root.resolve("app/src/main/java");
        List<String> hits = new ArrayList<>();
        try (Stream<Path> files = Files.walk(main)) {
            files.filter(p -> p.toString().endsWith(".kt") || p.toString().endsWith(".java")).forEach(p -> {
                try {
                    String text = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                    if (text.contains("PUBLISHER_PASSWORD") || text.contains("35.211.235.83")) hits.add(p.toString());
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
        assertTrue("publisher credential or relay address in " + hits, hits.isEmpty());
    }
}
