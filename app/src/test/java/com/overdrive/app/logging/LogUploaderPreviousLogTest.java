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

    private static void gzip(File out, String text) throws Exception {
        try (java.util.zip.GZIPOutputStream z = new java.util.zip.GZIPOutputStream(new java.io.FileOutputStream(out))) {
            z.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    public void archivedGzipOfThePreviousRunFillsAShortLog() throws Exception {
        File log = tmp.newFile("cam_daemon.log");
        Files.write(log.toPath(), lines("after-restart", 10).getBytes(StandardCharsets.UTF_8));
        File dir = new File(tmp.getRoot(), "logs");
        assertTrue(dir.mkdir());
        File older = new File(dir, "cam_daemon-20261209-031800.log.gz");
        gzip(older, lines("older-run", 50));
        assertTrue(older.setLastModified(System.currentTimeMillis() - 86_400_000L));
        File newest = new File(dir, "cam_daemon-20261210-210625.log.gz");
        gzip(newest, lines("onset", 20000));
        File other = new File(dir, "acc_sentry-20261210-210625.log.gz");
        gzip(other, lines("wrong-daemon", 10));
        String out = LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024);
        int marker = out.indexOf("----- previous log above (cam_daemon-20261210-210625.log.gz); current log below -----");
        assertTrue(out, marker > 0);
        assertTrue(out.substring(0, marker).contains("onset 19999"));
        assertTrue(!out.contains("older-run") && !out.contains("wrong-daemon"));
        assertTrue(out.endsWith("after-restart 9\n"));
        assertTrue(out.getBytes(StandardCharsets.UTF_8).length <= 64 * 1024);
    }

    @Test
    public void plainArchiveStillBeingCompressedWinsOverItsPartialGzip() throws Exception {
        File log = tmp.newFile("cam_daemon.log");
        Files.write(log.toPath(), lines("now", 3).getBytes(StandardCharsets.UTF_8));
        File dir = new File(tmp.getRoot(), "logs");
        assertTrue(dir.mkdir());
        File plain = new File(dir, "cam_daemon-20261210-210625.log");
        Files.write(plain.toPath(), lines("plain", 100).getBytes(StandardCharsets.UTF_8));
        File partial = new File(dir, "cam_daemon-20261210-210625.log.gz");
        Files.write(partial.toPath(), new byte[] {0x1f, (byte) 0x8b, 8, 0}); // truncated gzip
        String out = LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024);
        assertTrue(out.contains("(cam_daemon-20261210-210625.log); current log below"));
        assertTrue(out.contains("plain 99"));
    }

    @Test
    public void corruptGzipFallsBackToTheCurrentLog() throws Exception {
        File log = tmp.newFile("cam_daemon.log");
        Files.write(log.toPath(), lines("now", 3).getBytes(StandardCharsets.UTF_8));
        File dir = new File(tmp.getRoot(), "logs");
        assertTrue(dir.mkdir());
        Files.write(new File(dir, "cam_daemon-20261210-210625.log.gz").toPath(), new byte[] {1, 2, 3, 4});
        assertEquals(LogUploader.readTail(log.getPath(), 64 * 1024),
                LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024));
    }

    @Test
    public void newerRotatedFileBeatsAnOlderArchive() throws Exception {
        File log = tmp.newFile("cam_daemon.log");
        Files.write(log.toPath(), lines("now", 3).getBytes(StandardCharsets.UTF_8));
        File dir = new File(tmp.getRoot(), "logs");
        assertTrue(dir.mkdir());
        File arch = new File(dir, "cam_daemon-20261201-000000.log.gz");
        gzip(arch, lines("archived", 10));
        assertTrue(arch.setLastModified(System.currentTimeMillis() - 86_400_000L));
        File rotated = new File(log.getPath() + ".1");
        Files.write(rotated.toPath(), lines("rotated", 10).getBytes(StandardCharsets.UTF_8));
        String out = LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024);
        assertTrue(out.contains("(cam_daemon.log.1); current log below") && out.contains("rotated 9"));
    }
}
