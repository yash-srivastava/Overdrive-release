package com.overdrive.app.power;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.remoteaccess.ProximitySafeZonePolicy;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** #1716: reuse the proximity safe-zone geometry gate, with one latched decision per park. */
public class Di5SafeZoneSkipPolicyTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String BOOT_A = "boot-a";
    private static final String BOOT_B = "boot-b";

    private static final List<ProximitySafeZonePolicy.Zone> ZONES = Arrays.asList(
            new ProximitySafeZonePolicy.Zone("home", "Home", 37.0, -122.0, 100),
            new ProximitySafeZonePolicy.Zone("work", "Work", 38.0, -121.0, 100));

    private static ProximitySafeZonePolicy.Fix fix(double lat, double lng, long ageMs) {
        return new ProximitySafeZonePolicy.Fix(lat, lng, 5.0, ageMs);
    }

    @Test
    public void insideSelectedZoneReportsTheMatchingZoneAndSkipReason() {
        Di5SafeZoneSkipPolicy.Result result = Di5SafeZoneSkipPolicy.evaluate(
                Arrays.asList("work", "home"), ZONES, fix(37.0, -122.0, 1_000L));
        assertTrue(result.isInside());
        assertEquals("INSIDE", result.state);
        assertEquals("inside_safe_zone", result.reason);
        assertEquals("home", result.zoneId);
        assertEquals("Home", result.zoneName);
        assertEquals("skipped: in safe zone Home", result.skipReason());
    }

    @Test
    public void outsideSelectedZoneDoesNotSkip() {
        Di5SafeZoneSkipPolicy.Result result = Di5SafeZoneSkipPolicy.evaluate(
                Collections.singletonList("home"), ZONES, fix(37.02, -122.0, 1_000L));
        assertFalse(result.isInside());
        assertEquals("OUTSIDE", result.state);
        assertEquals("outside_safe_zones", result.reason);
        assertEquals("", result.zoneName);
    }

    @Test
    public void unknownStalePoorAccuracyOrBoundaryKeepsTheHold() {
        String[] reasons = {
                "gps_unavailable", "gps_fix_stale", "gps_accuracy_poor",
                "gps_time_unknown", "safe_zone_boundary", "safe_zone_missing",
                "safe_zone_invalid", "no_safe_zones_selected"
        };
        for (String expected : reasons) {
            List<String> ids;
            ProximitySafeZonePolicy.Fix fix;
            List<ProximitySafeZonePolicy.Zone> zones = ZONES;
            switch (expected) {
                case "gps_unavailable":
                    ids = Collections.singletonList("home"); fix = null; break;
                case "gps_fix_stale":
                    ids = Collections.singletonList("home");
                    fix = fix(37.0, -122.0, ProximitySafeZonePolicy.MAX_FIX_AGE_MS + 1L); break;
                case "gps_accuracy_poor":
                    ids = Collections.singletonList("home");
                    fix = new ProximitySafeZonePolicy.Fix(
                            37.0, -122.0, ProximitySafeZonePolicy.MAX_ACCURACY_METERS + 1.0, 1_000L); break;
                case "gps_time_unknown":
                    ids = Collections.singletonList("home");
                    fix = fix(37.0, -122.0, -1L); break;
                case "safe_zone_boundary":
                    ids = Collections.singletonList("home");
                    fix = new ProximitySafeZonePolicy.Fix(37.0 + 0.00081, -122.0, 10.0, 1_000L); break;
                case "safe_zone_missing":
                    ids = Collections.singletonList("missing");
                    fix = fix(37.0, -122.0, 1_000L); break;
                case "safe_zone_invalid":
                    ids = Collections.singletonList("home");
                    zones = Collections.singletonList(new ProximitySafeZonePolicy.Zone(
                            "home", "Home", 37.0, -122.0, 100, false));
                    fix = fix(37.0, -122.0, 1_000L); break;
                default:
                    ids = Collections.emptyList();
                    fix = fix(37.0, -122.0, 1_000L); break;
            }
            Di5SafeZoneSkipPolicy.Result result = Di5SafeZoneSkipPolicy.evaluate(ids, zones, fix);
            assertFalse(expected, result.isInside());
            assertEquals(expected, "UNKNOWN", result.state);
            assertEquals(expected, expected, result.reason);
        }
    }

    @Test
    public void cameraCandidateLatchesForTheParkAndOnlyForThisBoot() throws Exception {
        File candidate = tmp.newFile("candidate.json");
        File latch = tmp.newFile("latch.json");
        Di5SafeZoneSkipPolicy.Result inside =
                Di5SafeZoneSkipPolicy.Result.inside("home", "Home");
        assertTrue(Di5SafeZoneSkipState.writeCandidate(candidate, inside, 1_000L, BOOT_A));

        Di5SafeZoneSkipPolicy.Result latched =
                Di5SafeZoneSkipState.latchForPark(candidate, latch, 5_000L, BOOT_A);
        assertTrue(latched.isInside());
        assertEquals("home", latched.zoneId);
        assertEquals("Home", latched.zoneName);
        assertEquals("skipped: in safe zone Home", latched.skipReason());
        assertNotNull(Di5SafeZoneSkipState.readDecision(latch, 0L, -1L, BOOT_A));
        assertNull("a latch from another boot is ignored",
                Di5SafeZoneSkipState.readDecision(latch, 0L, -1L, BOOT_B));

        // A candidate from another boot is refused and removes the old latch.
        assertTrue(Di5SafeZoneSkipState.writeCandidate(candidate, inside, 6_000L, BOOT_B));
        Di5SafeZoneSkipPolicy.Result wrongBoot =
                Di5SafeZoneSkipState.latchForPark(candidate, latch, 7_000L, BOOT_A);
        assertFalse(wrongBoot.isInside());
        assertFalse(latch.exists() && Di5SafeZoneSkipState.readDecision(
                latch, 0L, -1L, BOOT_A) != null);
    }

    @Test
    public void staleOrMissingCandidateCannotStartASkipPark() throws Exception {
        File candidate = tmp.newFile("candidate.json");
        File latch = tmp.newFile("latch.json");
        Di5SafeZoneSkipPolicy.Result inside =
                Di5SafeZoneSkipPolicy.Result.inside("home", "Home");
        assertTrue(Di5SafeZoneSkipState.writeCandidate(candidate, inside, 1_000L, BOOT_A));

        Di5SafeZoneSkipPolicy.Result tooOld = Di5SafeZoneSkipState.latchForPark(
                candidate, latch, 1_000L + Di5SafeZoneSkipState.CANDIDATE_MAX_AGE_MS + 1L,
                BOOT_A);
        assertFalse(tooOld.isInside());
        assertFalse(latch.exists());

        // A future-stamped candidate is not this boot's fix either.
        Di5SafeZoneSkipPolicy.Result future = Di5SafeZoneSkipState.latchForPark(
                candidate, latch, 500L, BOOT_A);
        assertFalse(future.isInside());

        Files.write(candidate.toPath(), "{not json".getBytes(StandardCharsets.UTF_8));
        Di5SafeZoneSkipPolicy.Result malformed = Di5SafeZoneSkipState.latchForPark(
                candidate, latch, 2_000L, BOOT_A);
        assertFalse(malformed.isInside());
        assertFalse(latch.exists());
    }

    @Test
    public void nonInsideCandidateClearsThePreviousLatch() throws Exception {
        File candidate = tmp.newFile("candidate.json");
        File latch = tmp.newFile("latch.json");
        Di5SafeZoneSkipPolicy.Result inside =
                Di5SafeZoneSkipPolicy.Result.inside("home", "Home");
        assertTrue(Di5SafeZoneSkipState.writeCandidate(candidate, inside, 1_000L, BOOT_A));
        assertTrue(Di5SafeZoneSkipState.latchForPark(candidate, latch, 2_000L, BOOT_A).isInside());

        assertTrue(Di5SafeZoneSkipState.writeCandidate(candidate,
                Di5SafeZoneSkipPolicy.Result.unknown("outside_safe_zones"), 3_000L, BOOT_A));
        assertFalse(candidate.exists());
        assertFalse(Di5SafeZoneSkipState.latchForPark(candidate, latch, 4_000L, BOOT_A).isInside());
        assertFalse(latch.exists());
    }
}
