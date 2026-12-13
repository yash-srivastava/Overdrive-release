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

    /**
     * Applies the same filters as the final-notification count loops: static non-persons,
     * unconfirmed persons and low-confidence far NOTICE objects are not classified evidence,
     * and a non-person counts only when confirmed — the mover rule the impact severity
     * uses, so a one-frame vehicle flicker on the trigger camera cannot cancel the floor.
     * A non-person that later turns static or low-confidence is dropped again, so the
     * verdict is the last one the tracker reached, as it was when the loops read the
     * live snapshot.
     */
    void observe(Actor a) {
        if (a == null) return;
        boolean person = a.classGroup == Actor.ClassGroup.PERSON;
        boolean counts = person
                ? a.confirmed
                : a.confirmed && !a.isStaticForTimeline && !Actor.suppressFromSummary(a);
        if (!counts) {
            if (!person) seen.remove(a.actorId);
            return;
        }
        int bits = (a.cameraMask & CAMERA_BITS) | (person ? PERSON_BIT : 0);
        if (bits != 0) seen.merge(a.actorId, bits, (old, add) -> old | add);
    }

    void clear() {
        seen.clear();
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

    private static boolean counts(Map.Entry<Long, Integer> e, int triggerQuadMask, Set<Long> sceneryIds) {
        return NotificationGate.seenOnTriggerCamera(e.getValue() & CAMERA_BITS, triggerQuadMask)
                && (sceneryIds == null || !sceneryIds.contains(e.getKey()));
    }
}
