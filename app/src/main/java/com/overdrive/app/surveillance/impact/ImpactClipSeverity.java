package com.overdrive.app.surveillance.impact;

import com.overdrive.app.surveillance.Actor;

import java.util.List;
import java.util.Set;

/**
 * Severity rule for the sentry clip that a confirmed parked impact started or extended.
 *
 * <p>Clip severity normally comes from the YOLO actors alone, so a knock from a car that
 * drives away (or anything unseen at night) would finish as NOTICE and stay silent. A
 * confirmed impact is an event in its own right: at least ALERT, and CRITICAL when a
 * person or vehicle was close to the car.
 */
public final class ImpactClipSeverity {

    /** How long an impact waits for the start it requested; slow storage resolves fit inside. */
    static final long PENDING_WINDOW_MS = 5_000L;

    private ImpactClipSeverity() {}

    /** True when an impact stamped at {@code pendingAtMs} (0 = none) may still mark a clip starting now. */
    public static boolean isPendingFresh(long pendingAtMs, long nowMs) {
        return pendingAtMs > 0 && nowMs - pendingAtMs <= PENDING_WINDOW_MS;
    }

    /** Final severity of the clip given the actor-derived {@code peak}. */
    public static Actor.Severity apply(Actor.Severity peak, boolean impactTrigger,
                                       List<Actor> actors, Set<Long> sceneryIds) {
        if (!impactTrigger) return peak;
        if (hasCloseOccupant(actors, sceneryIds)) return Actor.Severity.CRITICAL;
        return peak == Actor.Severity.CRITICAL ? peak : Actor.Severity.ALERT;
    }

    /**
     * A confirmed person, or a moving vehicle or bike, that came CLOSE or VERY_CLOSE. A mover
     * is confirmed, not timeline-static and not hero-buffer scenery ({@code sceneryIds}, the
     * engine's mover rule), so a parked neighbour or a one or two frame flicker does not count.
     */
    static boolean hasCloseOccupant(List<Actor> actors, Set<Long> sceneryIds) {
        if (actors == null) return false;
        for (Actor a : actors) {
            if (a == null || a.peakProximity == null || !a.confirmed) continue;
            if (a.peakProximity.ordinal() > Actor.Proximity.CLOSE.ordinal()) continue;
            if (a.classGroup == Actor.ClassGroup.PERSON) return true;
            if ((a.classGroup == Actor.ClassGroup.VEHICLE || a.classGroup == Actor.ClassGroup.BIKE)
                    && !a.isStaticForTimeline
                    && (sceneryIds == null || !sceneryIds.contains(a.actorId))) {
                return true;
            }
        }
        return false;
    }
}
