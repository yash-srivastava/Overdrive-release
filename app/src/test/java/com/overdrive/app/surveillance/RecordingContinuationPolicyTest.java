package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.Test;

public class RecordingContinuationPolicyTest {
    private static final long POST_RECORD_MS = 10_000L;

    @Test
    public void unconfirmedEventStopsAtBaseCeiling() {
        assertEquals(
                RecordingContinuationPolicy.CeilingDecision.CONTINUE,
                RecordingContinuationPolicy.evaluateCeiling(
                        29_999L, POST_RECORD_MS, false));
        assertEquals(
                RecordingContinuationPolicy.CeilingDecision.STOP_BASE_CEILING,
                RecordingContinuationPolicy.evaluateCeiling(
                        30_000L, POST_RECORD_MS, false));
    }

    @Test
    public void confirmedPersonEventBridgesObservedHardCeilingSplits() {
        assertEquals(
                RecordingContinuationPolicy.CeilingDecision.CONTINUE_CONFIRMED_PERSON,
                RecordingContinuationPolicy.evaluateCeiling(
                        42_600L, POST_RECORD_MS, true));
        assertEquals(
                RecordingContinuationPolicy.CeilingDecision.CONTINUE_CONFIRMED_PERSON,
                RecordingContinuationPolicy.evaluateCeiling(
                        98_000L, POST_RECORD_MS, true));
    }

    @Test
    public void personGraceCoversObservedHeartbeatReacquisitionGap() {
        long lastConfirmationMs = 30_700L;

        assertTrue(RecordingContinuationPolicy.hasFreshConfirmedPerson(
                true, 54_000L, lastConfirmationMs, POST_RECORD_MS));
        assertTrue(RecordingContinuationPolicy.hasFreshConfirmedPerson(
                true, 60_700L, lastConfirmationMs, POST_RECORD_MS));
        assertFalse(RecordingContinuationPolicy.hasFreshConfirmedPerson(
                true, 60_701L, lastConfirmationMs, POST_RECORD_MS));
    }

    @Test
    public void staleOrAbsentPersonDoesNotBypassBaseCeiling() {
        assertFalse(RecordingContinuationPolicy.hasFreshConfirmedPerson(
                false, 40_000L, 30_000L, POST_RECORD_MS));
        assertFalse(RecordingContinuationPolicy.hasFreshConfirmedPerson(
                true, 40_000L, 0L, POST_RECORD_MS));
        assertEquals(
                RecordingContinuationPolicy.CeilingDecision.STOP_BASE_CEILING,
                RecordingContinuationPolicy.evaluateCeiling(
                        40_000L, POST_RECORD_MS, false));
    }

    @Test
    public void confirmedPersonEventStillStopsAtEmergencyCeiling() {
        assertEquals(
                RecordingContinuationPolicy.CeilingDecision.CONTINUE_CONFIRMED_PERSON,
                RecordingContinuationPolicy.evaluateCeiling(
                        299_999L, POST_RECORD_MS, true));
        assertEquals(
                RecordingContinuationPolicy.CeilingDecision.STOP_EMERGENCY_CEILING,
                RecordingContinuationPolicy.evaluateCeiling(
                        300_000L, POST_RECORD_MS, true));
    }

    @Test
    public void configuredPostRecordLongerThanMinimumDefinesPersonGrace() {
        assertTrue(RecordingContinuationPolicy.hasFreshConfirmedPerson(
                true, 60_000L, 15_000L, 45_000L));
        assertFalse(RecordingContinuationPolicy.hasFreshConfirmedPerson(
                true, 60_001L, 15_000L, 45_000L));
    }

    @Test
    public void maximumAllowedPostRecordKeepsEmergencyCeilingAtFiveMinutes() {
        long maximumPostRecordMs = 60_000L;

        assertEquals(
                RecordingContinuationPolicy.CeilingDecision.STOP_BASE_CEILING,
                RecordingContinuationPolicy.evaluateCeiling(
                        180_000L, maximumPostRecordMs, false));
        assertEquals(
                RecordingContinuationPolicy.CeilingDecision.CONTINUE_CONFIRMED_PERSON,
                RecordingContinuationPolicy.evaluateCeiling(
                        299_999L, maximumPostRecordMs, true));
        assertEquals(
                RecordingContinuationPolicy.CeilingDecision.STOP_EMERGENCY_CEILING,
                RecordingContinuationPolicy.evaluateCeiling(
                        300_000L, maximumPostRecordMs, true));
    }

    // ── parked-idle Sentry camera rate: confirmed motion only, then a hold ──────────────────────

    private static final long TICK_MS = 200L;  // the motion tick at the 5 fps idle rate

    @Test
    public void fullRateNeedsAnEventAndHoldsTwentySecondsAfterTheLastConfirmedMotion() {
        assertFalse(RecordingContinuationPolicy.holdsFullRate(false, 50_000L, 0L));
        assertTrue(RecordingContinuationPolicy.holdsFullRate(true, 50_000L, 0L));
        assertTrue(RecordingContinuationPolicy.holdsFullRate(false, 69_999L, 50_000L));
        assertFalse(RecordingContinuationPolicy.holdsFullRate(false, 70_000L, 50_000L));
        // an event always holds, however old its last motion
        assertTrue(RecordingContinuationPolicy.holdsFullRate(true, 500_000L, 50_000L));
        assertFalse(RecordingContinuationPolicy.holdsFullRate(false, 40_000L, 50_000L));
    }

    @Test
    public void ignoredCandidatesAreNotedAtMostEveryThirtySeconds() {
        assertTrue(RecordingContinuationPolicy.rateCandidateNoteDue(5_000L, 0L));
        assertFalse(RecordingContinuationPolicy.rateCandidateNoteDue(34_999L, 5_000L));
        assertTrue(RecordingContinuationPolicy.rateCandidateNoteDue(35_000L, 5_000L));
    }

    /** One motion sequence. Unconfirmed: active from startMs to endMs. Confirmed: an event from confirmMs to stopMs. */
    private static final class Seq {
        final long startMs, endMs, confirmMs, lastMotionMs, stopMs;
        Seq(long startMs, long endMs) {
            this(startMs, endMs, -1L, -1L, -1L);
        }
        Seq(long startMs, long endMs, long confirmMs, long lastMotionMs, long stopMs) {
            this.startMs = startMs; this.endMs = endMs; this.confirmMs = confirmMs;
            this.lastMotionMs = lastMotionMs; this.stopMs = stopMs;
        }
        boolean candidateAt(long t) {
            return t >= startMs && t < (confirmMs >= 0 ? confirmMs : endMs);
        }
        boolean recordingAt(long t) {
            return confirmMs >= 0 && t >= confirmMs && t < stopMs;
        }
    }

    /** Rate switches (+t up, -t down) under the hold and under the old any-candidate rule, plus the candidate lines. */
    private static final class RateRun {
        final List<Long> switches = new ArrayList<>();
        final List<Long> oldSwitches = new ArrayList<>();
        final List<Integer> noteCounts = new ArrayList<>();
        final List<Long> noteTimes = new ArrayList<>();
        int ignored;
        int pending;  // counted since the last line, not logged yet
        long maxWaitMs;  // longest a counted candidate waited for its line
        long lastConfirmedMs;
    }

    /**
     * Ticks the engine's rate inputs at the motion cadence: SurveillanceEngineGpu stamps the event
     * start and each qualifying-motion tick while it records, RMM's parked rung takes the idle fps
     * unless holdsFullRate(), and each candidate that starts while the rate is idle is counted for
     * the rate-limited line (logged at once when due, else by the tick once due). The old rule
     * ramped on any candidate or recording.
     */
    private static RateRun runRate(List<Seq> seqs, long endMs) {
        RateRun run = new RateRun();
        long lastConfirmed = 0L, lastNote = 0L, oldestPending = -1L;
        int sinceNote = 0;
        boolean wasCandidate = false;
        int rate = -1, oldRate = -1;
        for (long t = TICK_MS; t <= endMs; t += TICK_MS) {
            boolean candidate = false, recording = false;
            for (Seq q : seqs) {
                candidate |= q.candidateAt(t);
                if (q.recordingAt(t)) {
                    recording = true;
                    if (t - TICK_MS < q.confirmMs || t <= q.lastMotionMs) lastConfirmed = t;
                }
            }
            if (candidate && !wasCandidate && !recording
                    && !RecordingContinuationPolicy.holdsFullRate(false, t, lastConfirmed)) {
                run.ignored++;
                if (sinceNote++ == 0) oldestPending = t;
            }
            if (sinceNote > 0 && RecordingContinuationPolicy.rateCandidateNoteDue(t, lastNote)) {
                run.noteCounts.add(sinceNote);
                run.noteTimes.add(t);
                run.maxWaitMs = Math.max(run.maxWaitMs, t - oldestPending);
                lastNote = t;
                sinceNote = 0;
            }
            wasCandidate = candidate;
            int now = RecordingContinuationPolicy.holdsFullRate(recording, t, lastConfirmed) ? 15 : 5;
            if (rate >= 0 && now != rate) run.switches.add(now > rate ? t : -t);
            rate = now;
            int old = (candidate || recording) ? 15 : 5;
            if (oldRate >= 0 && old != oldRate) run.oldSwitches.add(old > oldRate ? t : -t);
            oldRate = old;
        }
        run.lastConfirmedMs = lastConfirmed;
        run.pending = sinceNote;
        return run;
    }

    @Test
    public void theNightOfTheCarLogSwitchesOnceUpAndOnceDown() {
        // Times from the parked log (ms after the first candidate's minute): three candidates that
        // never confirmed, then one that did (event start 33.2 s, last motion 36.2 s, clip end 56.5 s
        // "no motion for 20.3 s"), then three more candidates.
        List<Seq> seqs = new ArrayList<>();
        seqs.add(new Seq(629L, 4_800L));
        seqs.add(new Seq(9_593L, 12_600L));
        seqs.add(new Seq(16_161L, 20_431L));
        seqs.add(new Seq(28_451L, 33_163L, 33_163L, 36_196L, 56_496L));
        seqs.add(new Seq(61_513L, 64_008L));
        seqs.add(new Seq(95_995L, 99_200L));
        seqs.add(new Seq(112_611L, 114_900L));
        RateRun run = runRate(seqs, 146_000L);

        // The old rule followed every candidate: 14 switches in two and a half minutes, as logged.
        assertEquals(14, run.oldSwitches.size());
        // Now: up when the event starts, down when it ends (its last motion was 20.3 s back).
        assertEquals(2, run.switches.size());
        assertTrue(run.switches.get(0) > 0 && run.switches.get(0) >= 33_163L
                && run.switches.get(0) <= 33_163L + TICK_MS);
        long down = -run.switches.get(1);
        assertTrue("down at " + down, down >= 56_496L && down <= 56_496L + TICK_MS);
        assertTrue(down - run.lastConfirmedMs >= RecordingContinuationPolicy.FULL_RATE_HOLD_MS);
        // all seven candidates were ignored for the rate (the event's own one too, until it
        // confirmed), in five lines 30 s or more apart, none waiting longer than 30 s
        assertEquals(7, run.ignored);
        assertEquals(java.util.Arrays.asList(1, 3, 1, 1, 1), run.noteCounts);
        assertEquals(0, run.pending);
        assertTrue(run.maxWaitMs <= RecordingContinuationPolicy.RATE_CANDIDATE_NOTE_MS);
    }

    @Test
    public void candidatesEveryFewSecondsNeverSwitchTheRateUntilAnEventConfirms() {
        for (long seed : new long[] {1L, 2L, 3L, 7L, 42L}) {
            Random r = new Random(seed);
            List<Seq> seqs = new ArrayList<>();
            long t = 5_000L;
            // ten minutes of candidates every 4-8 s, each gone within 0.2-3.8 s, never confirmed
            while (t < 600_000L) {
                seqs.add(new Seq(t, t + 200L + r.nextInt(3_601)));
                t += 4_000L + r.nextInt(4_001);
            }
            int before = seqs.size();
            // then one that confirms after 3 s; motion for 4 s more; the clip ends one 10 s post-roll later
            long confirm = t + 3_000L, lastMotion = confirm + 4_000L, stop = lastMotion + POST_RECORD_MS;
            seqs.add(new Seq(t, confirm, confirm, lastMotion, stop));
            t = stop + 1_000L;
            // and five more minutes of unconfirmed candidates
            while (t < stop + 300_000L) {
                seqs.add(new Seq(t, t + 200L + r.nextInt(3_601)));
                t += 4_000L + r.nextInt(4_001);
            }
            RateRun run = runRate(seqs, stop + 300_000L);

            String tag = "seed " + seed + ": " + run.switches + " (old rule: "
                    + run.oldSwitches.size() + " switches)";
            assertEquals(tag, 2, run.switches.size());
            long up = run.switches.get(0), down = -run.switches.get(1);
            assertTrue(tag, up >= confirm && up <= confirm + TICK_MS);
            // down only after the clip ended and 20 s passed with no confirmed motion (the last
            // confirmed motion is the last qualifying-motion tick of the event)
            assertTrue(tag, down >= stop);
            assertTrue(tag, run.lastConfirmedMs > lastMotion - TICK_MS && run.lastConfirmedMs <= lastMotion);
            assertEquals(tag, run.lastConfirmedMs + RecordingContinuationPolicy.FULL_RATE_HOLD_MS, down);
            assertTrue(tag, run.oldSwitches.size() >= 2 * before);
            // every candidate that started at the idle rate was counted, in lines 30 s or more apart
            int noted = 0;
            for (int n : run.noteCounts) noted += n;
            assertEquals(tag, run.ignored, noted + run.pending);
            assertTrue(tag, run.ignored >= seqs.size() - 3);
            assertTrue(tag, run.maxWaitMs <= RecordingContinuationPolicy.RATE_CANDIDATE_NOTE_MS);
            for (int i = 1; i < run.noteTimes.size(); i++) {
                assertTrue(tag, run.noteTimes.get(i) - run.noteTimes.get(i - 1)
                        >= RecordingContinuationPolicy.RATE_CANDIDATE_NOTE_MS);
            }
            assertTrue(tag, run.noteTimes.size() <= (stop + 300_000L) / 30_000L + 1);
        }
    }

    @Test
    public void theRateFollowsTheHoldAndNotTheCandidate() throws Exception {
        String rmm = read("app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java");
        int idle = rmm.indexOf("\"recording:surveillance-idle\"");
        int rung = rmm.lastIndexOf("UnifiedConfigManager.isSurveillanceIdleThrottle()", idle);
        assertTrue(idle > 0 && rung > 0);
        String block = rmm.substring(rung, idle);
        assertFalse("a candidate must not leave the idle rate", block.contains("hasActiveSurveillanceMotion()"));
        assertTrue(block.contains("if (!pipeline.holdsSurveillanceFullRate())"));
        assertTrue(rmm.contains("logger.info(\"Sentry rate: \" + prevFps + \" -> \" + want.fps + \" fps, \""));

        String engine = read("app/src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java");
        // the event start is stamped inside the locked commit, before recording=true is published
        int commit = engine.indexOf("        recording = true;\n\n        // Surveillance telemetry overlay");
        int stamp = engine.lastIndexOf("lastConfirmedMotionElapsedMs = Math.max(lastConfirmedMotionElapsedMs,", commit);
        assertTrue(commit > 0 && stamp > 0 && commit - stamp < 600);
        // qualifying motion while recording keeps the stamp fresh, on the clip's own clock
        int qualifying = engine.indexOf("            if (qualifyingMotion) {\n                lastMotionTime = now;");
        assertTrue(qualifying > 0);
        assertTrue(engine.indexOf("if (recording) lastConfirmedMotionElapsedMs = nowElapsed;", qualifying)
                - qualifying < 400);
        // the reconcile push follows the hold; a candidate pushes only while RMM applies the quiet
        // tier, so the full AI cadence still comes back on the candidate's first tick (#174)
        assertTrue(engine.contains("boolean push = fullRateNow != lastReconciledFullRate"));
        assertTrue(engine.contains("&& rmmQuietTierApplied());"));
        assertTrue(rmm.contains("quietTierApplied = quietTier;"));
    }

    private static String read(String path) throws Exception {
        java.nio.file.Path p = java.nio.file.Paths.get(path);
        if (!java.nio.file.Files.exists(p)) p = java.nio.file.Paths.get("..").resolve(path);
        return new String(java.nio.file.Files.readAllBytes(p), "UTF-8");
    }
}
