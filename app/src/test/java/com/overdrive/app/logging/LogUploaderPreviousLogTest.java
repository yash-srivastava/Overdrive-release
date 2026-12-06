package com.overdrive.app.logging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** #1911: an upload after a daemon restart also carries the end of the previous log generation. */
public class LogUploaderPreviousLogTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static String lines(String prefix, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(prefix).append(' ').append(i).append('\n');
        return sb.toString();
    }

    @Test
    public void shortCurrentLogIsPrecededByThePreviousGeneration() throws Exception {
        File log = tmp.newFile("cam_daemon.log");
        Files.write(log.toPath(), lines("after-restart", 10).getBytes(StandardCharsets.UTF_8));
        Files.write(new File(log.getPath() + ".1").toPath(), lines("sentry", 5000).getBytes(StandardCharsets.UTF_8));
        String out = LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024);
        int marker = out.indexOf("----- previous log above (cam_daemon.log.1); current log below -----");
        assertTrue(marker > 0);
        assertTrue(out.substring(0, marker).contains("sentry 4999"));
        assertTrue(out.substring(marker).contains("after-restart 0"));
        assertTrue(out.endsWith("after-restart 9\n"));
        assertTrue(out.getBytes(StandardCharsets.UTF_8).length <= 64 * 1024);
    }

    @Test
    public void fullCurrentLogOrNoPreviousIsUnchanged() throws Exception {
        File log = tmp.newFile("acc.log");
        String big = lines("current", 8000);
        Files.write(log.toPath(), big.getBytes(StandardCharsets.UTF_8));
        Files.write(new File(log.getPath() + ".1").toPath(), lines("old", 100).getBytes(StandardCharsets.UTF_8));
        assertEquals(LogUploader.readTail(log.getPath(), 64 * 1024),
                LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024));

        File alone = tmp.newFile("alone.log");
        Files.write(alone.toPath(), lines("only", 3).getBytes(StandardCharsets.UTF_8));
        assertEquals(LogUploader.readTail(alone.getPath(), 64 * 1024),
                LogUploader.readTailWithPrevious(alone.getPath(), 64 * 1024));
    }
}
