package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.bodywork.BodyworkConstants;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

public class BodyworkManagerDoorMappingTest {

    @Test
    public void driveSideRefreshReadsThroughTheConfigCache() throws Exception {
        // A forced reload reparsed the whole config on every refresh (every 2 s while the
        // OverDrive Launcher's rails read the doors) and dropped the cache for every reader.
        String source = new String(Files.readAllBytes(collectorSource()), StandardCharsets.UTF_8);
        int start = source.indexOf("private boolean isRightHandDriveForDoorMapping()");
        int end = source.indexOf("private int readDoorOpenState(", start);
        assertTrue(start >= 0 && end > start);
        String body = source.substring(start, end);
        assertTrue(body.contains(".loadConfig().optJSONObject(\"vehicle\")"));
        assertTrue(body.contains("vehicle.optString(\"driveSide\", \"rhd\") : \"rhd\""));
        assertFalse(body.contains("forceReload"));
        assertFalse("getVehicle() deep-copies the section", body.contains("getVehicle()"));
    }

    private static Path collectorSource() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (Path d = dir; d != null; d = d.getParent()) {
            Path p = d.resolve("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
            if (Files.isRegularFile(p)) return p;
            Path q = d.resolve("src/main/java/com/overdrive/app/byd/BydDataCollector.java");
            if (Files.isRegularFile(q)) return q;
        }
        throw new AssertionError("BydDataCollector.java not found from " + dir);
    }

    @Test
    public void frontManagerIdsCrossOnlyWhenLearnedCrossed() {
        assertEquals(
                BydFeatureIds.BODYWORK_DOOR_RF,
                BydDataCollector.doorFeatureForArea(1, true));
        assertEquals(
                BydFeatureIds.BODYWORK_DOOR_LF,
                BydDataCollector.doorFeatureForArea(2, true));

        assertEquals(
                BydFeatureIds.BODYWORK_DOOR_LF,
                BydDataCollector.doorFeatureForArea(1, false));
        assertEquals(
                BydFeatureIds.BODYWORK_DOOR_RF,
                BydDataCollector.doorFeatureForArea(2, false));
    }

    @Test
    public void rearAndLidManagerIdsRemainPhysical() {
        assertEquals(
                BydFeatureIds.BODYWORK_DOOR_LR,
                BydDataCollector.doorFeatureForArea(3, true));
        assertEquals(
                BydFeatureIds.BODYWORK_DOOR_RR,
                BydDataCollector.doorFeatureForArea(4, false));
        assertEquals(
                BydFeatureIds.BODYWORK_HOOD,
                BydDataCollector.doorFeatureForArea(5, true));
        assertEquals(
                BydFeatureIds.BODYWORK_TRUNK,
                BydDataCollector.doorFeatureForArea(6, true));
        assertEquals(
                BydFeatureIds.BODYWORK_FUEL_CAP,
                BydDataCollector.doorFeatureForArea(7, true));
    }

    @Test
    public void onlyRealOpenClosedValuesBypassLegacyFallback() {
        assertTrue(BydDataCollector.isValidDoorOpenState(BodyworkConstants.STATE_CLOSED));
        assertTrue(BydDataCollector.isValidDoorOpenState(BodyworkConstants.STATE_OPEN));

        int[] unavailable = {
                -1,
                2,
                255,
                65535,
                -10011,
                -2147482645,
                Integer.MIN_VALUE
        };
        for (int value : unavailable) {
            assertFalse("accepted unavailable door state " + value,
                    BydDataCollector.isValidDoorOpenState(value));
        }
    }
}
