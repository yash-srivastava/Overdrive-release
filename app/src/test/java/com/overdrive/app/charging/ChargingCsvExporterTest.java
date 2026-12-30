package com.overdrive.app.charging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** CSV rendering of charging sessions: header, escaping, missing values. */
public class ChargingCsvExporterTest {

    private static JSONObject finishedSession() throws Exception {
        JSONObject s = new JSONObject();
        s.put("startTime", 1766544000000L); // 2025-12-24 (local date may vary by zone)
        s.put("endTime", 1766544000000L + 90L * 60000L);
        s.put("inProgress", false);
        s.put("durationMinutes", 90);
        s.put("isDc", true);
        s.put("startSoc", 30.0);
        s.put("endSoc", 80.0);
        s.put("energyAdded", 25.5);
        s.put("energyEstimated", false);
        s.put("avgPower", 17.0);
        s.put("peakPower", 50.25);
        s.put("rangeGained", 150);
        s.put("cost", 255.0);
        s.put("currency", "PHP");
        s.put("electricityRate", 10.0);
        s.put("tariffLabel", "Home, night");
        s.put("placeLabel", "Garage \"A\"");
        s.put("lat", 14.5995);
        s.put("lng", 120.9842);
        s.put("startOdometerKm", 3000);
        s.put("kmSinceLastCharge", 210.5);
        s.put("tempAvg", 31.0);
        s.put("stopSource", "edge-unplug");
        s.put("lastBmsStateName", "finished");
        s.put("lastBmsStateCode", 2);
        s.put("lastPackVoltageV", 402.0);
        s.put("lastPackCurrentA", -12.5);
        s.put("lastPackPowerKw", 5.03);
        return s;
    }

    @Test
    public void headerAndRowRender() throws Exception {
        String csv = ChargingCsvExporter.csv(new JSONArray().put(finishedSession()));
        String[] lines = csv.split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[0].startsWith("date,start,end,duration_min,type,"));
        assertTrue(lines[1].contains(",90,DC,30.0,80.0,25.50,false,17.00,50.25,150,255.00,PHP,10.0000,"));
        // Commas and quotes in text fields are CSV-escaped.
        assertTrue(lines[1].contains("\"Home, night\""));
        assertTrue(lines[1].contains("\"Garage \"\"A\"\"\""));
        assertTrue(lines[1].endsWith(",14.599500,120.984200,3000,210.5,31.0,edge-unplug,finished,2,402.0,-12.5,5.03"));
    }

    @Test
    public void everyStopSourceExportsAndNoCodeStaysEmpty() throws Exception {
        String[] sources = {"edge-unplug", "v2l-export", "v2l-export-callback",
                "completed-session-barrier", "l1-bms-negative",
                "bms-terminal-callback"};
        for (String source : sources) {
            JSONObject s = finishedSession();
            s.put("stopSource", source);
            s.put("lastBmsStateName", JSONObject.NULL);
            s.put("lastBmsStateCode", JSONObject.NULL);
            s.put("lastPackVoltageV", 402.0);
            s.put("lastPackCurrentA", JSONObject.NULL);
            s.put("lastPackPowerKw", JSONObject.NULL);
            String row = ChargingCsvExporter.csv(new JSONArray().put(s)).split("\n")[1];
            // No BMS code and no pack current/power: empty, never guessed.
            assertTrue(source, row.endsWith(",31.0," + source + ",,,402.0,,"));
        }
        assertTrue(ChargingCsvExporter.csvHeader().endsWith(
                "stop_source,last_bms_state,last_bms_state_code,last_pack_voltage_v,"
                        + "last_pack_current_a,last_pack_power_kw\n"));
    }

    @Test
    public void missingValuesStayEmptyAndInProgressIsSkipped() throws Exception {
        JSONObject sparse = new JSONObject();
        sparse.put("startTime", 1766544000000L);
        sparse.put("endTime", 1766547600000L);
        sparse.put("inProgress", false);
        sparse.put("startSoc", JSONObject.NULL);
        sparse.put("energyAdded", JSONObject.NULL);
        JSONObject open = finishedSession();
        open.put("inProgress", true);
        String csv = ChargingCsvExporter.csv(new JSONArray().put(sparse).put(open));
        String[] lines = csv.split("\n");
        assertEquals(2, lines.length);
        assertFalse(lines[1].contains("null"));
        assertFalse(lines[1].contains("DC"));
    }

    @Test
    public void emptyInputIsHeaderOnly() {
        assertEquals(ChargingCsvExporter.csvHeader(), ChargingCsvExporter.csv(new JSONArray()));
        assertEquals(ChargingCsvExporter.csvHeader(), ChargingCsvExporter.csv(null));
    }
}
