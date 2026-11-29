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
        String block = source.substring(method, method + 500);
        assertTrue(block.contains("catch (Exception e)"));
        int catchPos = block.indexOf("catch (Exception e)");
        String afterCatch = block.substring(catchPos, Math.min(block.length(), catchPos + 200));
        assertTrue(afterCatch.contains("return true"));
    }

    @Test
    public void exclusiveEventTriggerSetsRecordingActive() throws IOException {
        String source = read(
                "app/src/main/java/com/overdrive/app/surveillance/GpuMosaicRecorder.java");
        int method = source.indexOf("triggerEventRecordingExclusive");
        assertTrue(method > 0);
        String block = source.substring(method, method + 4500);
        int started = block.indexOf("return TriggerResult.STARTED");
        assertTrue(started > 0);
        String lead = block.substring(0, started);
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