package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Offline unit tests for the read-only DiLink 5 driver seat/mirror/steering probe
 * in {@link BodyworkSeatProbe#probeDiLink5Adapters(Object, Object)}.
 */
public class DiLink5SeatPositionProbeTest {

    public static final class FakeCarBodyManager {
        public boolean writeCalled = false;

        public float getDriverSeatHorizontalPosition() { return 52.5f; }
        public float getDriverSeatBackrestPosition() { return 64.0f; }
        public float getDriverSeatHeightPosition() { return 31.0f; }
        public float getDriverSeatSitpointPosition() { return 48.0f; }
        public float getDriverSeatLegholderPosition() { return 127.5f; }
        public float getDriverSeatHeadrestHorizontalPosition() { return Float.NaN; }
        public float getDriverSeatHeadrestVerticalPosition() { return -1.0f; }

        public float getRearviewMirrorXLeft() { return 40.0f; }
        public float getRearviewMirrorYLeft() { return 55.0f; }
        public float getRearviewMirrorXRight() { return 60.0f; }
        public float getRearviewMirrorYRight() { return 45.0f; }
        public float getRearviewMirrorXNotL3Left() { return 41.5f; }
        public float getRearviewMirrorYNotL3Left() { return 56.5f; }
        public float getRearviewMirrorXNotL3Right() { return 61.5f; }
        public float getRearviewMirrorYNotL3Right() { return 46.5f; }

        public float getSteeringWheelY() { return 127.5f; }
        public float getSteeringWheelZ() { return 127.5f; }
        public float getSteeringWheelYNotL3() { return 127.5f; }
        public float getSteeringWheelZNotL3() { return 127.5f; }
        public int getRearviewMirrorSupport() { return 1; }

        // Setters must never be called by the probe.
        public int setDriverSeatHorizontalPosition(int v) { writeCalled = true; return 0; }
        public int setRearviewMirrorXLeft(int v) { writeCalled = true; return 0; }
    }

    public static final class FakeSettingAdapterManager {
        public boolean writeCalled = false;

        public int getSeatHorizationDriver() { return 53; }
        public float getSeatbackrestPostionDriver() { return 64.5f; }
        public float getSeatTurnHeightDriver() { return 30.5f; }
        public float getTurnCushionHeightDriver() { return 47.5f; }
        public float getTurnCaliperSplintHeightDriver() { return 12.0f; }
        public int getHeadrestHorizationDriver() { return 20; }
        public float getHeadrestTurnHeightDriver() { return 35.0f; }

        public float getRearviewMirrorXLeft() { return 42.0f; }
        public float getRearviewMirrorYLeft() { return 57.0f; }
        public float getRearviewMirrorXRight() { return 62.0f; }
        public float getRearviewMirrorYRight() { return 47.0f; }

        public float getSteeringWheelY() { throw new IllegalStateException("unequipped"); }
        public float getSteeringWheelZ() { return 127.5f; }
        public int getMainDrivingSeatSysWorkingStatus() { return 1; }
        public int getCarSeatLayout() { return 5; }

        // Setters must never be called by the probe.
        public void turnSeatHorizationPercentDriver(int v) { writeCalled = true; }
    }

    public static final class ParkedSealion7CarBodyManager {
        public float getDriverSeatHorizontalPosition() { return 56; }
        public float getDriverSeatBackrestPosition() { return 64; }
        public float getDriverSeatHeightPosition() { return 0; }
        public float getDriverSeatSitpointPosition() { return 29; }
        public float getDriverSeatLegholderPosition() { return 86; }
        public float getRearviewMirrorXLeft() { return 34; }
        public float getRearviewMirrorYLeft() { return 36; }
        public float getRearviewMirrorXRight() { return 53; }
        public float getRearviewMirrorYRight() { return 45; }

        // Even a plausible value from an unverified getter cannot enter the live bundle.
        public float getDriverSeatHeadrestHorizontalPosition() { return 54; }
        public float getSteeringWheelY() { return 58; }
    }

    public static final class PartialCarBodyManager {
        public float getDriverSeatHorizontalPosition() { return 100; }
        public float getDriverSeatBackrestPosition() { return 100.5f; }
        public float getDriverSeatHeightPosition() { return -1; }
        public float getDriverSeatSitpointPosition() { return Float.POSITIVE_INFINITY; }
        public float getDriverSeatLegholderPosition() { return 127.5f; }
        public float getRearviewMirrorXLeft() { return Float.NaN; }
        public String getRearviewMirrorYLeft() { return "1"; }
        public float getRearviewMirrorXRight() { throw new IllegalStateException("unavailable"); }
    }

    @Test
    public void liveBundleMatchesParkedSealion7AndKeepsZeroHeight() throws Exception {
        JSONObject axes = BodyworkSeatProbe.readDiLink5PositionAxes(new ParkedSealion7CarBodyManager());

        assertEquals(13, axes.length());
        assertEquals(56, axes.getDouble("HORIZONTAL"), 0);
        assertEquals(64, axes.getDouble("BACKREST"), 0);
        assertEquals(0, axes.getDouble("HEIGHT"), 0);
        assertEquals(29, axes.getDouble("SITPOINT"), 0);
        assertEquals(86, axes.getDouble("LEGHOLDER"), 0);
        assertEquals(34, axes.getDouble("LEFT_H"), 0);
        assertEquals(36, axes.getDouble("LEFT_V"), 0);
        assertEquals(53, axes.getDouble("RIGHT_H"), 0);
        assertEquals(45, axes.getDouble("RIGHT_V"), 0);
        for (String axis : new String[]{"HEADREST_H", "HEADREST_V", "ST_H", "ST_V"}) {
            assertEquals(axis, 127.5, axes.getDouble(axis), 0);
        }
    }

    @Test
    public void invalidAndMissingAxisReadingsUseExistingUnavailableFiller() throws Exception {
        JSONObject axes = BodyworkSeatProbe.readDiLink5PositionAxes(new PartialCarBodyManager());

        assertEquals(100, axes.getDouble("HORIZONTAL"), 0);
        for (BodyworkSeatProbe.Axis axis : BodyworkSeatProbe.fullAxes()) {
            if (!"HORIZONTAL".equals(axis.label)) {
                assertEquals(axis.label, 127.5, axes.getDouble(axis.label), 0);
            }
        }
        assertEquals(0, BodyworkSeatProbe.readDiLink5PositionAxes(null).length());
    }

    @Test
    public void persistedGeometryRetainsSourceUntilGeometryIsSavedAgain() throws Exception {
        JSONObject axes = BodyworkSeatProbe.readDiLink5PositionAxes(new ParkedSealion7CarBodyManager());
        JSONObject entry = new JSONObject().put("axes", new JSONObject().put("HEIGHT", 20));
        assertFalse(PositionStore.isGeometryReadOnly(entry));

        BodyworkSeatProbe.PositionSnapshot captured = new BodyworkSeatProbe.PositionSnapshot(axes, true);
        PositionStore.putGeometry(entry, captured);
        assertTrue(PositionStore.isGeometryReadOnly(new JSONObject(entry.toString())));
        assertTrue(captured.toBridgeJson().getBoolean(BodyworkSeatProbe.GEOMETRY_READ_ONLY));
        assertEquals(0, entry.getJSONObject("axes").getDouble("HEIGHT"), 0);

        PositionStore.putGeometry(entry, new BodyworkSeatProbe.PositionSnapshot(axes, false));
        assertFalse(PositionStore.isGeometryReadOnly(entry));
        assertFalse(entry.has(BodyworkSeatProbe.GEOMETRY_READ_ONLY));
    }

    @Test
    public void bridgeAcceptsLegacyBundlesOnlyForLegacyReads() throws Exception {
        JSONObject axes = new JSONObject().put("HEIGHT", 0);
        BodyworkSeatProbe.PositionSnapshot legacy = new BodyworkSeatProbe.PositionSnapshot(axes, false);
        assertEquals(0, legacy.toBridgeJson().getDouble("HEIGHT"), 0);
        assertEquals(0, BodyworkSeatProbe.positionSnapshotFromBridge(axes, false)
                .axes.getDouble("HEIGHT"), 0);
        assertEquals(0, BodyworkSeatProbe.positionSnapshotFromBridge(axes, true).axes.length());

        BodyworkSeatProbe.PositionSnapshot current = new BodyworkSeatProbe.PositionSnapshot(axes, true);
        BodyworkSeatProbe.PositionSnapshot decoded = BodyworkSeatProbe.positionSnapshotFromBridge(
                new JSONObject(current.toBridgeJson().toString()), false);
        assertTrue(decoded.geometryReadOnly);
        assertEquals(0, decoded.axes.getDouble("HEIGHT"), 0);
    }

    @Test
    public void probesBothCarBodyAndSettingAdaptersReadOnly() throws Exception {
        FakeCarBodyManager body = new FakeCarBodyManager();
        FakeSettingAdapterManager setting = new FakeSettingAdapterManager();

        JSONObject report = BodyworkSeatProbe.probeDiLink5Adapters(body, setting);
        assertTrue(report.getBoolean("readOnly"));
        assertFalse("Probe must never invoke CarBodyManager setters", body.writeCalled);
        assertFalse("Probe must never invoke SettingAdapterManager setters", setting.writeCalled);

        JSONArray values = report.getJSONArray("values");
        assertEquals(
                BodyworkSeatProbe.diLink5CarBodyGetters().length
                        + BodyworkSeatProbe.diLink5SettingGetters().length,
                values.length());

        Map<String, JSONObject> byKey = new HashMap<>();
        for (int i = 0; i < values.length(); i++) {
            JSONObject item = values.getJSONObject(i);
            byKey.put(item.getString("adapter") + ":" + item.getString("label"), item);
        }

        // CarBodyManager finite in-range value
        JSONObject bodyHoriz = byKey.get("body:HORIZONTAL");
        assertTrue(bodyHoriz.getBoolean("read"));
        assertTrue(bodyHoriz.getBoolean("inRange"));
        assertEquals(52.5, bodyHoriz.getDouble("value"), 0.001);

        // CarBodyManager NaN is marked unreadable
        JSONObject bodyHeadH = byKey.get("body:HEADREST_H");
        assertFalse(bodyHeadH.getBoolean("read"));
        assertFalse(bodyHeadH.getBoolean("inRange"));

        // CarBodyManager negative error code is read but flagged out of range
        JSONObject bodyHeadV = byKey.get("body:HEADREST_V");
        assertTrue(bodyHeadV.getBoolean("read"));
        assertFalse(bodyHeadV.getBoolean("inRange"));
        assertEquals(-1.0, bodyHeadV.getDouble("value"), 0.001);

        // CarBodyManager NotL3 mirror getters
        JSONObject bodyMirrorL3 = byKey.get("body:LEFT_H_NOT_L3");
        assertTrue(bodyMirrorL3.getBoolean("read"));
        assertEquals(41.5, bodyMirrorL3.getDouble("value"), 0.001);

        // SettingAdapterManager int + float getters (BYD VHAL typo names preserved)
        JSONObject setHoriz = byKey.get("setting:HORIZONTAL");
        assertTrue(setHoriz.getBoolean("read"));
        assertEquals("getSeatHorizationDriver", setHoriz.getString("method"));
        assertEquals(53.0, setHoriz.getDouble("value"), 0.001);

        JSONObject setBack = byKey.get("setting:BACKREST");
        assertTrue(setBack.getBoolean("read"));
        assertEquals("getSeatbackrestPostionDriver", setBack.getString("method"));
        assertEquals(64.5, setBack.getDouble("value"), 0.001);

        // Throwing getter surfaces cause without aborting remaining reads
        JSONObject setSteerH = byKey.get("setting:ST_H");
        assertFalse(setSteerH.getBoolean("read"));
        assertTrue(setSteerH.getString("error").contains("IllegalStateException"));

        JSONObject setSteerV = byKey.get("setting:ST_V");
        assertTrue(setSteerV.getBoolean("read"));
        assertFalse(setSteerV.getBoolean("inRange"));
        assertEquals(127.5, setSteerV.getDouble("value"), 0.001);
    }

    @Test
    public void handlesNullAdaptersWithoutThrowing() throws Exception {
        JSONObject report = BodyworkSeatProbe.probeDiLink5Adapters(null, null);
        assertTrue(report.getBoolean("readOnly"));
        JSONArray values = report.getJSONArray("values");
        assertTrue(values.length() > 0);
        for (int i = 0; i < values.length(); i++) {
            JSONObject item = values.getJSONObject(i);
            assertFalse(item.getBoolean("read"));
            assertEquals("adapter_unavailable", item.getString("error"));
        }
    }

    @Test
    public void getterTablesContainOnlyReadMethods() {
        for (BodyworkSeatProbe.DiLink5Getter g : BodyworkSeatProbe.diLink5CarBodyGetters()) {
            assertTrue("Expected getter prefix on " + g.methodName,
                    g.methodName.startsWith("get"));
        }
        for (BodyworkSeatProbe.DiLink5Getter g : BodyworkSeatProbe.diLink5SettingGetters()) {
            assertTrue("Expected getter prefix on " + g.methodName,
                    g.methodName.startsWith("get"));
        }
    }

    @Test
    public void nonDiLink5UnavailableReportReturnsImmediatelyWithoutValues() throws Exception {
        JSONObject report = BodyworkSeatProbe.diLink5ProbeUnavailableReport(2000);
        assertTrue(report.getBoolean("readOnly"));
        assertFalse(report.getBoolean("diLink5Selected"));
        assertEquals(2000, report.getInt("uid"));
        assertEquals("dilink5_not_selected", report.getString("error"));
        assertEquals(0, report.getJSONArray("values").length());
    }
}
