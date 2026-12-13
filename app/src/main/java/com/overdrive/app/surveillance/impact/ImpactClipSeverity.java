package com.overdrive.app.surveillance.impact;

import com.overdrive.app.surveillance.Actor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
                                       List<Actor> actors, CloseEvidence evidence,
                                       Set<Long> sceneryIds) {
        if (!impactTrigger) return peak;
        if (hasCloseOccupant(actors, evidence, sceneryIds)
                || (evidence != null && evidence.hasCloseOccupant(sceneryIds))) {
            return Actor.Severity.CRITICAL;
        }
        return peak == Actor.Severity.CRITICAL ? peak : Actor.Severity.ALERT;
    }

    /** The higher of {@code peak} and {@code floor}; either may be null. */
    public static Actor.Severity raiseTo(Actor.Severity peak, Actor.Severity floor) {
        if (floor == null) return peak;
        return peak == null || floor.ordinal() > peak.ordinal() ? floor : peak;
    }

    /**
     * True when the clip's push exists only because of the impact: no strong-threat trigger, and
     * either no classified actor or a severity that was still NOTICE before the impact rule ran.
     */
    public static boolean isImpactOnly(boolean impactTrigger, boolean strongThreat,
                                       boolean threatClassified, Actor.Severity sevBeforeImpact) {
        return impactTrigger && !strongThreat
                && (!threatClassified || sevBeforeImpact == null
                        || sevBeforeImpact == Actor.Severity.NOTICE);
    }

    /**
     * A confirmed person, or a moving vehicle or bike, that came CLOSE or VERY_CLOSE. A mover
     * is confirmed, not timeline-static and not hero-buffer scenery ({@code sceneryIds}, the
     * snapshot the final paths use) nor latched as scenery this event ({@code evidence}, the
     * "last verdict wins" latch). An actor still present in the list must go through the same
     * exclusions: after a rotation the recreated buffer slot has not re-confirmed scenery
     * yet, so the live verdict alone would judge a parked neighbour by an un-earned pass.
     */
    static boolean hasCloseOccupant(List<Actor> actors, CloseEvidence evidence, Set<Long> sceneryIds) {
        if (actors == null) return false;
        for (Actor a : actors) {
            if (isCloseConfirmed(a) && (a.classGroup == Actor.ClassGroup.PERSON || isMover(a, evidence, sceneryIds))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCloseConfirmed(Actor a) {
        return a != null && a.confirmed && a.peakProximity != null
                && a.peakProximity.ordinal() <= Actor.Proximity.CLOSE.ordinal();
    }

    private static boolean isMover(Actor a, CloseEvidence evidence, Set<Long> sceneryIds) {
        return (a.classGroup == Actor.ClassGroup.VEHICLE || a.classGroup == Actor.ClassGroup.BIKE)
                && !a.isStaticForTimeline
                // The same two-snapshot rule as the latched path: a single confirmed
                // non-static snapshot can be an occlusion artifact over a parked car
                // whose static frames were never seen. Without event evidence (pure
                // list, tests) the caller's own semantics apply.
                && (evidence == null
                        || evidence.moverSnapshotCount(a.actorId) >= CloseEvidence.MOVER_MIN_SNAPSHOTS)
                && (evidence == null || !evidence.isLatchedScenery(a.actorId))
                && (sceneryIds == null || !sceneryIds.contains(a.actorId));
    }

    /**
     * Close-occupant evidence latched for the whole event. The actor tracker prunes a departed
     * track after about 8 s and the event-peak map keeps a non-person only above NOTICE, so a
     * close mover that stayed NOTICE and left before finalization is otherwise lost. Movers are
     * kept by id so the scenery verdict can still exclude them at finalization.
     */
    public static final class CloseEvidence {
        private final Set<Long> moverIds = ConcurrentHashMap.newKeySet();
        /** Ids the hero buffer ever judged scenery this event, latched permanently: the
         * buffer's verdict window is replaced on every rotation, so re-consulting it at
         * finalization would resurrect an expired id as a close mover (false CRITICAL). */
        private final Set<Long> sceneryIds = ConcurrentHashMap.newKeySet();
        /** Snapshot count per mover id: a single confirmed non-static snapshot can be an
         * occlusion artifact over a parked car, so a mover needs two observations. */
        private final Map<Long, Integer> moverSeen = new ConcurrentHashMap<>();
        private volatile boolean person;

        /** A non-person needs this many mover-qualifying snapshots to count as close-occupant evidence. */
        static final int MOVER_MIN_SNAPSHOTS = 2;

        public void observe(List<Actor> actors) {
            if (actors == null) return;
            for (Actor a : actors) {
                if (!isCloseConfirmed(a)) continue;
                if (a.classGroup == Actor.ClassGroup.PERSON) {
                    person = true;
                } else if (isMover(a, null, null)) {
                    // One confirmed non-static snapshot can be an occlusion artifact
                    // over a parked car (its static frames never seen); a mover needs
                    // two observations.
                    if (moverSeen.merge(a.actorId, 1, Integer::sum) >= MOVER_MIN_SNAPSHOTS) {
                        moverIds.add(a.actorId);
                    }
                }
            }
        }

        /**
         * "Last verdict wins" is driven by the ENGINE, not here: the buffer reports a
         * parked car live whenever motion overlaps its box, so a plain live verdict must
         * not clear the mark (see the engine's latchSceneryVerdicts — the mark clears
         * only when the actor escalates past NOTICE). This helper exists for that policy.
         */
        public void latchScenery(long id) {
            sceneryIds.add(id);
        }

        /**
         * A later observation of the same id that no longer reads static-and-non-threat
         * revokes the latched verdict. Callers apply the escalation gate: only a real
         * mover (severity past NOTICE) may revoke, or box-overlap motion would clear
         * parked neighbours and every later snapshot would count toward the mover rule.
         */
        public void revokeScenery(long id) {
            sceneryIds.remove(id);
        }

        public void reset() {
            moverIds.clear();
            sceneryIds.clear();
            moverSeen.clear();
            person = false;
        }

        /** Latched mover ids, so the caller can compute their scenery verdict before it is wiped. */
        public Set<Long> moverIds() {
            return moverIds;
        }

        /** Scenery verdicts latched while the buffer still held them. */
        public Set<Long> sceneryEverIds() {
            return sceneryIds;
        }

        /** How many mover-qualifying snapshots this id was observed in. */
        public int moverSnapshotCount(long id) {
            Integer n = moverSeen.get(id);
            return n == null ? 0 : n;
        }

        boolean isLatchedScenery(long id) {
            return sceneryIds.contains(id);
        }

        boolean hasCloseOccupant(Set<Long> sceneryIds) {
            if (person) return true;
            for (Long id : moverIds) {
                if (this.sceneryIds.contains(id)) continue;
                if (sceneryIds == null || !sceneryIds.contains(id)) return true;
            }
            return false;
        }
    }
}
