package com.overdrive.app.storage;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

public class StorageEncoderProbeSafetyContractTest {

    @Test
    public void encoderWritingProbeFailsClosedOnException() throws IOException {
        String source = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        int method = source.indexOf("private boolean isEncoderWriting()");
        assertTrue(method > 0);
        int catchPos = source.indexOf("catch (Exception e)", method);
        assertTrue(catchPos > method);
        String afterCatch = source.substring(catchPos, catchPos + 380);
        assertTrue(afterCatch.contains("return true"));
    }

    @Test
    public void exclusiveEventTriggerSetsRecordingActive() throws IOException {
        String source = read(
                "app/src/main/java/com/overdrive/app/surveillance/GpuMosaicRecorder.java");
        int method = source.indexOf("TriggerResult triggerEventRecordingExclusive");
        assertTrue(method > 0);
        int started = source.indexOf("return TriggerResult.STARTED", method);
        assertTrue(started > method);
        String lead = source.substring(method, started);
        assertTrue(lead.contains("setRecordingActive(true)"));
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