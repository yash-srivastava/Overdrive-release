package com.overdrive.app.trips;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * One fuel purchase the owner logged: litres bought and what was paid in total.
 * The price per litre it gives prices the hybrid trips that start after it,
 * until the next fill.
 */
public final class FuelFill {
    /** Bounds the API accepts. A tank is well under 200 L; the total uses the same cap as the rates. */
    static final double MAX_LITRES = 500;
    static final double MAX_TOTAL_COST = 100000;
    /** The fuel price setting's own ceiling: a fill may not pay more per litre than that accepts. */
    static final double MAX_PRICE_PER_L = 100000;
    static final double MAX_ODOMETER_KM = 2_000_000;
    /** A fill may be logged a little ahead of the car's clock, never further. */
    static final long MAX_FUTURE_MS = 5 * 60_000L;

    public long id;
    public long filledAt;
    public double litres;
    public double totalCost;
    /** Currency the total was paid in: the configured trip currency when it was logged. */
    public String currency = "";
    /** Odometer when filled, 0 when not given. */
    public double odometerKm;
    public boolean fullTank;

    /** Price per litre this fill paid, or 0 when it can't be worked out. */
    public double pricePerL() {
        return litres > 0 && totalCost > 0 && Double.isFinite(litres) && Double.isFinite(totalCost)
                ? totalCost / litres : 0;
    }

    /**
     * Parse and check a fill from a POST body. Returns an error message, or null with
     * {@code out} filled in. {@code now} is the car's clock.
     */
    static String parse(JSONObject body, long now, String currency, FuelFill out) {
        double litres = body.optDouble("litres", Double.NaN);
        if (!(litres > 0 && litres <= MAX_LITRES)) return "litres must be more than 0 and at most 500";
        double total = body.optDouble("totalCost", Double.NaN);
        if (!(total > 0 && total < MAX_TOTAL_COST)) return "totalCost must be more than 0 and less than 100000";
        // a slip such as 0.01 L for 99,999 would price every later trip at millions a litre
        if (!(total / litres < MAX_PRICE_PER_L)) return "totalCost divided by litres must be less than 100000";
        long filledAt = now;
        if (body.has("filledAt") && !body.isNull("filledAt")) {
            filledAt = body.optLong("filledAt", -1);
            // after 1 Jan 2001: a seconds value or a garbage number is refused, not stored as 1970
            if (filledAt < 978_307_200_000L || filledAt > now + MAX_FUTURE_MS) {
                return "filledAt must be a time in milliseconds, not in the future";
            }
        }
        double odometer = 0;
        if (body.has("odometerKm") && !body.isNull("odometerKm")) {
            odometer = body.optDouble("odometerKm", Double.NaN);
            if (!(odometer >= 0 && odometer < MAX_ODOMETER_KM)) return "odometerKm must be at least 0 and less than 2000000";
        }
        out.litres = litres;
        out.totalCost = total;
        out.filledAt = filledAt;
        out.odometerKm = odometer;
        out.fullTank = body.optBoolean("fullTank", false);
        out.currency = currency != null ? currency : "";
        return null;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("filledAt", filledAt);
        o.put("litres", litres);
        o.put("totalCost", totalCost);
        o.put("pricePerL", Math.round(pricePerL() * 1000.0) / 1000.0);
        o.put("currency", currency);
        o.put("odometerKm", odometerKm > 0 ? (Object) odometerKm : JSONObject.NULL);
        o.put("fullTank", fullTank);
        return o;
    }
}
