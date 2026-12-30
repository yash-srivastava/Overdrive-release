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

        File nearlyFull = tmp.newFile("nearly.log");
        Files.write(nearlyFull.toPath(), lines("current", 4000).getBytes(StandardCharsets.UTF_8)); // 50 of 64 KB
        Files.write(new File(nearlyFull.getPath() + ".1").toPath(), lines("old", 100).getBytes(StandardCharsets.UTF_8));
        assertEquals(LogUploader.readTail(nearlyFull.getPath(), 64 * 1024),
                LogUploader.readTailWithPrevious(nearlyFull.getPath(), 64 * 1024));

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
        gzip(partial, lines("plain", 100)); // done, and its original not yet deleted
        assertEquals(out, LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024));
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

    /** An archive of {@code log}'s daemon, last written {@code hoursAgo}. */
    private File archive(File log, String stamp, double hoursAgo, String text) throws Exception {
        File dir = new File(tmp.getRoot(), "logs");
        if (!dir.isDirectory()) assertTrue(dir.mkdir());
        String name = log.getName().replace(".log", "") + "-" + stamp + ".log.gz";
        File f = new File(dir, name);
        gzip(f, text);
        assertTrue(f.setLastModified(System.currentTimeMillis() - (long) (hoursAgo * 3_600_000L)));
        return f;
    }

    /** #2807: the night a car died was two restarts back, with room for five more like it. */
    @Test
    public void olderRunsFollowWhileThereIsRoom() throws Exception {
        File log = tmp.newFile("acc_sentry_daemon.log");
        Files.write(log.toPath(), lines("now", 10).getBytes(StandardCharsets.UTF_8));
        archive(log, "20261228-163021", 2, lines("noon", 10));
        archive(log, "20261228-152334", 9, lines("night", 10));
        archive(log, "20261227-122600", 30, lines("day-before", 10));
        String out = LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024);
        assertEquals(lines("day-before", 10)
                + "----- previous log above (acc_sentry_daemon-20261227-122600.log.gz); next log below -----\n"
                + lines("night", 10)
                + "----- previous log above (acc_sentry_daemon-20261228-152334.log.gz); next log below -----\n"
                + lines("noon", 10)
                + "----- previous log above (acc_sentry_daemon-20261228-163021.log.gz); current log below -----\n"
                + lines("now", 10), out);
    }

    @Test
    public void theOldestThatFitsIsCutAtItsStart() throws Exception {
        File log = tmp.newFile("acc_sentry_daemon.log");
        Files.write(log.toPath(), lines("now", 10).getBytes(StandardCharsets.UTF_8));
        archive(log, "20261228-163021", 2, lines("noon", 1000));
        archive(log, "20261228-152334", 9, lines("night", 9000));
        archive(log, "20261227-122600", 30, lines("day-before", 10));
        String out = LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024);
        assertTrue(out.getBytes(StandardCharsets.UTF_8).length <= 64 * 1024);
        assertTrue(out.startsWith("night ") && !out.contains("night 0\n") && out.contains("night 8999\n"));
        assertTrue(out.contains("noon 0\n") && out.endsWith("now 9\n"));
        assertTrue("no room for it", !out.contains("day-before"));
    }

    @Test
    public void oneThatCannotBeReadDoesNotHideTheOlderOnes() throws Exception {
        File log = tmp.newFile("acc_sentry_daemon.log");
        Files.write(log.toPath(), lines("now", 3).getBytes(StandardCharsets.UTF_8));
        File broken = archive(log, "20261228-163021", 2, "x");
        Files.write(broken.toPath(), new byte[] {1, 2, 3, 4});
        assertTrue(broken.setLastModified(System.currentTimeMillis() - 7_200_000L));
        archive(log, "20261228-152334", 9, lines("night", 3));
        assertEquals(lines("night", 3) + "----- previous log above (acc_sentry_daemon-20261228-152334.log.gz); current log below -----\n"
                + lines("now", 3), LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024));
    }

    @Test
    public void ofVeryManyShortRunsOnlyTheNewestAreRead() throws Exception {
        File log = tmp.newFile("acc_sentry_daemon.log");
        Files.write(log.toPath(), lines("now", 3).getBytes(StandardCharsets.UTF_8));
        int runs = LogUploader.MAX_PREVIOUS_LOGS + 5;
        for (int i = 0; i < runs; i++) archive(log, String.format("20261228-%06d", i), i + 1, "run-" + i + "\n");
        String out = LogUploader.readTailWithPrevious(log.getPath(), 64 * 1024);
        assertTrue(out.contains("run-0\n") && out.contains("run-" + (LogUploader.MAX_PREVIOUS_LOGS - 1) + "\n"));
        assertTrue(!out.contains("run-" + LogUploader.MAX_PREVIOUS_LOGS + "\n"));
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
