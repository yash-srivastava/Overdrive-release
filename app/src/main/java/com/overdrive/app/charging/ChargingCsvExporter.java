package com.overdrive.app.charging;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * CSV rendering of finished charging sessions, mirroring the trip CSV export
 * ({@code TripExporter}) so both histories open the same way in a spreadsheet.
 * Input rows are the session JSON objects the charging API already serves
 * ({@code SocHistoryDatabase.chargingRowToJson}); missing values stay empty
 * rather than becoming zeroes. Numbers always use Locale.US so the decimal
 * separator never collides with the column separator.
 */
public final class ChargingCsvExporter {

    private ChargingCsvExporter() {}

    public static String csvHeader() {
        return "date,start,end,duration_min,type,soc_start,soc_end,energy_kwh,energy_estimated,"
                + "avg_power_kw,peak_power_kw,range_gained_km,cost,currency,electricity_rate,"
                + "tariff,place,lat,lon,odometer_start_km,km_since_last_charge,temp_avg_c,"
                + "stop_source,last_bms_state,last_bms_state_code,last_pack_voltage_v,"
                + "last_pack_current_a,last_pack_power_kw\n";
    }

    public static String csv(JSONArray sessions) {
        StringBuilder sb = new StringBuilder(csvHeader());
        if (sessions == null) return sb.toString();
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject s = sessions.optJSONObject(i);
            if (s == null) continue;
            // Finished sessions only, like the trip export: an in-progress row
            // has no end time and its totals are still moving.
            if (s.optBoolean("inProgress", false) || s.optLong("endTime", 0) <= 0) continue;
            sb.append(csvRow(s));
        }
        return sb.toString();
    }

    static String csvRow(JSONObject s) {
        long start = s.optLong("startTime", 0);
        long end = s.optLong("endTime", 0);
        Object isDc = s.opt("isDc");
        String type = isDc instanceof Boolean ? (((Boolean) isDc) ? "DC" : "AC") : "";
        return fmt("yyyy-MM-dd", start) + "," + fmt("HH:mm", start) + "," + fmt("HH:mm", end)
                + "," + num(s, "durationMinutes", 0)
                + "," + type
                + "," + num(s, "startSoc", 1) + "," + num(s, "endSoc", 1)
                + "," + num(s, "energyAdded", 2)
                + "," + (s.has("energyEstimated") ? Boolean.toString(s.optBoolean("energyEstimated")) : "")
                + "," + num(s, "avgPower", 2) + "," + num(s, "peakPower", 2)
                + "," + num(s, "rangeGained", 0)
                + "," + num(s, "cost", 2) + "," + csv(s.optString("currency", ""))
                + "," + num(s, "electricityRate", 4)
                + "," + csv(optText(s, "tariffLabel"))
                + "," + csv(optText(s, "placeLabel"))
                + "," + num(s, "lat", 6) + "," + num(s, "lng", 6)
                + "," + num(s, "startOdometerKm", 0)
                + "," + num(s, "kmSinceLastCharge", 1)
                + "," + num(s, "tempAvg", 1)
                + "," + csv(optText(s, "stopSource"))
                + "," + csv(optText(s, "lastBmsStateName"))
                + "," + num(s, "lastBmsStateCode", 0)
                + "," + num(s, "lastPackVoltageV", 1)
                + "," + num(s, "lastPackCurrentA", 1)
                + "," + num(s, "lastPackPowerKw", 2)
                + "\n";
    }

    private static String optText(JSONObject s, String key) {
        Object v = s.opt(key);
        return v instanceof String ? (String) v : "";
    }

    private static String num(JSONObject s, String key, int dp) {
        Object v = s.opt(key);
        if (!(v instanceof Number)) return "";
        double d = ((Number) v).doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) return "";
        return String.format(Locale.US, "%." + dp + "f", d);
    }

    private static String fmt(String pattern, long ts) {
        return ts > 0 ? new SimpleDateFormat(pattern, Locale.US).format(new Date(ts)) : "";
    }

    private static String csv(String s) {
        if (s == null || s.isEmpty()) return "";
        // Place names come from a public map: a spreadsheet must not run one as a formula.
        if ("=+-@\t\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        return s.contains(",") || s.contains("\"") || s.contains("\r") || s.contains("\n")
                ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }
}
