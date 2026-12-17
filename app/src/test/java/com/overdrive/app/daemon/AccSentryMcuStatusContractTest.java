package com.overdrive.app.daemon;

import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

public class AccSentryMcuStatusContractTest {

    @Test
    public void successfulMcuReadsUpdateTheLastKnownDiagnosticStatus()
            throws Exception {
        String source = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        int start = source.indexOf("private static int getMcuStatus()");
        int end = source.indexOf("private static boolean wakeUpMcu()", start);
        assertTrue(start >= 0);
        assertTrue(end > start);

        String getter = source.substring(start, end);
        assertTrue(getter.contains("int status = device.getMcuStatus();"));
        assertTrue(getter.contains("if (status != -1)"));
        assertTrue(getter.contains("lastMcuStatus = status;"));
        assertTrue(getter.contains("return status;"));
    }

    @Test
    public void lastKnownStatusIsVisibleToTheStatusMonitor() throws Exception {
        String source = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        assertTrue(source.contains(
                "private static volatile int lastMcuStatus = -1;"));
    }

    private static String readRepositoryFile(String relativePath)
            throws Exception {
        Path current = Paths.get(System.getProperty("user.dir"))
                .toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(
                        Files.readAllBytes(candidate),
                        StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
