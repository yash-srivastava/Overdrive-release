package com.overdrive.app.byd;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The top level of each front seat's heating and cooling: {@link #USUAL} (off, low, high) on every
 * seat until the car proves a third, then {@link #THIRD}.
 *
 * <p>BYD's setting device takes and reports 1 off, 2 low, 3 high, and 4 on a seat that has a
 * third level ({@code SEAT_HEATING_LEVEL3} / {@code SEAT_VENTILATING_LEVEL3}). A seat proves it by
 * reading 4 (set on the car's own screen), or on BYD100F by the car service's cooling range (a
 * New E2 GS X reports 0-3 and reads 4 at its max). A write the car merely accepted never counts,
 * so a seat with two levels never offers a third.
 *
 * <p>A proof is kept in core's scratch, so the launcher's keys and core's seat route offer the
 * third level from the first second after a restart, not only once the seat reads 4 again. Only
 * the daemon keeps it on disk ({@code file} null elsewhere: memory only).
 */
final class SeatTopLevels {
    static final int USUAL = 2;
    static final int THIRD = 3;
    /** BYD's raw value of the third level (SEAT_HEATING_LEVEL3, SEAT_VENTILATING_LEVEL3). */
    static final int SDK_THIRD = 4;

    private final File file;
    private boolean loaded;
    /** Bit (position - 1) * 2 + (heat ? 0 : 1) per proven seat function. */
    private int proven;

    SeatTopLevels(File file) {
        this.file = file;
    }

    /** Seat 1/2's top heating ({@code heat}) or cooling level: {@link #THIRD} once proven, else {@link #USUAL}. */
    synchronized int top(int position, boolean heat) {
        if (position < 1 || position > 2) return USUAL;
        load();
        return (proven & bit(position, heat)) != 0 ? THIRD : USUAL;
    }

    /** Records that seat 1/2 has a third heating or cooling level: true when that is news (kept on disk then). */
    synchronized boolean prove(int position, boolean heat) {
        if (position < 1 || position > 2) return false;
        load();
        int b = bit(position, heat);
        if ((proven & b) != 0) return false;
        proven |= b;
        try {
            write();
        } catch (Throwable notKept) {
            // Kept in memory for this core's life.
        }
        return true;
    }

    /** SDK heating 1 off .. 4 third as level 0..3 (a read of 4 is the third level), or -1 for anything else. */
    static int heatLevel(int raw) {
        return raw >= 1 && raw <= SDK_THIRD ? raw - 1 : -1;
    }

    static int bit(int position, boolean heat) {
        return 1 << ((position - 1) * 2 + (heat ? 0 : 1));
    }

    private void load() {
        if (loaded) return;
        loaded = true;
        if (file == null || !file.isFile()) return;
        try {
            JSONObject j = new JSONObject(new String(java.nio.file.Files.readAllBytes(file.toPath()),
                    StandardCharsets.UTF_8));
            proven |= bits(j.optJSONArray("heat"), true) | bits(j.optJSONArray("vent"), false);
        } catch (Throwable unreadable) {
            // Nothing proven: the seats show their usual two levels until one reads its third again.
        }
    }

    private static int bits(JSONArray seats, boolean heat) {
        int out = 0;
        for (int i = 0; seats != null && i < seats.length() && i < 2; i++) {
            if (seats.optBoolean(i, false)) out |= bit(i + 1, heat);
        }
        return out;
    }

    private void write() throws Exception {
        if (file == null) return;
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        JSONObject j = new JSONObject();
        JSONArray heat = new JSONArray();
        JSONArray vent = new JSONArray();
        for (int position = 1; position <= 2; position++) {
            heat.put((proven & bit(position, true)) != 0);
            vent.put((proven & bit(position, false)) != 0);
        }
        j.put("heat", heat).put("vent", vent);
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(j.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) throw new IllegalStateException("cannot replace " + file);
    }
}
