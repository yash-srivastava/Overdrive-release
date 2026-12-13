package com.overdrive.app.surveillance.impact;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.surveillance.Actor;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

public class ImpactClipSeverityTest {

    @Test
    public void nonImpactClipKeepsActorSeverity() {
        assertEquals(Actor.Severity.NOTICE, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, false,
                Arrays.asList(actor(Actor.ClassGroup.PERSON, Actor.Proximity.VERY_CLOSE, false, true)), null, NO_SCENERY));
    }

    @Test
    public void impactWithNoActorIsAtLeastAlert() {
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), null, NO_SCENERY));
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, null, null, null));
    }

    @Test
    public void impactNeverLowersAnActorCritical() {
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.CRITICAL, true, Collections.<Actor>emptyList(), null, NO_SCENERY));
    }

    @Test
    public void closePersonOrMovingVehicleMakesImpactCritical() {
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true,
                Arrays.asList(actor(Actor.ClassGroup.PERSON, Actor.Proximity.CLOSE, false, true)), null, NO_SCENERY));
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true,
                Arrays.asList(actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.VERY_CLOSE, false, true)), null, NO_SCENERY));
    }

    @Test
    public void distantFlickeringOrParkedActorsStayAlert() {
        assertFalse(ImpactClipSeverity.hasCloseOccupant(Arrays.asList(
                actor(Actor.ClassGroup.PERSON, Actor.Proximity.MID, false, true),
                actor(Actor.ClassGroup.PERSON, Actor.Proximity.VERY_CLOSE, false, false),
                actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, true, true),
                actor(Actor.ClassGroup.ANIMAL, Actor.Proximity.CLOSE, false, true)), null, NO_SCENERY));
        assertTrue(ImpactClipSeverity.hasCloseOccupant(Arrays.asList(
                actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, true, true),
                actor(Actor.ClassGroup.PERSON, Actor.Proximity.CLOSE, false, true)), null, NO_SCENERY));
    }

    @Test
    public void unconfirmedVehicleOrBikeFlickerDoesNotCount() {
        assertFalse(ImpactClipSeverity.hasCloseOccupant(Arrays.asList(
                actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.VERY_CLOSE, false, false),
                actor(Actor.ClassGroup.BIKE, Actor.Proximity.VERY_CLOSE, false, false)), null, NO_SCENERY));
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true,
                Arrays.asList(actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.VERY_CLOSE, false, false)), null, NO_SCENERY));
    }

    @Test
    public void sceneryVehicleDoesNotCountButMovingOneDoes() {
        Actor parked = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.VERY_CLOSE, false, true);
        Set<Long> scenery = new HashSet<>(Collections.singleton(parked.actorId));
        assertFalse(ImpactClipSeverity.hasCloseOccupant(Arrays.asList(parked), null, scenery));
        // Without event evidence the caller's list+scenery set decide, as before.
        assertTrue(ImpactClipSeverity.hasCloseOccupant(Arrays.asList(parked), null, NO_SCENERY));
        // With the event's evidence the same mover needs its two-fresh-detection count.
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        evidence.observe(Arrays.asList(parked));
        assertFalse(ImpactClipSeverity.hasCloseOccupant(Arrays.asList(parked), evidence, NO_SCENERY));
        evidence.observe(Arrays.asList(reseen(parked)));
        assertTrue(ImpactClipSeverity.hasCloseOccupant(Arrays.asList(parked), evidence, NO_SCENERY));
    }

    @Test
    public void movingBikeMakesImpactCritical() {
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true,
                Arrays.asList(actor(Actor.ClassGroup.BIKE, Actor.Proximity.CLOSE, false, true)), null, NO_SCENERY));
    }

    @Test
    public void pendingImpactIsConsumedOnlyWithinTheWindow() {
        assertTrue(ImpactClipSeverity.isPendingFresh(10_000L, 10_000L));
        assertTrue(ImpactClipSeverity.isPendingFresh(10_000L, 10_000L + ImpactClipSeverity.PENDING_WINDOW_MS));
        assertFalse(ImpactClipSeverity.isPendingFresh(10_000L, 10_001L + ImpactClipSeverity.PENDING_WINDOW_MS));
        assertFalse(ImpactClipSeverity.isPendingFresh(0L, 10_000L));
    }


    @Test
    public void departedNoticeMoverStillMakesImpactCritical() {
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        // Two mover-qualifying snapshots: one alone can be an occlusion artifact over a parked car.
        Actor mover0 = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, false, true);
        evidence.observe(Arrays.asList(mover0));
        evidence.observe(Arrays.asList(reseen(mover0)));
        // The mover left and its track was pruned: the final actor list no longer has it.
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
    }

    @Test
    public void latchedMoverTurnedSceneryDoesNotCount() {
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        Actor parked = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.VERY_CLOSE, false, true);
        evidence.observe(Arrays.asList(parked));
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence,
                new HashSet<>(Collections.singleton(parked.actorId))));
    }

    @Test
    public void sceneryVerdictSeenMidEventOutlivesTheBufferWindow() {
        // The hero buffer's verdict window is replaced on every rotation. A mover the
        // buffer once judged scenery must stay excluded even when, at finalization,
        // the buffer no longer holds the id (an expired verdict must not resurrect it
        // as a close mover and flip the clip to CRITICAL).
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        Actor parked = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.VERY_CLOSE, false, true);
        evidence.observe(Arrays.asList(parked));
        evidence.latchScenery(parked.actorId);
        // Finalization: the passed set no longer contains the id (buffer window moved on).
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
        // A different id never latched as scenery still counts.
        Actor mover = new Actor(
                2L, Actor.ClassGroup.VEHICLE,
                1_000L, 2_000L,
                0L, 1_000L,
                1,
                Actor.Proximity.CLOSE, Actor.Proximity.CLOSE,
                Actor.Trend.STABLE,
                false, false,
                true, true, true,
                Actor.Severity.NOTICE,
                1_500L, 500L,
                0.8f,
                10, 10, 20, 20, 320, 240, 0, 10, 10, 20, 20, 0);
        evidence.observe(Arrays.asList(mover));
        evidence.observe(Arrays.asList(reseen(mover)));
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
    }

    @Test
    public void latchedSceneryActorStillInTheFinalListDoesNotCount() {
        // After a rotation the recreated buffer slot has not re-confirmed scenery yet:
        // the live verdict alone would judge the parked neighbour by an un-earned pass.
        // The latch must exclude an actor that is still in the final list too.
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        Actor parked = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.VERY_CLOSE, false, true);
        evidence.observe(Arrays.asList(parked));
        evidence.latchScenery(parked.actorId);
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Arrays.asList(parked), evidence, NO_SCENERY));
    }

    @Test
    public void revokingTheSceneryVerdictCountsTheActorAgain() {
        // A parked neighbour that starts moving and approaches must count again:
        // the latched exclusion is revoked on the observation that no longer reads static.
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        Actor neighbour = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, false, true);
        evidence.observe(Arrays.asList(neighbour));
        evidence.observe(Arrays.asList(reseen(neighbour)));
        evidence.latchScenery(neighbour.actorId);
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
        evidence.revokeScenery(neighbour.actorId);
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
    }

    @Test
    public void lastVerdictWinsOverTheLatchedScenery() {
        // A neighbour's car judged scenery while parked that then reverses toward the car
        // must count again from the FIRST mover-qualifying observation, not stay latched.
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        Actor neighbour = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, false, true);
        evidence.observe(Arrays.asList(neighbour));
        evidence.observe(Arrays.asList(reseen(neighbour)));
        evidence.latchScenery(neighbour.actorId);
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
        // The live snapshot now reads non-static: the latch follows the fresh verdict.
        // The engine's policy (latchSceneryVerdicts) revokes only on an escalation
        // past NOTICE; the mark follows that fresh verdict once it fires.
        evidence.revokeScenery(neighbour.actorId);
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
        // And a later scenery re-judgement re-latches it.
        evidence.latchScenery(neighbour.actorId);
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
    }

    @Test
    public void aMoverNeedsTwoSnapshots() {
        // One confirmed non-static snapshot can be an occlusion artifact over a parked
        // car whose static frames were never seen; two mover-qualifying snapshots count.
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        Actor mover = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, false, true);
        evidence.observe(Arrays.asList(mover));
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
        evidence.observe(Arrays.asList(reseen(mover)));
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
        // A person still counts on the first close snapshot.
        ImpactClipSeverity.CloseEvidence withPerson = new ImpactClipSeverity.CloseEvidence();
        withPerson.observe(Arrays.asList(actor(Actor.ClassGroup.PERSON, Actor.Proximity.CLOSE, false, true)));
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), withPerson, NO_SCENERY));
    }

    @Test
    public void aMoverStillInTheFinalListNeedsTwoSnapshotsToo() {
        // The same rule in the final-list path: a short clip with a single confirmed
        // non-static snapshot of a parked car (occluded on its static frames) must not
        // make the impact CRITICAL; two snapshots do.
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        Actor mover = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, false, true);
        evidence.observe(Arrays.asList(mover));
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Arrays.asList(mover), evidence, NO_SCENERY));
        evidence.observe(Arrays.asList(reseen(mover)));
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Arrays.asList(mover), evidence, NO_SCENERY));
        // A person in the final list still counts on the first close snapshot.
        ImpactClipSeverity.CloseEvidence withPerson = new ImpactClipSeverity.CloseEvidence();
        Actor person = actor(Actor.ClassGroup.PERSON, Actor.Proximity.CLOSE, false, true);
        withPerson.observe(Arrays.asList(person));
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Arrays.asList(person), withPerson, NO_SCENERY));
    }

    @Test
    public void evidenceIgnoresFlickersStaticsFarActorsAndAnimals() {
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        evidence.observe(Arrays.asList(
                actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.VERY_CLOSE, false, false),
                actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, true, true),
                actor(Actor.ClassGroup.BIKE, Actor.Proximity.MID, false, true),
                actor(Actor.ClassGroup.PERSON, Actor.Proximity.FAR, false, true),
                actor(Actor.ClassGroup.ANIMAL, Actor.Proximity.CLOSE, false, true)));
        assertFalse(evidence.hasCloseOccupant(NO_SCENERY));
    }

    @Test
    public void closePersonIsLatchedAndResetClearsEverything() {
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        evidence.observe(Arrays.asList(actor(Actor.ClassGroup.PERSON, Actor.Proximity.CLOSE, true, true)));
        assertTrue(evidence.hasCloseOccupant(NO_SCENERY));
        evidence.reset();
        assertFalse(evidence.hasCloseOccupant(NO_SCENERY));
        assertTrue(evidence.moverIds().isEmpty());
    }

    @Test
    public void impactOnlyWhenNothingElseJustifiedThePush() {
        // no classified actor
        assertTrue(ImpactClipSeverity.isImpactOnly(true, false, false, Actor.Severity.NOTICE));
        // classified but still NOTICE before the impact rule (distant pedestrian)
        assertTrue(ImpactClipSeverity.isImpactOnly(true, false, true, Actor.Severity.NOTICE));
        // a real ALERT or CRITICAL actor stands on its own
        assertFalse(ImpactClipSeverity.isImpactOnly(true, false, true, Actor.Severity.ALERT));
        assertFalse(ImpactClipSeverity.isImpactOnly(true, false, true, Actor.Severity.CRITICAL));
        // a strong-threat trigger justifies the push; no impact means no flag
        assertFalse(ImpactClipSeverity.isImpactOnly(true, true, true, Actor.Severity.NOTICE));
        assertFalse(ImpactClipSeverity.isImpactOnly(false, false, false, Actor.Severity.NOTICE));
    }

    private static final Set<Long> NO_SCENERY = Collections.<Long>emptySet();


    /** Same actor re-observed on a NEW detection (fresh lastSeenWallMs), the tracker's
     *  signal that it actually re-detected the object rather than re-emitting it. */

    @Test
    public void aRetainedActorReEmissionDoesNotInflateTheSnapshotCount() {
        // The tracker re-emits a retained actor on later snapshots with the SAME
        // lastSeenWallMs (no new detection); those repeats must not count.
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        Actor mover = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, false, true);
        evidence.observe(Arrays.asList(mover));
        for (int n = 0; n < 5; n++) evidence.observe(Arrays.asList(mover));
        assertEquals("re-emissions did not add a fresh detection", 1, evidence.moverSnapshotCount(mover.actorId));
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
        evidence.observe(Arrays.asList(reseen(mover)));
        assertEquals(2, evidence.moverSnapshotCount(mover.actorId));
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
    }

    @Test
    public void anEscalatedMoverCountsOnTheFirstSnapshot() {
        // A mover whose severity already escalated past NOTICE is real by definition
        // (the buffer never demotes an escalated actor); the two-snapshot rule must
        // not silence it when the clip ends before another inference.
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        Actor escalated = new Actor(
                3L, Actor.ClassGroup.VEHICLE,
                1_000L, 2_000L,
                0L, 1_000L,
                1,
                Actor.Proximity.CLOSE, Actor.Proximity.CLOSE,
                Actor.Trend.APPROACHING,
                false, false,
                true, true, true,
                Actor.Severity.ALERT,
                1_500L, 500L,
                0.80f,
                10, 10, 40, 20,
                320, 240, 0,
                10, 10, 40, 20,
                0);
        evidence.observe(Arrays.asList(escalated));
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList(), evidence, NO_SCENERY));
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Arrays.asList(escalated), evidence, NO_SCENERY));
    }

    @Test
    public void theFrozenEvidenceMatchesTheLiveVerdict() {
        ImpactClipSeverity.CloseEvidence evidence = new ImpactClipSeverity.CloseEvidence();
        Actor mover = actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, false, true);
        // A distinct id: the scenery latch is per id and the shared test helper fixes
        // actorId at 1, so build the parked neighbour with its own id.
        Actor parked = new Actor(
                9L, Actor.ClassGroup.VEHICLE,
                1_000L, 2_000L,
                0L, 1_000L,
                1,
                Actor.Proximity.VERY_CLOSE, Actor.Proximity.VERY_CLOSE,
                Actor.Trend.STABLE,
                false, false,
                true, true, true,
                Actor.Severity.NOTICE,
                1_500L, 500L,
                0.80f,
                10, 10, 40, 20,
                320, 240, 0,
                10, 10, 40, 20,
                0);
        evidence.observe(Arrays.asList(mover));
        evidence.observe(Arrays.asList(reseen(mover)));
        evidence.latchScenery(parked.actorId);
        ImpactClipSeverity.FrozenEvidence frozen = evidence.freeze();
        assertEquals("frozen sees the mover", Actor.Severity.CRITICAL,
                frozen.severityFloor(Collections.<Actor>emptyList(), NO_SCENERY));
        assertEquals("frozen excludes the latched scenery id", Actor.Severity.CRITICAL,
                frozen.severityFloor(Arrays.asList(parked), NO_SCENERY));
        // The frozen copy is immutable: the live latch's reset does not change it.
        evidence.reset();
        assertEquals("frozen still sees the mover it was taken with", Actor.Severity.CRITICAL,
                frozen.severityFloor(Collections.<Actor>emptyList(), NO_SCENERY));
        assertEquals("the reset live latch does not", Actor.Severity.ALERT,
                ImpactClipSeverity.apply(Actor.Severity.NOTICE, true,
                        Collections.<Actor>emptyList(), evidence, NO_SCENERY));
    }

    private static Actor reseen(Actor a) {
        return new Actor(
                a.actorId, a.classGroup,
                a.firstSeenWallMs, a.lastSeenWallMs + 1_000L,
                a.firstSeenRelMs, a.lastSeenRelMs + 1_000L,
                a.cameraMask,
                a.peakProximity, a.lastProximity,
                a.trend, a.isStatic, a.isStaticForTimeline,
                a.everMoved, a.everMovedTested, a.confirmed,
                a.peakSeverity, a.peakSeverityWallMs, a.peakSeverityRelMs,
                a.peakConfidence,
                a.peakBboxX, a.peakBboxY, a.peakBboxW, a.peakBboxH,
                a.peakBboxQuadW, a.peakBboxQuadH, a.peakCamera,
                a.lastBboxX, a.lastBboxY, a.lastBboxW, a.lastBboxH,
                a.lastCamera);
    }

    private static Actor actor(Actor.ClassGroup group, Actor.Proximity peak,
                               boolean staticForTimeline, boolean confirmed) {
        return new Actor(
                1L, group,
                1_000L, 2_000L,
                0L, 1_000L,
                1,
                peak, peak,
                Actor.Trend.STABLE,
                staticForTimeline, staticForTimeline,
                !staticForTimeline, true, confirmed,
                Actor.Severity.NOTICE,
                1_500L, 500L,
                0.80f,
                10, 10, 40, 20,
                320, 240, 0,
                10, 10, 40, 20,
                0);
    }
}
