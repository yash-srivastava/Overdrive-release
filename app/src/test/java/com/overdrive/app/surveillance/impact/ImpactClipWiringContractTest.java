package com.overdrive.app.surveillance.impact;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** Pins the engine call sites that feed the pure {@link ImpactClipSeverity} rules. */
public class ImpactClipWiringContractTest {

    private static final String ENGINE =
            "app/src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java";

    @Test
    public void pendingImpactFreshnessIsJudgedAtTheClaimNotTheCommit() throws IOException {
        String s = read(ENGINE);
        int claim = s.indexOf("recordingStartInFlight = true;");
        int claimStamp = s.indexOf("claimElapsedMs = android.os.SystemClock.elapsedRealtime();", claim);
        int claimEnd = s.indexOf("final int claimEpoch = armEpoch;", claim);
        assertTrue("claim time is taken under the lifecycle lock", claim > 0 && claimStamp > claim
                && claimStamp < claimEnd);
        assertTrue(s.contains(".isPendingFresh(impactTriggerPendingAtMs, claimElapsedMs)"));
        assertTrue(!s.contains(".isPendingFresh(impactTriggerPendingAtMs, android.os.SystemClock"));
    }

    @Test
    public void closeEvidenceIsLatchedPerEventAndUsedAtFinalization() throws IOException {
        String s = read(ENGINE);
        int update = s.indexOf("private void updateEventPeakSeverity(");
        int staticSkip = s.indexOf("if (a.isStaticForTimeline && a.classGroup != Actor.ClassGroup.PERSON) continue;", update);
        int observe = s.indexOf("eventCloseEvidence.observe(snapshot);", update);
        assertTrue("observed before the static/NOTICE retain gates", observe > update && observe < staticSkip);
        assertTrue(s.contains("eventCloseEvidence.reset();"));
        assertTrue(s.contains("peakSev, eventTriggerWasImpact, actors, eventCloseEvidence, sceneryIds)"));
        assertTrue("scenery verdict covers latched ids too", s.contains("eventCloseEvidence.sceneryEverIds()"));
    }

    @Test
    public void sceneryMarkClearsOnlyOnAnEscalationPastNotice() throws IOException {
        // A live verdict alone must not clear the mark: the buffer reports a parked car
        // live whenever motion overlaps its box, so a pedestrian passing between the
        // cars would clear it and the knock clip would go CRITICAL. The engine revokes
        // only when the actor escalates past NOTICE.
        String s = read(ENGINE);
        int fn = s.indexOf("private void latchSceneryVerdicts(");
        int end = s.indexOf("\n    }", fn);
        String body = s.substring(fn, end);
        assertTrue("latch on the buffer's scenery verdict",
                body.contains("isActorStaticNonThreat(a.actorId)"));
        assertTrue("revoke gated on an escalation past NOTICE",
                body.contains("a.peakSeverity.ordinal() > Actor.Severity.NOTICE.ordinal()"));
        assertTrue("no unconditional revoke", !body.contains("observeSceneryVerdict"));
        // The loop must process NON-persons (a person is never scenery): an inverted
        // guard latches nothing and the whole exclusion is dead.
        assertTrue("persons are skipped (scenery only applies to non-persons)",
                body.contains("a.classGroup == Actor.ClassGroup.PERSON) continue;"));
        assertTrue("non-persons are processed",
                !body.contains("a.classGroup != Actor.ClassGroup.PERSON) continue;"));
    }

    @Test
    public void impactOnlyFlagComesFromTheSeverityBeforeTheImpactRule() throws IOException {
        String s = read(ENGINE);
        assertTrue(s.contains("final Actor.Severity sevBeforeImpact = peakSev;"));
        assertTrue(s.contains("ImpactClipSeverity.isImpactOnly(\n"
                + "                    eventTriggerWasImpact, eventTriggerWasStrongThreat, threatClassified, sevBeforeImpact)"));
    }

    @Test
    public void impactFloorIsPersistedInTheSidecar() throws IOException {
        String engine = read(ENGINE);
        String collector = read("app/src/main/java/com/overdrive/app/surveillance/EventTimelineCollector.java");
        assertTrue(engine.contains("timelineCollector.stopAndWrite(segmentMp4, segmentActors,"));
        // The floor is computed from the evidence frozen when the flush was scheduled
        // (the AI thread keeps mutating the live latch for a successor segment).
        assertTrue(engine.contains("frozenImpact.severityFloor(segmentActors, sceneryIds)"));
        assertTrue(collector.contains(".raiseTo(peakSev, severityFloor)"));
    }

    @Test
    public void telegramFinalMessageCarriesTheImpactCaption() throws IOException {
        // The Telegram caption must switch to the impact text under the same rule as
        // the push (impact trigger, no classified threat after the scenery demotion),
        // and the daemon must read the flag from the IPC command.
        String engine = read(ENGINE);
        String notifier = read("app/src/main/java/com/overdrive/app/telegram/TelegramNotifier.java");
        String daemon = read("app/src/main/java/com/overdrive/app/daemon/TelegramBotDaemon.java");
        assertTrue(engine.contains("eventTriggerWasImpact && threat == null);"));
        assertTrue(notifier.contains("if (impactCaption) cmd.put(\"impactCaption\", true);"));
        assertTrue(daemon.contains("cmd.optBoolean(\"impactCaption\", false)"));
        assertTrue(daemon.contains("tr(\"motion.title.impact\", tierIcon)"));
        assertTrue(daemon.contains("tr(\"motion.body.impact\")"));
    }


    @Test
    public void theImpactEvidenceIsCapturedCoherently() throws IOException {
        // The rotation flush races the AI thread's next-segment observations. The
        // freeze must take the same lock as observe/latchSceneryVerdicts/reset, so a
        // frozen copy can never mix a stale actor list with a newer mover count.
        String s = read(ENGINE);
        int lock = s.indexOf("private final Object impactEvidenceLock");
        assertTrue("the evidence lock exists", lock > 0);
        assertTrue("observe runs under the lock",
                s.contains("synchronized (impactEvidenceLock) {\n            eventCloseEvidence.observe(snapshot);"));
        assertTrue("the freeze runs under the lock",
                s.contains("synchronized (impactEvidenceLock) {\n            return eventTriggerWasImpact ? eventCloseEvidence.freeze() : null;"));
        assertTrue("the reset runs under the lock",
                s.contains("synchronized (impactEvidenceLock) {\n            eventCloseEvidence.reset();"));
        int fn = s.indexOf("private void latchSceneryVerdicts(");
        int end = s.indexOf("\n    }", fn);
        assertTrue("the scenery latch loop runs under the lock",
                s.substring(fn, end).contains("synchronized (impactEvidenceLock)"));
        // The capture is coherent: the ACTOR LIST and the frozen evidence come from
        // one lock acquisition (captureActorsWithImpactEvidence), not two separate
        // reads that a concurrent AI-thread publish can interleave.
        assertTrue("the finalizer captures actors and evidence atomically",
                s.contains("captureActorsWithImpactEvidence"));
        int cap = s.indexOf("private java.util.List<Actor> captureActorsWithImpactEvidence(");
        int capEnd = s.indexOf("\n    }", cap);
        String capBody = s.substring(cap, capEnd);
        assertTrue("the capture takes the same lock as the AI-thread publish",
                capBody.contains("synchronized (impactEvidenceLock)"));
        assertTrue("the capture reads lastActors inside the lock",
                capBody.contains("lastActors"));
        assertTrue("the capture freezes inside the same acquisition",
                capBody.contains("freeze()"));
    }

    @Test
    public void bothFinalNotificationPathsApplyTheImpactSeverity() throws IOException {
        // #2167's rebase lands exactly on these two lines: resolving a conflict on its
        // side must not silently drop the impact rule from either final path.
        String s = read(ENGINE);
        assertTrue("push path applies the impact rule",
                s.contains("applyImpactSeverity(peakSev, snap, sceneryIdsIn, \"publishMotionFinal\")"));
        assertTrue("telegram path applies the impact rule",
                s.contains("applyImpactSeverity(peakSev, snap, sceneryIdsIn, \"sendFinalTelegramNotification\")"));
    }

    private static String read(String relativePath) throws IOException {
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
