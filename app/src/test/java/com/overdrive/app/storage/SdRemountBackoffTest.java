package com.overdrive.app.storage;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** #842: once the SD card has left the bus, the watchdog stops remounting every 15 s. */
public class SdRemountBackoffTest {

    @Test
    public void presentCardIsAlwaysRetried() {
        for (int n = 1; n <= 60; n++) assertTrue(StorageManager.shouldAttemptSdRemount(n, true));
    }

    @Test
    public void absentCardIsRetriedEagerlyThenEveryTwentyTicks() {
        for (int n = 1; n <= StorageManager.SD_REMOUNT_EAGER_ATTEMPTS; n++) {
            assertTrue("eager " + n, StorageManager.shouldAttemptSdRemount(n, false));
        }
        assertFalse(StorageManager.shouldAttemptSdRemount(5, false));
        assertFalse(StorageManager.shouldAttemptSdRemount(19, false));
        assertTrue(StorageManager.shouldAttemptSdRemount(20, false));
        assertFalse(StorageManager.shouldAttemptSdRemount(21, false));
        assertTrue(StorageManager.shouldAttemptSdRemount(40, false));
    }

    @Test
    public void watchdogGuardsTheRemountCall() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        assertTrue(src.contains("if (!shouldAttemptSdRemount(sdWatchdogConsecutiveFailures, sdPhysicallyPresent)) {"));
        assertTrue(src.contains("} else if (ensureSdCardMounted(true, true)) {"));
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
