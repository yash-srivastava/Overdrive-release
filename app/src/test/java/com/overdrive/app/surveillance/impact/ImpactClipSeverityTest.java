package com.overdrive.app.surveillance.impact;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.surveillance.Actor;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

public class ImpactClipSeverityTest {

    @Test
    public void nonImpactClipKeepsActorSeverity() {
        assertEquals(Actor.Severity.NOTICE, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, false,
                Arrays.asList(actor(Actor.ClassGroup.PERSON, Actor.Proximity.VERY_CLOSE, false, true))));
    }

    @Test
    public void impactWithNoActorIsAtLeastAlert() {
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, Collections.<Actor>emptyList()));
        assertEquals(Actor.Severity.ALERT, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true, null));
    }

    @Test
    public void impactNeverLowersAnActorCritical() {
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.CRITICAL, true, Collections.<Actor>emptyList()));
    }

    @Test
    public void closePersonOrMovingVehicleMakesImpactCritical() {
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true,
                Arrays.asList(actor(Actor.ClassGroup.PERSON, Actor.Proximity.CLOSE, false, true))));
        assertEquals(Actor.Severity.CRITICAL, ImpactClipSeverity.apply(
                Actor.Severity.NOTICE, true,
                Arrays.asList(actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.VERY_CLOSE, false, true))));
    }

    @Test
    public void distantFlickeringOrParkedActorsStayAlert() {
        assertFalse(ImpactClipSeverity.hasCloseOccupant(Arrays.asList(
                actor(Actor.ClassGroup.PERSON, Actor.Proximity.MID, false, true),
                actor(Actor.ClassGroup.PERSON, Actor.Proximity.VERY_CLOSE, false, false),
                actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, true, true),
                actor(Actor.ClassGroup.ANIMAL, Actor.Proximity.CLOSE, false, true))));
        assertTrue(ImpactClipSeverity.hasCloseOccupant(Arrays.asList(
                actor(Actor.ClassGroup.VEHICLE, Actor.Proximity.CLOSE, true, true),
                actor(Actor.ClassGroup.PERSON, Actor.Proximity.CLOSE, false, true))));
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
