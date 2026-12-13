package com.overdrive.app.surveillance;

import com.overdrive.app.notifications.NotificationGate;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-event record of the classified actors seen on each camera, for the final
 * notification's severity floor ({@link NotificationGate#applyMotionEvidenceFloor}).
 * It is fed from every actor snapshot, so an actor that left before the event ended
 * (tracks are pruned after ~8 s, and a non-person at NOTICE is never retained in
 * {@code eventPeakActors}) still counts as classified evidence on its camera.
 * <p>
 * Writers run on the AI thread (generation-checked by the caller) and the reader on the
 * stop path; each entry is one id mapped to its camera bits, so a concurrent map is enough.
 */
final class TriggerCameraEvidence {

    private static final int CAMERA_BITS = 0x0F;
    private static final int PERSON_BIT = 0x10;

    /** actorId -> cameras it was seen on (bits 0-3), plus {@link #PERSON_BIT} for a confirmed person. */
    private final Map<Long, Integer> seen = new ConcurrentHashMap<>();
    /** Ids the hero buffer ever judged scenery this event, latched permanently: the buffer's
     * verdict window is replaced on every rotation, so re-consulting it at finalization would
     * resurrect an expired id as classified evidence and cancel the floor without any new
     * motion evidence. */
    private final Set<Long> sceneryEver = ConcurrentHashMap.newKeySet();

    /**
     * Applies the same filters as the final-notification count loops: static non-persons,
     * unconfirmed actors, low-confidence far NOTICE objects and FAR non-persons are not
     * classified evidence, and a non-person counts only when confirmed — the mover rule the
     * impact severity uses, so a one-frame vehicle flicker on the trigger camera cannot
     * cancel the floor. FAR non-persons are excluded because passing traffic at the back
     * of the trigger camera's frame is exactly the noise the floor exists to stop; a
     * person is kept at any proximity (a confirmed person on the trigger camera is the
     * threat the floor protects). A non-person that later turns static or low-confidence
     * is dropped again, so the verdict is the last one the tracker reached.
     */
    void observe(Actor a) {
        if (a == null) return;
        boolean person = a.classGroup == Actor.ClassGroup.PERSON;
        boolean counts = person
                ? a.confirmed
                : a.confirmed && !a.isStaticForTimeline && !Actor.suppressFromSummary(a)
                        && a.peakProximity != Actor.Proximity.FAR;
        if (!counts) {
            if (!person) seen.remove(a.actorId);
            return;
        }
        int bits = (a.cameraMask & CAMERA_BITS) | (person ? PERSON_BIT : 0);
        if (bits != 0) seen.merge(a.actorId, bits, (old, add) -> old | add);
    }

    /** Latches a hero-buffer scenery verdict for {@code id} for the rest of the event. */
    void latchScenery(long id) {
        sceneryEver.add(id);
    }

    /**
     * A later observation of the same id that no longer reads static-and-non-threat
     * revokes the latched verdict: a parked neighbour that starts moving (and
     * approaches) must count again, from both the latch and the final scenery
     * snapshot, and the impact rule must be able to see it too.
     */
    void revokeScenery(long id) {
        sceneryEver.remove(id);
    }

    /**
     * "Last verdict wins" against the live buffer: a snapshot the live verdict counts
     * as scenery latches the id; one it counts as a mover revokes it. The latch only
     * bridges the window where the buffer has lost the id entirely, so the final
     * scenery snapshot tracks the freshest verdict and the headline of a later alert
     * can name a formerly parked car that now threatens the car.
     */
    void observeSceneryVerdict(long id, boolean sceneryNow) {
        if (sceneryNow) latchScenery(id);
        else revokeScenery(id);
    }

    /** Ids latched as scenery, for the final scenery snapshot. */
    java.util.Set<Long> sceneryEverIds() {
        return sceneryEver;
    }

    void clear() {
        seen.clear();
        sceneryEver.clear();
    }

    /** Non-person ids latched so far, so the caller can ask the hero buffer whether they are scenery. */
    java.util.List<Long> nonPersonIds() {
        java.util.List<Long> ids = new java.util.ArrayList<>();
        for (Map.Entry<Long, Integer> e : seen.entrySet()) {
            if ((e.getValue() & PERSON_BIT) == 0) ids.add(e.getKey());
        }
        return ids;
    }

    /** Classified actors seen on a camera in {@code triggerQuadMask}, minus scenery. */
    int actors(int triggerQuadMask, Set<Long> sceneryIds) {
        int n = 0;
        for (Map.Entry<Long, Integer> e : seen.entrySet()) {
            if (counts(e, triggerQuadMask, sceneryIds)) n++;
        }
        return n;
    }

    /** A confirmed person was seen on a camera in {@code triggerQuadMask}. */
    boolean person(int triggerQuadMask, Set<Long> sceneryIds) {
        for (Map.Entry<Long, Integer> e : seen.entrySet()) {
            if ((e.getValue() & PERSON_BIT) != 0 && counts(e, triggerQuadMask, sceneryIds)) return true;
        }
        return false;
    }

    private boolean counts(Map.Entry<Long, Integer> e, int triggerQuadMask, Set<Long> sceneryIds) {
        return NotificationGate.seenOnTriggerCamera(e.getValue() & CAMERA_BITS, triggerQuadMask)
                && !sceneryEver.contains(e.getKey())
                && (sceneryIds == null || !sceneryIds.contains(e.getKey()));
    }
}
