package com.overdrive.app.server.timeline;

import java.util.Collection;

/**
 * Which 360 clip (leader) owns a factory-dashcam clip (follower), from wall-clock spans only:
 * the largest overlap wins, and only when it covers at least half of the follower.
 */
public final class PairRules {

    enum Role { LEADER, FOLLOWER, NONE }

    private PairRules() {}

    static final class Clip {
        final String id;
        final Role role;
        final long start;
        /** null when the duration is unknown. */
        final Long end;

        Clip(String id, Role role, long start, Long end) {
            this.id = id;
            this.role = role;
            this.start = start;
            this.end = end;
        }

        boolean usable() {
            return id != null && end != null && end > start;
        }
    }

    static final class Owner {
        final String leaderId;
        final long overlapMs;

        Owner(String leaderId, long overlapMs) {
            this.leaderId = leaderId;
            this.overlapMs = overlapMs;
        }
    }

    /** From the filename prefix only: the index files dvr_p_ under 'sentry'. */
    static Role roleOf(String fileName) {
        if (fileName == null) return Role.NONE;
        SpanRules.Kind kind = SpanRules.kindOf(fileName, null);
        if (kind == SpanRules.Kind.OEM || kind == SpanRules.Kind.OEM_PARKED) return Role.FOLLOWER;
        return kind == SpanRules.Kind.NORMAL || kind == SpanRules.Kind.EVENT
                || kind == SpanRules.Kind.PROXIMITY ? Role.LEADER : Role.NONE;
    }

    /** SQL for roleOf(alias.filename) == LEADER. SUBSTRING, not LIKE: '_' is a LIKE wildcard. */
    public static String leaderSql(String alias) {
        String name = alias + ".filename";
        return "(SUBSTRING(" + name + ", 1, 3) = 'cam' OR SUBSTRING(" + name + ", 1, 6) = 'event_'"
                + " OR SUBSTRING(" + name + ", 1, 10) = 'proximity_')";
    }

    static long overlapMs(long s1, long e1, long s2, long e2) {
        return Math.max(0L, Math.min(e1, e2) - Math.max(s1, s2));
    }

    /**
     * Ties go to the earlier leader start, then the smaller id, so input order never matters.
     * Null when no leader covers half the follower: a 4-9 s tail never chains it to the next clip.
     */
    static Owner ownerOf(Clip follower, Collection<Clip> candidates) {
        if (follower == null || follower.role != Role.FOLLOWER || !follower.usable()
                || candidates == null) {
            return null;
        }
        Clip best = null;
        long bestOverlap = 0L;
        for (Clip c : candidates) {
            if (c == null || c.role != Role.LEADER || !c.usable()) continue;
            long overlap = overlapMs(follower.start, follower.end, c.start, c.end);
            if (overlap <= 0L) continue;
            if (best == null || overlap > bestOverlap || (overlap == bestOverlap && (c.start < best.start
                    || c.start == best.start && c.id.compareTo(best.id) < 0))) {
                best = c;
                bestOverlap = overlap;
            }
        }
        // Spans are at most 6 h, so this cannot overflow; exactly half passes.
        if (best == null || 2L * bestOverlap < follower.end - follower.start) return null;
        return new Owner(best.id, bestOverlap);
    }
}
