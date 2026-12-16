package com.overdrive.app.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * #1911: a daemon that exits at once (singleton lock, "exited with code 1 ... attempt N" every
 * ~60 s) must not leave one near-empty .log.gz per retry. Logs under
 * {@link DaemonLauncher#LOG_ARCHIVE_MIN_BYTES} stay in place before a (re)start.
 */
public class DaemonLauncherLogArchiveGuardTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void guardArchivesOnlyFromTheMinimumSize() {
        assertEquals(4_096L, DaemonLauncher.LOG_ARCHIVE_MIN_BYTES);
        List<String> guard = DaemonLauncher.Companion.logRotateGuardLines();
        String text = String.join("\n", guard);
        assertTrue(text, text.contains("    if [ \"$LOG_SZ\" -ge 4096 ]; then"));
        assertFalse(text, text.contains("-gt 0 ]"));
        // The archive (and its >LOG_MAX_BYTES truncate fallback) sits inside that guard.
        int open = text.indexOf("-ge 4096 ]; then");
        assertTrue(text.indexOf("LOG_MOVED=") > open);
        assertTrue(text.indexOf("elif [ \"$LOG_SZ\" -gt " + DaemonLauncher.LOG_MAX_BYTES + " ]")
            > open);
    }

    @Test
    public void aNearEmptyLogIsLeftToBeAppendedTo() throws Exception {
        File log = runGuardOn(200);
        assertEquals(200L, log.length());
        File archives = new File(log.getParentFile(), "logs");
        String[] left = archives.list();
        assertTrue(left == null || left.length == 0);
    }

    @Test
    public void aLogAtTheMinimumIsStillArchived() throws Exception {
        File log = runGuardOn((int) DaemonLauncher.LOG_ARCHIVE_MIN_BYTES);
        File archives = new File(log.getParentFile(), "logs");
        String[] left = archives.list();
        if (!hasGzip()) {
            // Without gzip (API 28 toybox) only the >LOG_MAX_BYTES truncate runs, as before.
            assertEquals(DaemonLauncher.LOG_ARCHIVE_MIN_BYTES, log.length());
            return;
        }
        assertTrue(left != null && left.length == 1);
        String note = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
        assertTrue(note, note.contains("Last run's log moved to "));
        assertTrue(note, note.contains("(was 4096 bytes)"));
    }

    @Test
    public void aLogARunningDaemonHoldsOpenIsNotMoved() throws Exception {
        // #1911: a daemon started outside the loop holds the log; moving it would lose its run.
        File log = runGuardOn((int) DaemonLauncher.LOG_ARCHIVE_MIN_BYTES,
            "ls() { echo \"lrwx------ 1 shell shell 64 2026-12-15 16:54 1 -> $LOG_FILE\"; }");
        File archives = new File(log.getParentFile(), "logs");
        String[] left = archives.list();
        assertTrue(left == null || left.length == 0);
        String body = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
        assertTrue(body, body.startsWith("xxxx"));
        assertTrue(body, body.contains("Log still open by a running daemon; not archived"));
    }

    @Test
    public void aLogOnlyASiblingFileIsOpenOnIsStillArchived() throws Exception {
        Assume.assumeTrue(hasGzip());
        File log = runGuardOn((int) DaemonLauncher.LOG_ARCHIVE_MIN_BYTES,
            "ls() { echo \"lrwx------ 1 shell shell 64 2026-12-15 16:54 1 -> $LOG_FILE.1\"; }");
        String[] left = new File(log.getParentFile(), "logs").list();
        assertTrue(left != null && left.length == 1);
    }

    /** Runs the guard with a log of {@code size} bytes; returns the live log file. */
    private File runGuardOn(int size) throws Exception {
        return runGuardOn(size, null);
    }

    private File runGuardOn(int size, String prelude) throws Exception {
        Assume.assumeTrue("needs a POSIX sh", new File("/bin/sh").canExecute());
        File dir = tmp.newFolder("scratch");
        File log = new File(dir, "cam_daemon.log");
        byte[] body = new byte[size];
        java.util.Arrays.fill(body, (byte) 'x');
        Files.write(log.toPath(), body);
        List<String> script = new ArrayList<>();
        // A portable `stat -c%s FILE` (BSD stat has no -c).
        script.add("stat() { wc -c < \"$2\" | tr -d ' '; }");
        script.add("LOG_FILE=\"" + log.getAbsolutePath() + "\"");
        if (prelude != null) script.add(prelude);
        script.addAll(DaemonLauncher.Companion.logRotateGuardLines());
        script.add("wait");
        Process p = new ProcessBuilder("/bin/sh", "-c", String.join("\n", script))
            .redirectErrorStream(true).start();
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue());
        return log;
    }

    private static boolean hasGzip() throws Exception {
        Process p = new ProcessBuilder("/bin/sh", "-c", "command -v gzip >/dev/null 2>&1")
            .start();
        return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
    }
}
