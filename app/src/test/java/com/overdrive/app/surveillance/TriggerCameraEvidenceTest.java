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
        return actor(id, Actor.ClassGroup.VEHICLE, cameraMask, staticForTimeline, confirmed);
    }

    private static Actor person(long id, int cameraMask, boolean confirmed) {
        return actor(id, Actor.ClassGroup.PERSON, cameraMask, false, confirmed);
    }

    private static Actor actor(long id, Actor.ClassGroup group, int cameraMask,
                               boolean staticForTimeline, boolean confirmed) {
        return new Actor(id, group, 1, 1000, 0, 1000, cameraMask,
                Actor.Proximity.CLOSE, Actor.Proximity.CLOSE, Actor.Trend.STABLE,
                staticForTimeline, staticForTimeline, !staticForTimeline, true, confirmed,
                NOTICE, 1000, 1000, 0.8f,
                10, 10, 20, 20, 320, 240, 0, 10, 10, 20, 20, 0);
    }
}
