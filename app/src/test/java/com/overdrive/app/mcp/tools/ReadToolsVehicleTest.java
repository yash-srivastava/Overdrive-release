package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.time.ZoneId;

/**
 * get_vehicle_status from the Home Assistant telemetry snapshot: units in field names, nothing
 * the car didn't report (no invented 0/false), PHEV fuel only with a tank level, the VIN never
 * passed through, and an unconfirmed lock reading withheld.
 */
public class ReadToolsVehicleTest {

    /** 2026-10-11 10:45:31 in India (UTC+05:30). */
    private static final long NOW = 1791695731000L;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private static JSONObject bev() throws Exception {
        return new JSONObject()
                .put("utc", NOW / 1000)
                .put("vd_timestamp", NOW / 1000 - 4)
                .put("vin", "TESTVIN0000000001")
                .put("soc", 67.5)
                .put("ev_range_km", 312)
                .put("batt_temp", 24.0)
                .put("soh", 97.13)
                .put("capacity", 40.21)
                .put("power", 0)
                .put("is_charging", 1)
                .put("charging_gun", 2)
                .put("is_dcfc", 0)
                .put("charge_power", 7.24)
                .put("charging_eta_hours", 1)
                .put("charging_eta_minutes", 35)
                .put("charge_cap_percent", 90)
                .put("charge_cap_enabled", 1)
                .put("cabin_temp", 22.46)
                .put("inside_temp", 22.46)
                .put("ext_temp", 15.0)
                .put("locked", 1)
                .put("door_open", 0)
                .put("window_open", new JSONArray().put(0).put(0).put(10).put(0).put(0).put(100))
                .put("tyre_p_fl", 250).put("tyre_p_fr", 251).put("tyre_p_rl", 248).put("tyre_p_rr", 249)
                .put("tyre_t_fl", 30)
                .put("tyre_leak_rr", 1)
                .put("speed", 0)
                .put("gear", "P")
                .put("is_parked", 1)
                .put("power_level", 0)
                .put("volt_12v", 12.6)
                .put("odometer", 12345.6)
                .put("pm25_inside", 12)
                .put("pm25_outside", 30);
    }

    @Test
    public void bevSnapshotMapsWithUnitsAndNoVin() throws Exception {
        JSONObject s = ReadVehicleMap.status(bev(), null, false, NOW, IST);
        assertNotNull(s);
        assertEquals(4, s.getLong("dataAgeSec"));
        assertEquals("2026-10-11T10:45:27+05:30", s.getString("observedAt"));

        JSONObject b = s.getJSONObject("battery");
        assertEquals(67.5, b.getDouble("percent"), 1e-9);
        assertEquals(312, b.getInt("rangeKm"));
        assertEquals(24, b.getInt("tempC"));
        assertEquals(97.1, b.getDouble("healthPercent"), 1e-9);
        assertEquals(40.2, b.getDouble("remainingKwh"), 1e-9);
        assertFalse("a BEV has no fuel block", s.has("fuel"));

        JSONObject c = s.getJSONObject("charging");
        assertEquals("charging", c.getString("state"));
        assertTrue(c.getBoolean("charging"));
        assertTrue(c.getBoolean("pluggedIn"));
        assertEquals("ac", c.getString("type"));
        assertEquals(7.2, c.getDouble("powerKw"), 1e-9);
        assertEquals(95, c.getInt("etaMin"));
        assertTrue(c.getBoolean("limitEnabled"));
        assertEquals(90, c.getInt("limitPercent"));

        JSONObject climate = s.getJSONObject("climate");
        assertEquals(22.5, climate.getDouble("cabinTempC"), 1e-9);
        assertEquals(15, climate.getInt("outsideTempC"));
        assertFalse("climate on/off of a switched-off car is stale", climate.has("acOn"));

        assertTrue(s.getBoolean("locked"));
        assertFalse(s.has("lockUnconfirmed"));
        assertFalse(s.getJSONObject("doors").getBoolean("anyOpen"));

        JSONObject w = s.getJSONObject("windows");
        assertEquals(0, w.getInt("frontLeftPercent"));
        assertEquals(10, w.getInt("rearLeftPercent"));
        assertTrue(w.getBoolean("anyOpen"));
        assertEquals(0, s.getInt("sunroofOpenPercent"));
        assertEquals(100, s.getInt("sunshadeOpenPercent"));

        JSONObject t = s.getJSONObject("tyres");
        assertEquals(250, t.getJSONObject("frontLeft").getInt("pressureKpa"));
        assertEquals(30, t.getJSONObject("frontLeft").getInt("tempC"));
        assertFalse(t.getJSONObject("frontRight").has("tempC"));
        assertEquals("slow", t.getJSONObject("rearRight").getString("leak"));

        assertEquals(0, s.getInt("speedKmh"));
        assertEquals("P", s.getString("gear"));
        assertTrue(s.getBoolean("parked"));
        assertEquals("off", s.getString("powerState"));
        assertEquals(12.6, s.getDouble("battery12vVolts"), 1e-9);
        assertEquals(12345.6, s.getDouble("odometerKm"), 1e-9);
        assertEquals(12, s.getJSONObject("pm25").getInt("insideUgM3"));
        assertEquals(30, s.getJSONObject("pm25").getInt("outsideUgM3"));

        String text = s.toString();
        assertFalse("never the VIN", text.contains("TESTVIN"));
        assertFalse(text.contains("vin"));
    }

    @Test
    public void phevFuelOnlyWithATankLevel() throws Exception {
        JSONObject phev = bev().put("fuel_pct", 45.0).put("fuel_range_km", 380);
        JSONObject fuel = ReadVehicleMap.status(phev, null, false, NOW, IST).getJSONObject("fuel");
        assertEquals(45, fuel.getInt("percent"));
        assertEquals(380, fuel.getInt("rangeKm"));

        // A BEV's fuel range of 0 is not a tank.
        JSONObject bevZeroFuel = bev().put("fuel_range_km", 0);
        assertFalse(ReadVehicleMap.status(bevZeroFuel, null, false, NOW, IST).has("fuel"));

        // Tank level without a fuel range: percent only.
        JSONObject noRange = bev().put("fuel_pct", 12.0);
        JSONObject f = ReadVehicleMap.status(noRange, null, false, NOW, IST).getJSONObject("fuel");
        assertEquals(12, f.getInt("percent"));
        assertFalse(f.has("rangeKm"));
    }

    @Test
    public void unreportedAndNullValuesAreLeftOutNotZeroed() throws Exception {
        // DiLink 5 style: explicit nulls for what the platform can't read.
        JSONObject t = new JSONObject()
                .put("vd_timestamp", NOW / 1000 - 30)
                .put("soc", 81.0)
                .put("is_charging", 0)
                .put("charge_power", 0)
                .put("charging_gun", JSONObject.NULL)
                .put("tyre_p_fl", JSONObject.NULL)
                .put("cabin_temp", JSONObject.NULL)
                .put("inside_temp", JSONObject.NULL)
                .put("speed", JSONObject.NULL)
                .put("gear", JSONObject.NULL)
                .put("is_parked", JSONObject.NULL)
                .put("locked", JSONObject.NULL)
                .put("door_open", JSONObject.NULL);
        JSONObject s = ReadVehicleMap.status(t, null, false, NOW, IST);
        assertEquals(30, s.getLong("dataAgeSec"));
        assertEquals(81, s.getJSONObject("battery").getInt("percent"));
        assertFalse(s.getJSONObject("battery").has("rangeKm"));
        assertEquals("not_charging", s.getJSONObject("charging").getString("state"));
        assertFalse(s.getJSONObject("charging").has("powerKw"));
        assertFalse(s.getJSONObject("charging").has("pluggedIn"));
        assertFalse(s.has("tyres"));
        assertFalse(s.has("climate"));
        assertFalse(s.has("speedKmh"));
        assertFalse(s.has("gear"));
        assertFalse(s.has("parked"));
        assertFalse(s.has("locked"));
        assertFalse(s.has("doors"));
        assertFalse(s.has("windows"));
        assertFalse(s.has("powerState"));
    }

    @Test
    public void pm25UsesTheFullSensorRangeAndOmitsUnknownReadings() throws Exception {
        JSONObject t = bev().put("pm25_inside", 1001).put("pm25_outside", 3000);
        JSONObject pm = ReadVehicleMap.status(t, null, false, NOW, IST).getJSONObject("pm25");
        assertEquals(1001, pm.getInt("insideUgM3"));
        assertEquals(3000, pm.getInt("outsideUgM3"));
        t.put("pm25_inside", JSONObject.NULL).put("pm25_outside", 3001);
        assertFalse(ReadVehicleMap.status(t, null, false, NOW, IST).has("pm25"));
    }

    @Test
    public void sentinelsAndJunkAreDropped() throws Exception {
        JSONObject t = new JSONObject()
                .put("vd_timestamp", NOW / 1000)
                .put("soc", 140.0)
                .put("ev_range_km", 2046)
                .put("gear", "UNKNOWN(0)")
                .put("tyre_p_fl", 0)
                .put("pm25_inside", -1)
                .put("power_level", 3)
                .put("batt_temp", "24")
                .put("window_open", new JSONArray().put(255).put(0).put(0));
        JSONObject s = ReadVehicleMap.status(t, null, false, NOW, IST);
        assertFalse(s.has("battery"));
        assertFalse(s.has("gear"));
        assertFalse(s.has("tyres"));
        assertFalse(s.has("pm25"));
        assertEquals("ready", s.getString("powerState"));
        JSONObject w = s.getJSONObject("windows");
        assertFalse(w.has("frontLeftPercent"));
        assertEquals(0, w.getInt("frontRightPercent"));
        assertFalse("not every side window was read", w.has("anyOpen"));
    }

    @Test
    public void noVehicleReadingIsUnavailable() throws Exception {
        // What collectTelemetry() emits before the collector has a snapshot.
        JSONObject t = new JSONObject()
                .put("utc", NOW / 1000)
                .put("power", 0)
                .put("is_charging", 0)
                .put("charge_power", 0)
                .put("is_parked", 1)
                .put("gear", "P")
                .put("cabin_temp", JSONObject.NULL);
        assertNull(ReadVehicleMap.status(t, null, false, NOW, IST));
        assertNull(ReadVehicleMap.status(null, null, false, NOW, IST));

        // SoC alone (no snapshot time): battery only, nothing derived.
        JSONObject socOnly = new JSONObject().put("soc", 55.0).put("is_charging", 0).put("speed", 0);
        JSONObject s = ReadVehicleMap.status(socOnly, null, false, NOW, IST);
        assertEquals(55, s.getJSONObject("battery").getInt("percent"));
        assertFalse(s.has("dataAgeSec"));
        assertFalse(s.has("charging"));
        assertFalse(s.has("speedKmh"));
    }

    @Test
    public void unsetClockTimesAreLeftOut() throws Exception {
        long y2009 = 1230768000000L; // 2009-01-01: a head unit whose clock wasn't set
        JSONObject polledBeforeClockSet = bev().put("vd_timestamp", y2009 / 1000);
        JSONObject s = ReadVehicleMap.status(polledBeforeClockSet, null, false, NOW, IST);
        assertFalse(s.has("observedAt"));
        assertFalse("an age across the clock being set would be years", s.has("dataAgeSec"));
        assertEquals(67.5, s.getJSONObject("battery").getDouble("percent"), 1e-9);

        // Clock still unset now as well: the age between the two is still right.
        JSONObject bothUnset = bev().put("vd_timestamp", y2009 / 1000 - 6);
        JSONObject u = ReadVehicleMap.status(bothUnset, null, false, y2009, IST);
        assertFalse(u.has("observedAt"));
        assertEquals(6, u.getLong("dataAgeSec"));
    }

    @Test
    public void unconfirmedLockIsWithheldButUnlockedIsKept() throws Exception {
        JSONObject locked = ReadVehicleMap.status(bev(), null, true, NOW, IST);
        assertFalse(locked.has("locked"));
        assertTrue(locked.getBoolean("lockUnconfirmed"));

        JSONObject unlocked = ReadVehicleMap.status(bev().put("locked", 0), null, true, NOW, IST);
        assertFalse(unlocked.getBoolean("locked"));
        assertFalse(unlocked.has("lockUnconfirmed"));

        JSONObject unknown = ReadVehicleMap.status(bev().put("locked", JSONObject.NULL), null, true, NOW, IST);
        assertFalse(unknown.has("locked"));
        assertTrue(unknown.getBoolean("lockUnconfirmed"));
    }

    @Test
    public void perDoorStatesAndAnyOpen() throws Exception {
        JSONObject d = ReadVehicleMap.doors(new int[] {0, 0, 0, 0, 0, 1, -1}, 0);
        assertEquals("closed", d.getString("frontLeft"));
        assertEquals("open", d.getString("boot"));
        assertFalse(d.has("fuelDoor"));
        assertTrue("an open boot is an open door", d.getBoolean("anyOpen"));

        JSONObject closed = ReadVehicleMap.doors(new int[] {0, 0, 0, 0, -1, -1, -1}, null);
        assertFalse(closed.getBoolean("anyOpen"));
        assertFalse(closed.has("bonnet"));

        JSONObject partial = ReadVehicleMap.doors(new int[] {0, -1, 0, 0, 0, 0, 0}, null);
        assertFalse("a door unread is not 'all closed'", partial.has("anyOpen"));

        JSONObject flagOnly = ReadVehicleMap.doors(null, 1);
        assertTrue(flagOnly.getBoolean("anyOpen"));
        assertEquals(1, flagOnly.length());
        assertEquals(0, ReadVehicleMap.doors(null, null).length());
    }

    @Test
    public void chargingStates() throws Exception {
        JSONObject v2l = ReadVehicleMap.charging(new JSONObject().put("is_charging", 0).put("charging_gun", 5));
        assertEquals("supplying_power", v2l.getString("state"));
        assertFalse(v2l.getBoolean("charging"));

        JSONObject dcDone = ReadVehicleMap.charging(new JSONObject().put("is_charging", 0).put("charging_gun", 3)
                .put("charging_eta_minutes", 10).put("charge_power", 50));
        assertEquals("plugged_in", dcDone.getString("state"));
        assertTrue(dcDone.getBoolean("pluggedIn"));
        assertFalse("no power or ETA unless charging", dcDone.has("powerKw"));
        assertFalse(dcDone.has("etaMin"));

        JSONObject unplugged = ReadVehicleMap.charging(new JSONObject().put("is_charging", 0).put("charging_gun", 1));
        assertEquals("unplugged", unplugged.getString("state"));
        assertFalse(unplugged.getBoolean("pluggedIn"));

        JSONObject dcFast = ReadVehicleMap.charging(new JSONObject().put("is_charging", 1).put("charging_gun", 3)
                .put("is_dcfc", 1).put("charge_power", 120.04).put("charging_eta_minutes", 25)
                .put("charge_cap_percent", 80).put("charge_cap_enabled", 0));
        assertEquals("dc", dcFast.getString("type"));
        assertEquals(120.0, dcFast.getDouble("powerKw"), 1e-9);
        assertEquals(25, dcFast.getInt("etaMin"));
        assertFalse(dcFast.getBoolean("limitEnabled"));
        assertFalse(dcFast.has("limitPercent"));

        JSONObject unknownType = ReadVehicleMap.charging(new JSONObject().put("is_charging", 1)
                .put("is_dcfc", JSONObject.NULL));
        assertFalse(unknownType.has("type"));
        assertEquals(0, ReadVehicleMap.charging(new JSONObject()).length());

        // A V2L session never reads as charging even if the flag is set.
        JSONObject v2lFlag = ReadVehicleMap.charging(new JSONObject().put("is_charging", 1).put("charging_v2l", 1));
        assertEquals("supplying_power", v2lFlag.getString("state"));
    }

    @Test
    public void climateOnlyWhileTheCarIsPowered() throws Exception {
        JSONObject on = ReadVehicleMap.status(bev().put("power_level", 2).put("ac_on", 1)
                .put("climate_setpoint", 21), null, false, NOW, IST).getJSONObject("climate");
        assertTrue(on.getBoolean("acOn"));
        assertEquals(21, on.getInt("setpointC"));

        JSONObject off = ReadVehicleMap.status(bev().put("power_level", 0).put("ac_on", 1)
                .put("climate_setpoint", 21), null, false, NOW, IST).getJSONObject("climate");
        assertFalse(off.has("acOn"));
        assertFalse(off.has("setpointC"));
    }

    @Test
    public void cabinFallsBackToInsideTemperature() throws Exception {
        JSONObject t = bev().put("cabin_temp", JSONObject.NULL).put("inside_temp", 31.0);
        assertEquals(31, ReadVehicleMap.status(t, null, false, NOW, IST)
                .getJSONObject("climate").getInt("cabinTempC"));
    }
}
