package com.overdrive.app.byd;

import java.util.function.Supplier;

/**
 * A log line when the cabin's PM2.5 jumps up and one when it is back, with what the climate did before (#2806: a car
 * whose own reading jumps to 300-500 and starts its purification, and nothing in the log to say why). Pure; one thread.
 */
final class Pm25Jumps {
    /** From here on BYD calls the air bad (its levels 5 and 6 of 6). */
    static final int HIGH = 150;
    /** Back in what BYD calls good. */
    static final int LOW = 75;
    /** The most lines of one run. */
    static final int MOST = 60;

    private int last = BydVehicleData.UNAVAILABLE;
    private long lastAt;
    private boolean high;
    private long highAt;
    private int highest;
    private String climate = "";
    private String climateWas = "";
    private long climateAt;
    private int lines;

    /**
     * The next reading ({@link BydVehicleData#UNAVAILABLE}: none), with the climate as last polled. The line to log, or
     * null; {@code more} is only asked for one.
     */
    String onRead(int inside, int outside, long now, String climateNow, Supplier<String> more) {
        if (!climateNow.equals(climate)) {
            climateWas = climate;
            climate = climateNow;
            climateAt = now;
        }
        if (inside == BydVehicleData.UNAVAILABLE) return null;
        String what = null;
        if (!high && inside >= HIGH) {
            high = true;
            highAt = now;
            highest = inside;
            what = last == BydVehicleData.UNAVAILABLE ? "PM2.5 is high at the first read: inside " + inside
                    : "PM2.5 jumped: inside " + last + " -> " + inside + " in " + (now - lastAt) / 1000 + " s";
        } else if (high) {
            highest = Math.max(highest, inside);
            if (inside <= LOW) {
                high = false;
                what = "PM2.5 is back: inside " + inside + " after " + (now - highAt) / 1000 + " s, highest " + highest;
            }
        }
        last = inside;
        lastAt = now;
        if (what == null || lines >= MOST) return null;
        lines++;
        return what + ", outside " + (outside == BydVehicleData.UNAVAILABLE ? "none" : String.valueOf(outside)) + "; climate: " + climate
                + (climateWas.isEmpty() ? "" : " (" + (now - climateAt) / 1000 + " s before: " + climateWas + ")") + "; " + more.get();
    }
}
