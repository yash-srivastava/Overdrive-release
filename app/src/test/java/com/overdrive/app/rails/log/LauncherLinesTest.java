package com.overdrive.app.rails.log;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.log.LogContract;

import org.junit.Test;

/** lv2-log: what core does to the OverDrive Launcher's lines before they go into the daemon log. */
public class LauncherLinesTest {

    @Test
    public void eachLineKeepsItsLevel() {
        assertEquals(DaemonLogger.Level.ERROR, LauncherLines.levelOf("E/LauncherCrash: boom"));
        assertEquals(DaemonLogger.Level.WARN, LauncherLines.levelOf("W/LauncherPhoto: photo import failed"));
        assertEquals(DaemonLogger.Level.INFO, LauncherLines.levelOf("I/LauncherShell: home mode park -> drive"));
        // No level letter, or one the contract doesn't send: plain info.
        assertEquals(DaemonLogger.Level.INFO, LauncherLines.levelOf("D/LauncherPanes: stroke"));
        assertEquals(DaemonLogger.Level.INFO, LauncherLines.levelOf("Warning without a letter"));
        assertEquals(DaemonLogger.Level.INFO, LauncherLines.levelOf("W"));
        assertEquals(0, LogContract.levelOf(null));
    }

    @Test
    public void aCleanShortLineIsWrittenAsItCame() {
        String line = "W/LauncherBar: bar0 lost its surface";
        assertSame(line, LauncherLines.oneLine(line));
    }

    @Test
    public void lineBreaksCannotForgeAnotherTagsLine() {
        String forged = "I/LauncherPhoto: ok\nCameraDaemon: [2026-12-05 10:00:00.000] Recording stopped\r\u2028x\u0000";
        String out = LauncherLines.oneLine(forged);
        assertFalse(out.contains("\n"));
        assertFalse(out.contains("\r"));
        assertFalse(out.contains("\u2028"));
        assertFalse(out.contains("\u0000"));
        assertEquals(forged.length(), out.length());
        assertEquals("I/LauncherPhoto: ok CameraDaemon:", out.substring(0, 33));
    }

    @Test
    public void longLinesAreCutAtTheContractsLimitAndNeverMidPair() {
        StringBuilder b = new StringBuilder("I/LauncherShell: ");
        while (b.length() < 2 * LogContract.MAX_LINE_CHARS) b.append('x');
        assertEquals(LogContract.MAX_LINE_CHARS, LauncherLines.oneLine(b.toString()).length());

        // An emoji (a surrogate pair) straddling the limit goes whole.
        StringBuilder e = new StringBuilder();
        while (e.length() < LogContract.MAX_LINE_CHARS - 1) e.append('y');
        e.append("🚗 more");
        String cut = LauncherLines.oneLine(e.toString());
        assertEquals(LogContract.MAX_LINE_CHARS - 1, cut.length());
        assertFalse(Character.isHighSurrogate(cut.charAt(cut.length() - 1)));
    }

    @Test
    public void coreWritesAtMostItsOwnCeilingAMinuteAndSaysHowManyItDropped() {
        LauncherLines.MinuteCap cap = new LauncherLines.MinuteCap(300, 60_000L);
        assertEquals(0, cap.roll(1_000L));
        assertEquals(64, cap.take(64));
        assertEquals(0, cap.roll(2_000L));
        assertEquals(64, cap.take(64));
        assertEquals(64, cap.take(64));
        assertEquals(64, cap.take(64));
        assertEquals(44, cap.take(64)); // 300 written
        assertEquals(0, cap.take(64));
        assertEquals(0, cap.roll(60_999L)); // the minute has not ended
        assertEquals(84, cap.roll(61_000L)); // it ended: 20 + 64 dropped
        assertEquals(64, cap.take(64));
        assertEquals(0, cap.roll(200_000L));
    }
}
