package com.overdrive.app.surveillance;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * Thumbnail crops of parked motion that never became a recording used to stay in the heap
 * through the whole drive (only stopRecording or the next arm cleared them). A disarm now
 * clears them after the stop has drained and published its own.
 */
public class DisarmThumbnailReleaseTest {

    private static final String ENGINE =
            "app/src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java";

    @Test
    public void smartDisarmClearsTheThumbnailsAfterTheStop() throws IOException {
        String src = read();
        int start = src.indexOf("private void disableLocked() {");
        int end = src.indexOf("public boolean isActive() {", start);
        assertTrue(start >= 0 && end > start);
        String disable = src.substring(start, end);
        int stop = disable.indexOf("stopRecording();");
        int clear = disable.indexOf("if (thumbs != null) thumbs.resetForDisarm();");
        assertTrue("disarm must stop the recording first", stop >= 0);
        assertTrue("disarm must clear the thumbnail buffer after the stop", clear > stop);
    }

    private static String read() throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(ENGINE);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(ENGINE.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + ENGINE);
    }
}
