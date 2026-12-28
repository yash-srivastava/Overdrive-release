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
    public void daemonsLogOnceToTheirOwnFileAndLogcatKeepsOnlyWarningsOutsideDebug() throws Exception {
        // Unit tests run the debug flavour with no property set: the saving is on, every level still reaches logcat.
        assertTrue(DaemonLogger.QUIET_LOGS);
        assertTrue(DaemonLogger.CONSOLE_ALL_LEVELS);
        String logger = source("app/src/main/java/com/overdrive/app/logging/DaemonLogger.java");
        assertTrue(logger.contains("(CONSOLE_ALL_LEVELS || level.ordinal() >= Level.WARN.ordinal())"));
        assertTrue(logger.contains("!(globalConfig.enableStdoutLog && QUIET_LOGS)"));
        assertTrue(logger.contains("throwable.printStackTrace(System.out);"));
        for (String daemon : new String[] {"CameraDaemon", "AccSentryDaemon", "SentryDaemon", "TelegramBotDaemon"}) {
            String src = source("app/src/main/java/com/overdrive/app/daemon/" + daemon + ".java");
            assertTrue(daemon, src.contains(".withConsoleLog(!com.overdrive.app.logging.DaemonLogger.QUIET_LOGS)"));
            assertFalse(daemon, src.contains(".withConsoleLog(true)"));
        }
        String manager = source("app/src/main/java/com/overdrive/app/logging/LogManager.kt");
        assertTrue(manager.contains("DaemonLogger.CONSOLE_ALL_LEVELS || level.ordinal >= LogLevel.WARN.ordinal"));
    }

    @Test
    public void normalParkedPanelChecksAreDebugButBacklightChangesRemainVisible() throws Exception {
        String src = source("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        assertTrue(src.contains("logger.debug(\"Setting backlight: \""));
        assertTrue(src.contains("logger.debug(\"Screen OFF - skipping userActivity\")"));
        assertFalse(src.contains("log(\"Setting backlight: \""));
        assertFalse(src.contains("log(\"Screen OFF - skipping userActivity\")"));
        assertTrue(src.contains("log(\"Backlight: PowerManager."));
        assertTrue(src.contains("log(\"Backlight shell fallback failed:"));
    }

    @Test
    public void accStatusAndMemorySnapshotsUseOneLineEach() throws Exception {
        String src = source("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        String memory = src.substring(src.indexOf("private static void logMemoryStatus()"),
                src.indexOf("private static void startStatusMonitoring()"));
        assertTrue(memory.contains("log(\"Memory status: available="));
        assertTrue(memory.contains("lowMemory="));
        assertFalse(memory.contains("=== MEMORY STATUS ==="));
        String status = src.substring(src.indexOf("private static void startStatusMonitoring()"),
                src.indexOf("private static void stopStatusMonitoring()"));
        assertTrue(status.contains("Status check: uptime="));
        assertTrue(status.contains("log(status);"));
        assertTrue(status.contains("currentMcuStatus=unavailable"));
        assertTrue(status.contains("pumpFallbackReconcilerRetries();"));
        assertTrue(status.contains("serviceVisitTelegram.tick();"));
        assertFalse(status.contains("=== STATUS CHECK ==="));
    }

    private static String source(String relativePath) throws java.io.IOException {
        java.nio.file.Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            for (java.nio.file.Path c : new java.nio.file.Path[] {current.resolve(relativePath),
                    current.resolve(relativePath.replaceFirst("^app/", ""))}) {
                if (Files.isRegularFile(c)) return new String(Files.readAllBytes(c), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new java.io.FileNotFoundException(relativePath);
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

    private static LogFloodGate intervalGate() {
        return new LogFloodGate(60_000L, 30_000L, 10_000L, 8);
    }

    @Test
    public void aChangingValueLogsAtMostOncePerInterval() {
        LogFloodGate g = intervalGate();
        assertTrue(g.offer("id=20", "1", 0L).log);
        assertFalse(g.offer("id=20", "2", 100L).log);
        assertFalse(g.offer("id=20", "3", 9_999L).log);
        assertTrue(g.offer("id=20", "4", 10_000L).log);
        assertFalse(g.offer("id=20", "5", 10_100L).log);
    }

    @Test
    public void aHeldBackChangeLogsWithTheFirstEventAfterTheInterval() {
        LogFloodGate g = intervalGate();
        assertTrue(g.offer("id=20", "1", 0L).log);
        assertFalse(g.offer("id=20", "2", 100L).log);
        // The value settled at 2 without being logged; repeats inside the interval stay quiet.
        assertFalse(g.offer("id=20", "2", 5_000L).log);
        assertTrue(g.offer("id=20", "2", 10_100L).log);
        assertFalse(g.offer("id=20", "2", 10_200L).log);
    }

    @Test
    public void backToTheLoggedValueInsideTheIntervalIsARepeat() {
        LogFloodGate g = intervalGate();
        g.offer("id=20", "1", 0L);
        assertFalse(g.offer("id=20", "2", 100L).log);
        assertFalse(g.offer("id=20", "1", 200L).log);
        // After the interval, the value equals the last logged one: nothing new to say.
        assertFalse(g.offer("id=20", "1", 20_000L).log);
    }

    @Test
    public void quietGapAndNewKeyStillLogWithAnInterval() {
        LogFloodGate g = intervalGate();
        assertTrue(g.offer("id=20", "1", 0L).log);
        assertTrue(g.offer("id=28", "1", 50L).log);
        assertFalse(g.offer("id=20", "1", 29_000L).log);
        assertTrue(g.offer("id=20", "1", 29_000L + 30_000L).log);
        assertTrue(g.offer("id=20", "1", 1_000L).log); // backward clock
    }

    @Test
    public void heldBackChangesAreCountedInTheSummary() {
        LogFloodGate g = intervalGate();
        g.offer("id=20", "0", 0L);
        for (int i = 1; i <= 5; i++) g.offer("id=20", String.valueOf(i), i * 100L);
        g.offer("id=20", "5", 600L);
        g.offer("id=20", "5", 700L);
        LogFloodGate.Verdict v = g.offer("id=28", "x", 61_000L);
        // 7 not logged in total, 5 of them value changes.
        assertTrue(v.summary, v.summary.contains("id=20 x7 (5 changed)"));
    }

    @Test
    public void withoutAnIntervalTheSummaryHasNoChangeCount() {
        LogFloodGate g = gate();
        g.offer("3", "", 0L);
        g.offer("3", "", 10L);
        assertFalse(g.offer("4", "", 60_020L).summary.contains("changed"));
    }

    @Test
    public void twoIdsChangingTenTimesASecondLogAboutOncePerTenSecondsEach() {
        LogFloodGate g = intervalGate();
        int lines = 0;
        int counted = 0;
        int counter = 0;
        for (long t = 0; t < 3_600_000L; t += 50L) {
            String key = (t / 50L) % 2 == 0 ? "id=0x36d00020" : "id=0x36d00028";
            LogFloodGate.Verdict v = g.offer(key, " int=" + (counter++), t);
            if (v.log) lines++;
            if (v.summary != null) counted += sum(v.summary);
        }
        // 72,000 events in an hour; 2 ids x 360 intervals, plus their first events.
        assertTrue("lines=" + lines, lines >= 720 && lines <= 724);
        assertTrue(counted > 70_000);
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
