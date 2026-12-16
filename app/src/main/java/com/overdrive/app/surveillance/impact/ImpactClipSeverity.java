package com.overdrive.app.surveillance.impact;

import com.overdrive.app.surveillance.Actor;

import java.util.HashMap;
import java.util.HashSet;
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
        if (!(a.classGroup == Actor.ClassGroup.VEHICLE || a.classGroup == Actor.ClassGroup.BIKE)
                || a.isStaticForTimeline
                || (sceneryIds != null && sceneryIds.contains(a.actorId))) {
            return false;
        }
        if (evidence == null) return true;   // caller supplies its own semantics
        // Same rule as the latched path: an escalated mover is real by definition;
        // a NOTICE mover needs the two-fresh-detection count. A close mover the
        // latch never counted still reads through here when it escalated, so a
        // fast real mover is not silenced by the counter.
        if (a.peakSeverity != null
                && a.peakSeverity.ordinal() > Actor.Severity.NOTICE.ordinal()) {
            return !evidence.isLatchedScenery(a.actorId);
        }
        return evidence.moverSnapshotCount(a.actorId) >= CloseEvidence.MOVER_MIN_SNAPSHOTS
                && !evidence.isLatchedScenery(a.actorId);
    }

    /**
     * Immutable point-in-time copy for the rotation flush: the caller freezes the
     * evidence when it schedules the sidecar write, so a concurrently-observing
     * AI thread cannot mix a stale actor list with a newer mover count.
     */
    public static final class FrozenEvidence {
        private final Set<Long> moverIds;
        private final Set<Long> sceneryIds;
        private final Map<Long, Integer> moverSeen;
        private final boolean person;

        FrozenEvidence(Set<Long> moverIds, Set<Long> sceneryIds,
                       Map<Long, Integer> moverSeen, boolean person) {
            this.moverIds = new HashSet<>(moverIds);
            this.sceneryIds = new HashSet<>(sceneryIds);
            this.moverSeen = new HashMap<>(moverSeen);
            this.person = person;
        }

        /** Severity floor from the frozen state; same rule as {@link #apply}. */
        public Actor.Severity severityFloor(java.util.List<Actor> actors, Set<Long> liveSceneryIds) {
            if (person || hasFrozenCloseOccupant(actors, liveSceneryIds)) {
                return Actor.Severity.CRITICAL;
            }
            return Actor.Severity.ALERT;
        }

        private boolean hasFrozenCloseOccupant(java.util.List<Actor> actors, Set<Long> liveSceneryIds) {
            if (actors != null) {
                for (Actor a : actors) {
                    if (!a.confirmed || a.peakProximity == null
                            || a.peakProximity.ordinal() > Actor.Proximity.CLOSE.ordinal()) continue;
                    if (a.classGroup == Actor.ClassGroup.PERSON) return true;
                    if ((a.classGroup == Actor.ClassGroup.VEHICLE || a.classGroup == Actor.ClassGroup.BIKE)
                            && !a.isStaticForTimeline
                            && !sceneryIds.contains(a.actorId)
                            && (liveSceneryIds == null || !liveSceneryIds.contains(a.actorId))
                            && isFrozenMover(a)) {
                        return true;
                    }
                }
            }
            for (Long id : moverIds) {
                if (!sceneryIds.contains(id)
                        && (liveSceneryIds == null || !liveSceneryIds.contains(id))) return true;
            }
            return false;
        }

        private boolean isFrozenMover(Actor a) {
            if (moverIds.contains(a.actorId)) return true;
            // The escalated rule survives freezing: a mover that escalated past
            // NOTICE is real by definition.
            if (a.peakSeverity != null
                    && a.peakSeverity.ordinal() > Actor.Severity.NOTICE.ordinal()) return true;
            Integer n = moverSeen.get(a.actorId);
            return n != null && n >= CloseEvidence.MOVER_MIN_SNAPSHOTS;
        }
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
        /** Wall-clock of the last snapshot counted per mover id: the tracker re-emits a
         * retained actor on later snapshots (same lastSeenWallMs) without a new detection,
         * and those repeats must not inflate the count. */
        private final Map<Long, Long> moverSeenAt = new ConcurrentHashMap<>();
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
                    // An escalated mover is real by definition (the buffer never demotes
                    // an actor past NOTICE, so the occlusion-artefact concern does not
                    // apply); one snapshot is enough. A NOTICE mover needs two NEW
                    // detections (a fresh lastSeenWallMs each): the tracker re-emits a
                    // retained actor on later snapshots without re-detecting it, and a
                    // single confirmed non-static frame can be an occlusion artifact
                    // over a parked car whose static frames were never seen.
                    if (a.peakSeverity != null
                            && a.peakSeverity.ordinal() > Actor.Severity.NOTICE.ordinal()) {
                        moverIds.add(a.actorId);
                        continue;
                    }
                    Long lastAt = moverSeenAt.get(a.actorId);
                    if (lastAt != null && lastAt.longValue() == a.lastSeenWallMs) continue;
                    moverSeenAt.put(a.actorId, a.lastSeenWallMs);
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
            moverSeenAt.clear();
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


        /** Immutable copy of the current evidence (see {@link FrozenEvidence}). */
        public FrozenEvidence freeze() {
            return new FrozenEvidence(moverIds, sceneryIds, moverSeen, person);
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
