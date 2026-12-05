package com.overdrive.app.logging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import org.junit.Test;

public class LogFloodGateTest {

    private static LogFloodGate gate() {
        return new LogFloodGate(60_000L, 30_000L, 8);
    }

    @Test
    public void firstEventOfEachKeyLogs() {
        LogFloodGate g = gate();
        assertTrue(g.offer("3", "", 0L).log);
        assertTrue(g.offer("5", "", 50L).log);
        assertFalse(g.offer("3", "", 100L).log);
        assertFalse(g.offer("5", "", 150L).log);
    }

    @Test
    public void valueChangeAlwaysLogs() {
        LogFloodGate g = gate();
        assertTrue(g.offer("id=7", " int=1", 0L).log);
        assertFalse(g.offer("id=7", " int=1", 100L).log);
        assertTrue(g.offer("id=7", " int=2", 200L).log);
        assertFalse(g.offer("id=7", " int=2", 300L).log);
        assertTrue(g.offer("id=7", " int=1", 400L).log);
    }

    @Test
    public void firstEventAfterAQuietGapLogsSoEachBurstStartIsVisible() {
        LogFloodGate g = gate();
        assertTrue(g.offer("3", "", 0L).log);
        assertFalse(g.offer("3", "", 29_999L).log);
        assertTrue(g.offer("3", "", 29_999L + 30_000L).log);
    }

    @Test
    public void aBackwardClockLogsRatherThanHides() {
        LogFloodGate g = gate();
        g.offer("3", "", 10_000L);
        assertTrue(g.offer("3", "", 5_000L).log);
    }

    @Test
    public void tenPerSecondFloodBecomesOneSummaryPerMinute() {
        LogFloodGate g = gate();
        int lines = 0;
        int summaries = 0;
        int counted = 0;
        for (long t = 0; t < 600_000L; t += 100L) {
            String key = (t / 100L) % 2 == 0 ? "3" : "5";
            LogFloodGate.Verdict v = g.offer(key, "", t);
            if (v.log) lines++;
            if (v.summary != null) {
                summaries++;
                counted += sum(v.summary);
            }
        }
        assertEquals(2, lines);
        assertEquals(9, summaries);
        // 6000 events, 2 logged, the rest either summarised or still pending in the window.
        assertTrue(counted > 5_000 && counted < 5_998);
    }

    @Test
    public void summaryNamesEachKeyWithItsCountAndThenResets() {
        LogFloodGate g = gate();
        g.offer("3", "", 0L);
        g.offer("5", "", 0L);
        for (int i = 1; i <= 4; i++) g.offer("3", "", i * 10L);
        g.offer("5", "", 50L);
        LogFloodGate.Verdict v = g.offer("5", "", 60_010L);
        assertTrue(v.summary, v.summary.contains("3 x4"));
        assertTrue(v.summary, v.summary.contains("5 x1"));
        assertTrue(v.summary, v.summary.endsWith("repeats in 60s"));
        assertNull(g.offer("5", "", 60_020L).summary);
    }

    @Test
    public void noSummaryWhenNothingWasSuppressed() {
        LogFloodGate g = gate();
        assertNull(g.offer("a", "1", 0L).summary);
        assertNull(g.offer("a", "2", 120_000L).summary);
        assertNull(g.offer("b", "1", 240_000L).summary);
    }

    @Test
    public void aStoppedFloodReportsItsTailWithTheNextEvent() {
        LogFloodGate g = gate();
        g.offer("3", "", 0L);
        g.offer("3", "", 100L);
        g.offer("3", "", 200L);
        LogFloodGate.Verdict v = g.offer("3", "", 500_000L);
        assertTrue(v.log);
        assertTrue(v.summary, v.summary.startsWith("3 x2 "));
    }

    @Test
    public void keyCountIsBoundedAndAForgottenKeyLogsAgain() {
        LogFloodGate g = new LogFloodGate(60_000L, 30_000L, 2);
        g.offer("a", "", 0L);
        g.offer("b", "", 1L);
        g.offer("c", "", 2L);
        assertTrue(g.offer("a", "", 3L).log);
        assertFalse(g.offer("a", "", 4L).log);
    }

    @Test
    public void bothFloodSitesGoThroughTheGateAndKeepTheirLineText() throws Exception {
        String collector = read("src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        int start = collector.indexOf("private void onEnergyCallback(");
        int end = collector.indexOf("/** A change of the cluster's energy-mode register", start);
        String handler = collector.substring(start, end);
        assertTrue(handler.contains("[mode-diag] energy raw event"));
        assertTrue(handler.contains("[mode-diag] energy feature event id="));
        assertEquals(2, count(handler, "        logEnergyDiagnostic("));
        // Only the gate helper writes: the event line when allowed, and the count line.
        assertEquals(1, count(handler, "if (verdict.log) logger.info(line)"));
        assertEquals(2, count(handler, "logger.info("));

        String coordinator = read("src/main/java/com/overdrive/app/camera/BydCameraCoordinator.java");
        assertEquals(2, count(coordinator, "logger.info(\"Camera event: \""));
        assertTrue(coordinator.contains("infoEventGate.offer("));
    }

    private static int sum(String summary) {
        int total = 0;
        for (String part : summary.split(" ")) {
            if (part.startsWith("x")) total += Integer.parseInt(part.substring(1).replace(",", ""));
        }
        return total;
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
    }
}
