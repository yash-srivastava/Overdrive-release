package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

public class ScreenDeterrentPolicyTest {

    private static final float NO_ROW = Float.NaN;

    @Test
    public void defaultsAddNoFilter() {
        assertTrue(ScreenDeterrentPolicy.evidenceAllows("any", "follow", false, false, NO_ROW));
        assertTrue(ScreenDeterrentPolicy.evidenceAllows("any", "extended", false, false, NO_ROW));
    }

    @Test
    public void aScreenSwitchedOffUnderTheWarningIsLitAgainAtOnce() {
        long woke = 100_000;
        assertTrue(ScreenDeterrentPolicy.wakeDue(woke + 100, woke, true, true));
        assertFalse("still lit", ScreenDeterrentPolicy.wakeDue(woke + 100, woke, false, true));
        assertFalse("the last wake did not light it: no storm of wakes",
                ScreenDeterrentPolicy.wakeDue(woke + 100, woke, true, false));
        assertTrue("every 5 s in any case", ScreenDeterrentPolicy.wakeDue(woke + 5_001, woke, true, false));
        assertTrue(ScreenDeterrentPolicy.wakeDue(woke + 5_001, woke, false, true));
    }

    @Test
    public void personOnlyIgnoresVehicleOnlyAndActorlessEvents() {
        assertFalse(ScreenDeterrentPolicy.evidenceAllows("person", "follow", false, true, NO_ROW));
        assertFalse(ScreenDeterrentPolicy.evidenceAllows("person", "follow", false, false, NO_ROW));
        assertTrue(ScreenDeterrentPolicy.evidenceAllows("person", "follow", true, false, NO_ROW));
    }

    @Test
    public void personOrVehicleStillIgnoresActorlessEvents() {
        assertTrue(ScreenDeterrentPolicy.evidenceAllows("person_or_vehicle", "follow", false, true, NO_ROW));
        assertFalse(ScreenDeterrentPolicy.evidenceAllows("person_or_vehicle", "follow", false, false, NO_ROW));
    }

    @Test
    public void closeZoneNeedsMotionInItsRows() {
        assertFalse(ScreenDeterrentPolicy.evidenceAllows("any", "close", true, true, NO_ROW));
        assertFalse(ScreenDeterrentPolicy.evidenceAllows("any", "close", true, true, 0f));
        assertTrue(ScreenDeterrentPolicy.evidenceAllows("any", "close", true, true, 6f));
    }

    @Test
    public void triggerAndZoneMustBothPass() {
        assertFalse(ScreenDeterrentPolicy.evidenceAllows("person", "close", false, true, 6f));
        assertFalse(ScreenDeterrentPolicy.evidenceAllows("person", "close", true, false, 0f));
        assertTrue(ScreenDeterrentPolicy.evidenceAllows("person", "close", true, false, 6f));
    }

    @Test
    public void cooldownHoldsOnlyWhileItRuns() {
        assertFalse("off", ScreenDeterrentPolicy.cooldownBlocks(1_000, 900, 0));
        assertFalse("no session shown yet", ScreenDeterrentPolicy.cooldownBlocks(1_000, 0, 60_000));
        assertTrue(ScreenDeterrentPolicy.cooldownBlocks(30_000, 1_000, 60_000));
        assertFalse(ScreenDeterrentPolicy.cooldownBlocks(61_000, 1_000, 60_000));
    }

    @Test
    public void sessionCapBoundsRepeatedExtensions() {
        long start = 10_000;
        long cap = 60_000;
        // Motion every second keeps asking for now + 8 s; the deadline stops at start + cap.
        long deadline = 0;
        for (long now = start; now < start + 5 * cap; now += 1_000) {
            deadline = Math.max(deadline,
                    ScreenDeterrentPolicy.boundedDeadline(now + 8_000, start, cap));
        }
        assertEquals(start + cap, deadline);
    }

    @Test
    public void noCapKeepsTheUnboundedExtension() {
        assertEquals(500_000L, ScreenDeterrentPolicy.boundedDeadline(500_000L, 10_000L, 0));
    }

    @Test
    public void limitSecondsAreClamped() {
        assertEquals(0, ScreenDeterrentPolicy.clampLimitSeconds(-5));
        assertEquals(90, ScreenDeterrentPolicy.clampLimitSeconds(90));
        assertEquals(ScreenDeterrentPolicy.MAX_LIMIT_SEC, ScreenDeterrentPolicy.clampLimitSeconds(99_999));
    }

    @Test
    public void sessionCapIsOffOrTenToSixtySeconds() {
        assertTrue(ScreenDeterrentPolicy.isValidSessionCapSeconds(0));
        assertTrue(ScreenDeterrentPolicy.isValidSessionCapSeconds(10));
        assertTrue(ScreenDeterrentPolicy.isValidSessionCapSeconds(60));
        for (int rejected : new int[]{-1, 1, 5, 9, 61, 120, 3600}) {
            assertFalse("cap " + rejected, ScreenDeterrentPolicy.isValidSessionCapSeconds(rejected));
        }
    }

    @Test
    public void persistedSessionCapIsClampedTheSameWay() {
        assertEquals(0, ScreenDeterrentPolicy.clampSessionCapSeconds(-5));
        assertEquals(0, ScreenDeterrentPolicy.clampSessionCapSeconds(0));
        assertEquals(10, ScreenDeterrentPolicy.clampSessionCapSeconds(3));
        assertEquals(30, ScreenDeterrentPolicy.clampSessionCapSeconds(30));
        assertEquals(60, ScreenDeterrentPolicy.clampSessionCapSeconds(300));
    }

    @Test
    public void sessionEndedByCapStaysBlockedWhileMotionContinues() {
        long tail = 8_000;
        long start = 10_000;
        boolean cutByCap = true;
        long prev = start;
        // Motion every second for five minutes after the cap ended the session: never restarts.
        for (long now = start + 1_000; now < start + 300_000; now += 1_000) {
            cutByCap = ScreenDeterrentPolicy.capRestartBlocks(cutByCap, now, prev, tail);
            assertTrue("restarted at " + now, cutByCap);
            prev = now;
        }
        // Shorter quiet than the tail duration still counts as the same motion.
        assertTrue(ScreenDeterrentPolicy.capRestartBlocks(true, prev + 7_999, prev, tail));
        // Motion clears for the tail duration: the next motion may start a session again.
        assertFalse(ScreenDeterrentPolicy.capRestartBlocks(true, prev + 8_000, prev, tail));
    }

    @Test
    public void sessionNotEndedByCapIsNeverBlockedByTheCapRule() {
        assertFalse(ScreenDeterrentPolicy.capRestartBlocks(false, 11_000, 10_000, 8_000));
        assertFalse("no earlier motion", ScreenDeterrentPolicy.capRestartBlocks(true, 11_000, 0, 8_000));
    }

    /** The API rejects caps of 1-9 s, the slider stops at 60 s, and the layer marks a session shown only once drawn. */
    @Test
    public void capLimitsAndShownMarkerContracts() throws Exception {
        String api = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/server/SurveillanceApiHandler.java");
        assertTrue(api.replaceAll("\\s+", "").contains(
                "ScreenDeterrentPolicy.isValidSessionCapSeconds(((Number)limit).intValue())"));

        String html = readRepositoryFile("app/src/main/assets/web/local/surveillance.html");
        assertTrue(html.contains("id=\"screenDeterrentMaxSessionSlider\" min=\"0\" max=\"60\" step=\"10\""));

        String screen = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/surveillance/ScreenDeterrent.java");
        assertEquals("one assignment", 1, screen.split("session.drawn\\(\\);", -1).length - 1);
        assertTrue(screen.contains("else session.drawn();"));
        assertTrue(screen.contains("ScreenDeterrentPolicy.clampSessionCapSeconds("));
    }

    /** Call sites hand the screen the same evidence as the cloud deterrent, arm only on a new session, and renew the suppression while a session is live. */
    @Test
    public void engineFeedsEvidenceArmsOnNewSessionsAndRenewsWhileLive() throws Exception {
        String engine = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java");
        String stripped = engine.replaceAll("\\s+", "");
        String call = ("booleanscreenFired=ScreenDeterrent.getInstance().onMotionDetected("
                + "freshDeterrentEvidence(deterrentPersonSeenWallMs),"
                + "freshDeterrentEvidence(deterrentMoverSeenWallMs),"
                + "deterrentNearestRow(results));").replaceAll("\\s+", "");
        int count = 0;
        for (int i = stripped.indexOf(call); i >= 0; i = stripped.indexOf(call, i + 1)) count++;
        assertEquals(4, count);
        assertFalse(stripped.contains("ScreenDeterrent.getInstance().onMotionDetected()"));
        // onMotionDetected reports only new sessions; the light-echo suppression is
        // renewed on every tick while a session (motion or preview) is live, so a
        // long session's own glow stays suppressed as before the branch.
        assertEquals(4, countOccurrences(stripped, "ScreenDeterrent.getInstance().isSessionLive()"));

        String screen = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/surveillance/ScreenDeterrent.java");
        assertTrue(screen.contains("return requestSession() == ScreenDeterrentSession.STARTED;"));
        assertTrue(screen.contains("public boolean isSessionLive()"));
        // A manual preview holds the claim without a motion deadline: its own preview
        // deadline keeps the session live for the suppression renewal.
        assertTrue(screen.contains("session.isSessionLive(now) || previewDeadlineElapsedMs > now"));
        assertTrue(readRepositoryFile("app/src/main/java/com/overdrive/app/surveillance/ScreenDeterrentSession.java")
                .contains("if (!inFlight.compareAndSet(false, true)) return EXTENDED;"));
        assertTrue(readRepositoryFile("app/src/main/java/com/overdrive/app/surveillance/ScreenDeterrentSession.java")
                .contains("boolean isSessionLive(long now)"));
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) count++;
        return count;
    }

    private static String readRepositoryFile(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
