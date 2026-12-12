package com.overdrive.app.surveillance.impact;

import com.overdrive.app.surveillance.Actor;

import java.util.List;

/**
 * Severity rule for the sentry clip that a confirmed parked impact started or extended.
 *
 * <p>Clip severity normally comes from the YOLO actors alone, so a knock from a car that
 * drives away (or anything unseen at night) would finish as NOTICE and stay silent. A
 * confirmed impact is an event in its own right: at least ALERT, and CRITICAL when a
 * person or vehicle was close to the car.
 */
public final class ImpactClipSeverity {

    private ImpactClipSeverity() {}

    /** Final severity of the clip given the actor-derived {@code peak}. */
    public static Actor.Severity apply(Actor.Severity peak, boolean impactTrigger,
                                       List<Actor> actors) {
        if (!impactTrigger) return peak;
        if (hasCloseOccupant(actors)) return Actor.Severity.CRITICAL;
        return peak == Actor.Severity.CRITICAL ? peak : Actor.Severity.ALERT;
    }

    /**
     * A confirmed person, or a moving vehicle, that came CLOSE or VERY_CLOSE. Parked
     * neighbours (static non-persons) and one or two frame person flickers do not count.
     */
    static boolean hasCloseOccupant(List<Actor> actors) {
        if (actors == null) return false;
        for (Actor a : actors) {
            if (a == null || a.peakProximity == null) continue;
            if (a.peakProximity.ordinal() > Actor.Proximity.CLOSE.ordinal()) continue;
            if (a.classGroup == Actor.ClassGroup.PERSON) {
                if (a.confirmed) return true;
            } else if (a.classGroup == Actor.ClassGroup.VEHICLE && !a.isStaticForTimeline) {
                return true;
            }
        }
        return false;
    }
}
