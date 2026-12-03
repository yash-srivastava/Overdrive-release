package com.overdrive.app.byd;

import org.json.JSONObject;

/**
 * Door window vent: when a side door opens with its window fully up, lower that window a little;
 * once the door is closed again, raise it. A door with a very tight seal then shuts against less
 * trapped air. Pure decisions, independent of Android and the vendor SDK; the car sits behind
 * {@link Port}. Door area N and window area N are the same seat (1 driver, 2 passenger, 3 rear
 * left, 4 rear right).
 */
public final class DoorWindowVentPolicy {
    static final int DOOR_CLOSED = 0;
    static final int DOOR_OPEN = 1;
    /** Time for the window to finish closing before it is checked. Full travel is about 4 to 6 s. */
    static final long VERIFY_MS = 6_000L;
    /** A vented window this far past its vent opening was moved by hand and is left alone. */
    static final int MOVED_BY_HAND_MARGIN = 10;

    /** The car and the clock, as the policy needs them. */
    interface Port {
        Settings settings();
        /** Null when the car is confirmed not moving. */
        String movementBlockReason();
        /** 0 (closed) to 100 (open), or -1 when there is no reading. */
        int windowPercent(int area);
        boolean lower(int area, int percent);
        boolean raise(int area);
        /** Runs {@code task} after {@code delayMs}, replacing anything still pending for {@code area}. */
        void schedule(int area, long delayMs, Runnable task);
        void cancel(int area);
        void notifyLeftOpen(int area);
        void log(String message);
    }

    /** The user's settings, read from the {@code vehicle} config section. */
    public static final class Settings {
        public static final String KEY_ENABLED = "doorVentEnabled";
        public static final String KEY_PERCENT = "doorVentPercent";
        public static final String KEY_DOORS = "doorVentDoors";
        public static final String KEY_CLOSE_DELAY_MS = "doorVentCloseDelayMs";
        /** Below 8 % the closed-loop move treats a closed window as already there (its tolerance is 5 %). */
        public static final int MIN_PERCENT = 8;
        public static final int MAX_PERCENT = 30;
        public static final int MAX_CLOSE_DELAY_MS = 5_000;

        public final boolean enabled;
        public final int percent;
        /** "front" for the two front doors, "all" for all four side doors. */
        public final String doors;
        public final int closeDelayMs;

        public Settings(boolean enabled, int percent, String doors, int closeDelayMs) {
            this.enabled = enabled;
            this.percent = Math.max(MIN_PERCENT, Math.min(MAX_PERCENT, percent));
            this.doors = "all".equals(doors) ? "all" : "front";
            this.closeDelayMs = Math.max(0, Math.min(MAX_CLOSE_DELAY_MS, closeDelayMs));
        }

        /** Settings from the vehicle section; off, 10 %, front doors and 1 s when unset. */
        public static Settings from(JSONObject vehicle) {
            JSONObject v = vehicle == null ? new JSONObject() : vehicle;
            return new Settings(v.optBoolean(KEY_ENABLED, false), v.optInt(KEY_PERCENT, 10),
                    v.optString(KEY_DOORS, "front"), v.optInt(KEY_CLOSE_DELAY_MS, 1_000));
        }

        /**
         * The vehicle section patch for a settings request, or null when a field is missing or
         * out of range. Every field is required so a save is always complete.
         */
        public static JSONObject patchFrom(JSONObject request) {
            if (request == null || !(request.opt("enabled") instanceof Boolean)
                    || !(request.opt("percent") instanceof Integer)
                    || !(request.opt("closeDelayMs") instanceof Integer)) {
                return null;
            }
            int percent = request.optInt("percent");
            int delay = request.optInt("closeDelayMs");
            String doors = request.optString("doors", "");
            if (percent < MIN_PERCENT || percent > MAX_PERCENT || delay < 0
                    || delay > MAX_CLOSE_DELAY_MS || !("front".equals(doors) || "all".equals(doors))) {
                return null;
            }
            try {
                return new JSONObject().put(KEY_ENABLED, request.optBoolean("enabled"))
                        .put(KEY_PERCENT, percent).put(KEY_DOORS, doors).put(KEY_CLOSE_DELAY_MS, delay);
            } catch (Exception e) {
                return null;
            }
        }

        /** The API shape of these settings. */
        public JSONObject toJson() {
            try {
                return new JSONObject().put("enabled", enabled).put("percent", percent)
                        .put("doors", doors).put("closeDelayMs", closeDelayMs);
            } catch (Exception e) {
                return new JSONObject();
            }
        }

        boolean covers(int area) {
            return area == 1 || area == 2 || ("all".equals(doors) && (area == 3 || area == 4));
        }
    }

    private final Integer[] lastDoor = new Integer[5];
    private final boolean[] vented = new boolean[5];
    private final int[] ventPercent = new int[5];

    /** A raw door edge. Repeated states are ignored, so polled samples are safe to pass in. */
    public synchronized void onDoor(Port port, int area, int state) {
        if (area < 1 || area > 4 || (state != DOOR_OPEN && state != DOOR_CLOSED)) return;
        Integer previous = lastDoor[area];
        lastDoor[area] = state;
        if (previous != null && previous == state) return;
        if (state == DOOR_OPEN) {
            opened(port, area);
        } else if (vented[area]) {
            port.schedule(area, port.settings().closeDelayMs, () -> raise(port, area, 1));
        }
    }

    private void opened(Port port, int area) {
        port.cancel(area);
        int percent = port.windowPercent(area);
        // Reopened before the raise ran or finished: unless it already reads closed, it is still down.
        if (vented[area] && percent != 0) return;
        vented[area] = false;
        Settings settings = port.settings();
        if (!settings.enabled || !settings.covers(area)) return;
        String moving = port.movementBlockReason();
        if (moving != null) {
            port.log("door vent: area " + area + " skipped, car not confirmed parked (" + moving + ")");
            return;
        }
        if (percent != 0) {
            port.log("door vent: area " + area + " skipped, window "
                    + (percent < 0 ? "position unknown" : "already " + percent + "% open"));
            return;
        }
        if (port.lower(area, settings.percent)) {
            vented[area] = true;
            ventPercent[area] = settings.percent;
            port.log("door vent: area " + area + " lowered to " + settings.percent + "%");
        } else {
            port.log("door vent: area " + area + " lower command failed");
        }
    }

    /** Raise a vented window once its door is shut. Runs on the scheduler, not the door callback. */
    synchronized void raise(Port port, int area, int attempt) {
        if (!vented[area] || lastDoor[area] == null || lastDoor[area] != DOOR_CLOSED) return;
        int percent = port.windowPercent(area);
        if (percent > ventPercent[area] + MOVED_BY_HAND_MARGIN) {
            vented[area] = false;
            port.log("door vent: area " + area + " moved by hand to " + percent + "%, left as is");
            return;
        }
        // Raise even at 0 %: a lowering still on its way would otherwise leave the window down.
        boolean sent = port.raise(area);
        port.log("door vent: area " + area + " raise attempt " + attempt + (sent ? " sent" : " failed"));
        port.schedule(area, VERIFY_MS, () -> verify(port, area, attempt));
    }

    synchronized void verify(Port port, int area, int attempt) {
        if (!vented[area] || lastDoor[area] == null || lastDoor[area] != DOOR_CLOSED) return;
        int percent = port.windowPercent(area);
        if (percent == 0) {
            vented[area] = false;
            return;
        }
        if (attempt == 1 && percent > 0) {
            raise(port, area, 2);
            return;
        }
        vented[area] = false;
        port.log("door vent: area " + area + " still not closed after raising ("
                + (percent < 0 ? "no reading" : percent + "%") + ")");
        port.notifyLeftOpen(area);
    }
}
