package com.overdrive.app.surveillance;

import static com.overdrive.app.surveillance.Actor.Severity.ALERT;
import static com.overdrive.app.surveillance.Actor.Severity.NOTICE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.notifications.NotificationGate;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

/**
 * The floor's per-camera evidence is latched while the event runs, so it survives the
 * tracker pruning the actor, and it ignores scenery when the final counters read it.
 */
public class TriggerCameraEvidenceTest {

    private static final int FRONT = 1, RIGHT = 2, REAR = 4;
    private static final Set<Long> NO_SCENERY = Collections.emptySet();

    /** floor result for a strong NEAR trigger on the given cameras, as the final notification computes it. */
    private static Actor.Severity floor(TriggerCameraEvidence ev, int triggerMask, Set<Long> scenery) {
        return NotificationGate.applyMotionEvidenceFloor(NOTICE,
                ev.actors(triggerMask, scenery), ev.person(triggerMask, scenery), true, false);
    }

    @Test
    public void sceneryVehicleNotYetStaticForTimelineDoesNotCancelTheFloor() {
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        // Parked car seen twice: the tracker has not latched it static yet, the hero buffer has.
        ev.observe(vehicle(7, FRONT, false));
        assertEquals(1, ev.actors(FRONT, NO_SCENERY));
        assertEquals(NOTICE, floor(ev, FRONT, NO_SCENERY));
        Set<Long> scenery = new HashSet<>(Collections.singleton(7L));
        assertEquals(0, ev.actors(FRONT, scenery));
        assertEquals(ALERT, floor(ev, FRONT, scenery));
    }

    @Test
    public void vehicleClassifiedAtNoticeStillCountsAfterItsTrackExpired() {
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(vehicle(7, FRONT, false));
        // Later snapshots only carry an actor on another camera; the vehicle was pruned.
        ev.observe(vehicle(9, REAR, false));
        assertEquals(1, ev.actors(FRONT, NO_SCENERY));
        assertEquals(NOTICE, floor(ev, FRONT, NO_SCENERY));
    }

    @Test
    public void actorsOnOtherCamerasDoNotCount() {
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(vehicle(9, REAR, false));
        ev.observe(person(10, RIGHT, true));
        assertEquals(0, ev.actors(FRONT, NO_SCENERY));
        assertFalse(ev.person(FRONT, NO_SCENERY));
        assertEquals(ALERT, floor(ev, FRONT, NO_SCENERY));
        assertEquals(0, ev.actors(0, NO_SCENERY));
    }

    @Test
    public void confirmedPersonOnTriggerCameraKeepsTheFloorEvenAfterItLeft() {
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(person(3, FRONT, true));
        assertTrue(ev.person(FRONT, NO_SCENERY));
        assertEquals(ALERT, floor(ev, FRONT, NO_SCENERY));
    }

    @Test
    public void unconfirmedPersonAndStaticVehicleAreNotEvidence() {
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(person(3, FRONT, false));
        ev.observe(vehicle(4, FRONT, true));
        assertEquals(0, ev.actors(FRONT, NO_SCENERY));
        assertFalse(ev.person(FRONT, NO_SCENERY));
    }

    @Test
    public void unconfirmedVehicleFlickerDoesNotCancelTheFloor() {
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        // The review's example: a strong trigger at night, a person at the car the
        // AI missed, and a one-frame vehicle flicker on the trigger camera. The
        // flicker must not drop the event to NOTICE (muted on Telegram by default).
        ev.observe(vehicle(7, FRONT, false, false));
        assertEquals(0, ev.actors(FRONT, NO_SCENERY));
        assertEquals(ALERT, floor(ev, FRONT, NO_SCENERY));
        // When the track confirms, it counts again.
        ev.observe(vehicle(7, FRONT, false, true));
        assertEquals(1, ev.actors(FRONT, NO_SCENERY));
        assertEquals(NOTICE, floor(ev, FRONT, NO_SCENERY));
    }

    @Test
    public void vehicleThatTurnsStaticIsDroppedAgain() {
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(vehicle(7, FRONT, false));
        ev.observe(vehicle(7, FRONT, true));
        assertEquals(0, ev.actors(FRONT, NO_SCENERY));
    }

    @Test
    public void farVehicleOnTheTriggerCameraDoesNotCancelTheFloor() {
        // Passing traffic at the back of the trigger camera's frame is the noise the
        // floor exists to stop: it must not cancel the ALERT for unseen motion at the car.
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(vehicle(7, FRONT, Actor.Proximity.FAR, false, true));
        assertEquals(0, ev.actors(FRONT, NO_SCENERY));
        assertEquals(ALERT, floor(ev, FRONT, NO_SCENERY));
        // The same vehicle closer in is real evidence again.
        ev.observe(vehicle(7, FRONT, Actor.Proximity.MID, false, true));
        assertEquals(1, ev.actors(FRONT, NO_SCENERY));
        assertEquals(NOTICE, floor(ev, FRONT, NO_SCENERY));
    }

    @Test
    public void sceneryVerdictSeenMidEventOutlivesTheBufferWindow() {
        // The hero buffer's verdict window is replaced on every rotation. A mover the
        // buffer once judged scenery must stay excluded even when, at finalization,
        // the buffer no longer holds the id: re-consulting would resurrect it as
        // classified evidence and cancel the floor without any new motion evidence.
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(vehicle(7, FRONT, false));
        ev.latchScenery(7L);
        Set<Long> scenery = new HashSet<>(Collections.singleton(7L));
        assertEquals(0, ev.actors(FRONT, NO_SCENERY));
        assertEquals(ALERT, floor(ev, FRONT, NO_SCENERY));
        // The passed set from the expired buffer no longer names the id either.
        assertEquals(0, ev.actors(FRONT, scenery));
        assertEquals(ALERT, floor(ev, FRONT, scenery));
    }

    @Test
    public void revokingTheSceneryVerdictCountsTheActorAgain() {
        // A parked neighbour that starts moving and approaches must count again:
        // the latched exclusion is revoked on the observation that no longer reads static.
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(vehicle(7, FRONT, false));
        ev.latchScenery(7L);
        assertEquals(0, ev.actors(FRONT, NO_SCENERY));
        assertEquals(ALERT, floor(ev, FRONT, NO_SCENERY));
        ev.revokeScenery(7L);
        assertEquals(1, ev.actors(FRONT, NO_SCENERY));
        assertEquals(NOTICE, floor(ev, FRONT, NO_SCENERY));
    }

    @Test
    public void lastVerdictWinsOverTheLatchedScenery() {
        // A neighbour's car judged scenery while parked that then reverses toward the
        // car counts again — but only once it ESCALATES past NOTICE: the buffer reports
        // a parked car live whenever motion overlaps its box, so a plain live verdict
        // must not clear the mark (the engine's latchSceneryVerdicts applies the gate).
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(vehicle(7, FRONT, false));
        ev.latchScenery(7L);
        assertEquals(0, ev.actors(FRONT, NO_SCENERY));
        assertEquals(ALERT, floor(ev, FRONT, NO_SCENERY));
        // The engine's policy: a real mover (escalated) revokes the mark.
        ev.revokeScenery(7L);
        assertEquals(1, ev.actors(FRONT, NO_SCENERY));
        assertEquals(NOTICE, floor(ev, FRONT, NO_SCENERY));
        // And a later scenery re-judgement re-latches it.
        ev.latchScenery(7L);
        assertEquals(0, ev.actors(FRONT, NO_SCENERY));
        assertEquals(ALERT, floor(ev, FRONT, NO_SCENERY));
    }

    @Test
    public void theEngineClearsTheMarkOnlyOnAnEscalationPastNotice() throws Exception {
        // Source contract: a pedestrian passing between the cars (motion over the
        // parked car's box) must not clear the scenery mark — only an actor that
        // escalated past NOTICE does, the same signal the buffer's demotion uses.
        String engine = readSource("app/src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java");
        int fn = engine.indexOf("private void latchSceneryVerdicts(");
        int end = engine.indexOf("\n    }", fn);
        String body = engine.substring(fn, end);
        assertTrue("latch on the buffer's scenery verdict", body.contains("isActorStaticNonThreat(a.actorId)"));
        assertTrue("revoke gated on an escalation past NOTICE",
                body.contains("a.peakSeverity.ordinal() > Actor.Severity.NOTICE.ordinal()"));
        assertTrue("both latches follow the same gate", body.contains("triggerCameraEvidence.revokeScenery(a.actorId)"));
        assertTrue("no unconditional live-verdict revoke", !body.contains("observeSceneryVerdict"));
    }

    /** Reads a repo file from the test working directory (app/), walking up to the repo root. */
    private static String readSource(String relativePath) throws Exception {
        java.nio.file.Path current = java.nio.file.Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            java.nio.file.Path candidate = current.resolve(relativePath);
            if (java.nio.file.Files.isRegularFile(candidate)) {
                return new String(java.nio.file.Files.readAllBytes(candidate), "UTF-8");
            }
            java.nio.file.Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (java.nio.file.Files.isRegularFile(fromModule)) {
                return new String(java.nio.file.Files.readAllBytes(fromModule), "UTF-8");
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }

    @Test
    public void clearResetsTheEvent() {
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(vehicle(7, FRONT, false));
        ev.observe(person(3, FRONT, true));
        ev.clear();
        assertEquals(0, ev.actors(FRONT | RIGHT | REAR, NO_SCENERY));
        assertFalse(ev.person(FRONT, NO_SCENERY));
        assertTrue(ev.nonPersonIds().isEmpty());
    }

    @Test
    public void actorSeenOnTwoCamerasCountsOnceForTheTriggerMask() {
        TriggerCameraEvidence ev = new TriggerCameraEvidence();
        ev.observe(vehicle(7, FRONT, false));
        ev.observe(vehicle(7, FRONT | RIGHT, false));
        assertEquals(1, ev.actors(FRONT | RIGHT, NO_SCENERY));
        assertEquals(1, ev.actors(RIGHT, NO_SCENERY));
    }

    private static Actor vehicle(long id, int cameraMask, boolean staticForTimeline) {
        return vehicle(id, cameraMask, staticForTimeline, true);
    }

    private static Actor vehicle(long id, int cameraMask, boolean staticForTimeline, boolean confirmed) {
        return vehicle(id, cameraMask, Actor.Proximity.CLOSE, staticForTimeline, confirmed);
    }

    private static Actor vehicle(long id, int cameraMask, Actor.Proximity proximity,
                                 boolean staticForTimeline, boolean confirmed) {
        return actor(id, Actor.ClassGroup.VEHICLE, cameraMask, proximity, staticForTimeline, confirmed);
    }

    private static Actor person(long id, int cameraMask, boolean confirmed) {
        return actor(id, Actor.ClassGroup.PERSON, cameraMask, false, confirmed);
    }

    private static Actor actor(long id, Actor.ClassGroup group, int cameraMask,
                               boolean staticForTimeline, boolean confirmed) {
        return actor(id, group, cameraMask, Actor.Proximity.CLOSE, staticForTimeline, confirmed);
    }

    private static Actor actor(long id, Actor.ClassGroup group, int cameraMask,
                               Actor.Proximity proximity, boolean staticForTimeline, boolean confirmed) {
        return new Actor(id, group, 1, 1000, 0, 1000, cameraMask,
                proximity, proximity, Actor.Trend.STABLE,
                staticForTimeline, staticForTimeline, !staticForTimeline, true, confirmed,
                NOTICE, 1000, 1000, 0.8f,
                10, 10, 20, 20, 320, 240, 0, 10, 10, 20, 20, 0);
    }
}
