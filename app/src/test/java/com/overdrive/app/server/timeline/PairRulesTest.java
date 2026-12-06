package com.overdrive.app.server.timeline;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.junit.Test;

public class PairRulesTest {
    private static final long T = 1_786_363_200_000L;
    private static final long D = 120_000L;

    private static PairRules.Clip clip(String id, String fileName, long start, Long end) {
        return new PairRules.Clip(id, PairRules.roleOf(fileName), start, end);
    }

    private static PairRules.Clip clip(String name, long start, long end) {
        return clip(name, name, start, end);
    }

    private static String owner(PairRules.Clip follower, PairRules.Clip... candidates) {
        PairRules.Owner owner = PairRules.ownerOf(follower, Arrays.asList(candidates));
        return owner != null ? owner.leaderId : null;
    }

    @Test
    public void followerTailDoesNotChainTheDrive() {
        for (long lag : new long[]{4_000L, 9_000L}) {
            List<PairRules.Clip> leaders = new ArrayList<>();
            for (int i = 0; i < 10; i++) leaders.add(clip("cam_" + i, T + i * D, T + (i + 1) * D));
            // Latest first: a "first overlapping leader" rule would take the tail's clip.
            Collections.reverse(leaders);
            Set<String> owners = new HashSet<>();
            for (int i = 0; i < 10; i++) {
                PairRules.Clip dvr = clip("dvr_" + i, T + i * D + lag, T + (i + 1) * D + lag);
                PairRules.Owner owner = PairRules.ownerOf(dvr, leaders);
                assertEquals("cam_" + i, owner.leaderId);
                assertEquals(D - lag, owner.overlapMs);
                owners.add(owner.leaderId);
                // The 4-9 s tail alone never pairs.
                if (i < 9) assertNull(owner(dvr, leaders.get(8 - i)));
            }
            assertEquals(10, owners.size());
        }
    }

    @Test
    public void exactHalfTieGoesToTheEarlierLeaderWhateverTheOrder() {
        PairRules.Clip dvr = clip("dvr_x", T + 60_000L, T + 180_000L);
        // The earlier leader has the larger id: start decides before id.
        List<PairRules.Clip> leaders = new ArrayList<>(Arrays.asList(
                clip("cam_A", T + D, T + 2 * D), clip("cam_B", T, T + D)));
        Random random = new Random(1656);
        for (int i = 0; i < 8; i++) {
            Collections.shuffle(leaders, random);
            PairRules.Owner owner = PairRules.ownerOf(dvr, leaders);
            assertEquals("cam_B", owner.leaderId);
            assertEquals(60_000L, owner.overlapMs);
        }
        PairRules.Clip parked = clip("p", "dvr_p_x", T + 5_000L, T + 125_000L);
        PairRules.Clip event = clip("a", "event_x", T, T + 130_000L);
        PairRules.Clip proximity = clip("b", "proximity_x", T, T + 130_000L);
        assertEquals("a", owner(parked, event, proximity));
        assertEquals("a", owner(parked, proximity, event));
    }

    @Test
    public void followerUnderHalfStaysAlone() {
        PairRules.Clip parked = clip("dvr_p_x", T, T + D);
        assertNull(owner(parked, clip("event_late", T + 60_001L, T + 180_000L)));
        assertEquals("event_half", owner(parked, clip("event_half", T + 60_000L, T + 180_000L)));
        // Odd span: 59 999 of 119 999 ms is under half.
        assertNull(owner(clip("dvr_p_y", T, T + 119_999L), clip("event_y", T + 60_000L, T + 180_000L)));
        assertNull(owner(parked, clip("proximity_1", T - 10_000L, T + 50_000L),
                clip("proximity_2", T + 50_000L, T + 100_000L),
                clip("proximity_3", T + 100_000L, T + 140_000L)));
    }

    @Test
    public void missingLeaderFallsToNextBestOrNone() {
        PairRules.Clip dvr = clip("dvr_x", T + 6_000L, T + 126_000L);
        PairRules.Clip camA = clip("cam_A", T, T + D);
        PairRules.Clip camB = clip("cam_B", T + D, T + 2 * D);
        assertEquals("cam_A", owner(dvr, camA, camB));
        assertNull(owner(dvr, camB));
        assertEquals("proximity_x", owner(dvr, camB, clip("proximity_x", T + 5_000L, T + 100_000L)));
        assertNull(owner(dvr, clip("cam_open", "cam_open", T, null), camB));
        // Followers and replays never own; a follower without a usable span is never paired.
        assertNull(owner(dvr, clip("dvr_y", T, T + D), clip("dvr_p_z", T, T + D),
                clip("replay_x", T, T + D)));
        assertNull(owner(clip("dvr_x", "dvr_x", T, null), camA));
        assertNull(owner(clip("dvr_x", T, T), camA));
    }

    @Test
    public void rolesComeFromThePrefix() {
        for (String name : new String[]{"dvr_p_20260810_120000.mp4", "dvr_20260810_120000.mp4"}) {
            assertEquals(PairRules.Role.FOLLOWER, PairRules.roleOf(name));
        }
        for (String name : new String[]{"cam_1.mp4", "cam2_1.mp4", "event_1.mp4", "proximity_1"}) {
            assertEquals(PairRules.Role.LEADER, PairRules.roleOf(name));
        }
        for (String name : new String[]{"replay_20260810_120000.mp4", "VID_0001.mp4", null}) {
            assertEquals(PairRules.Role.NONE, PairRules.roleOf(name));
        }
    }

    @Test
    public void leaderSqlAgreesWithRoleOf() throws Exception {
        // "eventX" and "proximityX" would match LIKE 'event_%': '_' is a wildcard there.
        String[] names = {"cam_20261201_143200.mp4", "camera_x.mp4", "cam2_1.mp4", "event_1.mp4",
                "proximity_1.mp4", "dvr_1.mp4", "dvr_p_1.mp4", "replay_1.mp4", "other.mp4",
                "eventX1.mp4", "proximityX.mp4"};
        Set<String> expected = new HashSet<>();
        for (String name : names) {
            if (PairRules.roleOf(name) == PairRules.Role.LEADER) expected.add(name);
        }
        Set<String> leaders = new HashSet<>();
        Class.forName("org.h2.Driver");
        try (Connection c = DriverManager.getConnection("jdbc:h2:mem:pair_rules_leader_sql");
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE clips (filename VARCHAR(64))");
            for (String name : names) st.execute("INSERT INTO clips VALUES ('" + name + "')");
            try (ResultSet rs = st.executeQuery(
                    "SELECT filename FROM clips r WHERE " + PairRules.leaderSql("r"))) {
                while (rs.next()) leaders.add(rs.getString(1));
            }
        }
        assertEquals(5, expected.size());
        assertEquals(expected, leaders);
    }
}
