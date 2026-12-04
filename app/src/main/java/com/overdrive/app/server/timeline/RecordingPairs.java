package com.overdrive.app.server.timeline;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * recording_pairs upkeep: each factory-dashcam clip's owning 360 clip ({@link PairRules}), from
 * the stored spans. A leader on an offline volume keeps its followers.
 */
final class RecordingPairs {

    static final String META_KEY = "pairs_backfill";
    static final String DONE = "done";
    static final int BACKFILL_PAGE = 500;

    // Spans overlapping (start, end): none is longer than MAX_DURATION_MS, which bounds the range.
    private static final String WINDOW = "SELECT t.recording_id, r.filename, t.tl_start_ms,"
            + " t.tl_end_ms FROM recording_timeline t LEFT JOIN recordings r"
            + " ON r.recording_id = t.recording_id"
            + " WHERE t.tl_start_ms >= ? AND t.tl_start_ms < ? AND t.tl_end_ms > ?"
            + " AND t.tl_failed = FALSE AND r.recording_id IS NOT NULL";

    private RecordingPairs() {}

    /** In the span write's transaction, once the clip's new span is stored. */
    static void afterWrite(Connection c, String id, String fileName, long start, Long end)
            throws Exception {
        PairRules.Role role = PairRules.roleOf(fileName);
        if (role == PairRules.Role.FOLLOWER) {
            recompute(c, id, null);
        } else if (role == PairRules.Role.LEADER) {
            // Its current followers cover the old span; the window covers the new one.
            Set<String> followers = new LinkedHashSet<>(followersOf(c, id));
            if (end != null && end > start) {
                // Under half a follower (a 4-9 s tail) it can neither own it nor change its owner.
                List<PairRules.Clip> self = Collections.singletonList(
                        new PairRules.Clip(id, PairRules.Role.LEADER, start, end));
                for (PairRules.Clip clip : window(c, start, end, null)) {
                    if (PairRules.ownerOf(clip, self) != null) followers.add(clip.id);
                }
            }
            for (String follower : followers) recompute(c, follower, null);
        }
    }

    /** Before a row delete or a failed span: re-homes its followers without it. Never throws. */
    static void drop(Connection c, String id) {
        try {
            if (c == null || id == null) return;
            delete(c, "follower_id", id);
            List<String> followers = followersOf(c, id);
            if (followers.isEmpty()) return;
            delete(c, "leader_id", id);
            // The clip's own rows still exist, so it is excluded by id.
            for (String follower : followers) recompute(c, follower, id);
        } catch (Throwable ignored) {
            // The hourly orphan sweep removes what is left.
        }
    }

    static void recompute(Connection c, String followerId, String excludedLeaderId)
            throws Exception {
        PairRules.Clip follower = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT t.recording_id, r.filename,"
                + " t.tl_start_ms, t.tl_end_ms FROM recording_timeline t JOIN recordings r"
                + " ON r.recording_id = t.recording_id"
                + " WHERE t.recording_id = ? AND t.tl_failed = FALSE")) {
            ps.setString(1, followerId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) follower = read(rs);
            }
        }
        PairRules.Owner owner = null;
        if (follower != null && follower.role == PairRules.Role.FOLLOWER && follower.usable()) {
            owner = PairRules.ownerOf(follower,
                    window(c, follower.start, follower.end, excludedLeaderId));
        }
        if (owner == null) {
            delete(c, "follower_id", followerId);
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("MERGE INTO recording_pairs"
                + " (follower_id, leader_id, overlap_ms) KEY(follower_id) VALUES (?, ?, ?)")) {
            ps.setString(1, followerId);
            ps.setString(2, owner.leaderId);
            ps.setLong(3, owner.overlapMs);
            ps.executeUpdate();
        }
    }

    private static List<PairRules.Clip> window(Connection c, long start, long end,
                                               String excludedId) throws Exception {
        List<PairRules.Clip> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(WINDOW)) {
            ps.setLong(1, start - SpanRules.MAX_DURATION_MS);
            ps.setLong(2, end);
            ps.setLong(3, start);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    PairRules.Clip clip = read(rs);
                    if (clip != null && !clip.id.equals(excludedId)) out.add(clip);
                }
            }
        }
        return out;
    }

    // Columns: recording_id, filename, tl_start_ms, tl_end_ms.
    private static PairRules.Clip read(ResultSet rs) throws Exception {
        String id = rs.getString(1);
        String fileName = rs.getString(2);
        long start = rs.getLong(3);
        if (rs.wasNull() || id == null) return null;
        long end = rs.getLong(4);
        return new PairRules.Clip(id, PairRules.roleOf(fileName), start, rs.wasNull() ? null : end);
    }

    private static List<String> followersOf(Connection c, String leaderId) throws Exception {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT follower_id FROM recording_pairs WHERE leader_id = ?")) {
            ps.setString(1, leaderId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        }
        return out;
    }

    private static void delete(Connection c, String column, String id) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM recording_pairs WHERE " + column + " = ?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        }
    }

    // ------------------------------------------------------------------ backfill

    /**
     * Pairs clips enriched before this table existed: one page per call, one short hold per
     * follower. True once done; false to resume from the stored cursor on a later pass.
     */
    static boolean backfillStep() {
        final String from = TimelineDb.sql("timeline pairs backfill", null, RecordingPairs::cursor);
        if (from == null || DONE.equals(from)) return DONE.equals(from);
        final List<String> ids = new ArrayList<>();
        final String next = TimelineDb.sql("timeline pairs backfill", null, c -> {
            ids.clear();
            return backfillPage(c, from, BACKFILL_PAGE, ids);
        });
        if (next == null) return false;
        for (int i = 0; i < ids.size(); i++) {
            final String id = ids.get(i);
            Boolean ok = TimelineDb.sql("timeline pairs backfill", Boolean.FALSE, c -> {
                recompute(c, id, null);
                return Boolean.TRUE;
            });
            if (!ok) return false;
            if ((i + 1) % TimelineEnricher.BATCH == 0) TimelineEnricher.pause();
        }
        return DONE.equals(TimelineDb.sql("timeline pairs backfill", null, c -> saveCursor(c, next)));
    }

    /** Adds the dashcam clips of the page after {@code after} to {@code out}; DONE past the end. */
    static String backfillPage(Connection c, String after, int pageSize, List<String> out)
            throws Exception {
        String last = null;
        // The derived page bounds the scan, as in TimelineEnricher.sweepAll.
        try (PreparedStatement ps = c.prepareStatement("SELECT k.recording_id, r.filename FROM"
                + " (SELECT recording_id FROM recording_timeline WHERE recording_id > ?"
                + " ORDER BY recording_id LIMIT " + pageSize + ") k"
                + " LEFT JOIN recordings r ON r.recording_id = k.recording_id"
                + " ORDER BY k.recording_id")) {
            ps.setString(1, after);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    last = rs.getString(1);
                    if (PairRules.roleOf(rs.getString(2)) == PairRules.Role.FOLLOWER) out.add(last);
                }
            }
        }
        return last != null ? last : DONE;
    }

    /** The stored backfill cursor: "" before the first page, DONE at the end. */
    static String cursor(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT meta_value FROM recordings_meta WHERE meta_key = ?")) {
            ps.setString(1, META_KEY);
            try (ResultSet rs = ps.executeQuery()) {
                String value = rs.next() ? rs.getString(1) : null;
                return value != null ? value : "";
            }
        }
    }

    static String saveCursor(Connection c, String value) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "MERGE INTO recordings_meta KEY(meta_key) VALUES (?, ?)")) {
            ps.setString(1, META_KEY);
            ps.setString(2, value);
            ps.executeUpdate();
        }
        return value;
    }
}
