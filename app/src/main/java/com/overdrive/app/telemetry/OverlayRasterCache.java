package com.overdrive.app.telemetry;

import com.overdrive.app.telemetry.TelemetryFields.Field;

/** The last complete, reusable raster of one worker run. */
final class OverlayRasterCache {
    private TelemetrySnapshot snapshot;
    private TelemetryFields fields;
    private int appearance;
    private long clockSecond;
    private long generation;

    static int appearance(TelemetrySnapshot snap, TelemetryFields fields, boolean canText,
                          boolean blink, boolean parked, boolean diLink5, boolean miles) {
        boolean blinkingTurn = fields.has(Field.TURN_SIGNALS) && (snap.leftTurnSignal || snap.rightTurnSignal);
        boolean blinkingBelt = !parked && (unbuckled(snap, fields, Field.SEATBELT_DRIVER, 0)
                || unbuckled(snap, fields, Field.SEATBELT_PASSENGER, 1));
        return (canText ? 1 : 0) | (parked ? 2 : 0) | (diLink5 ? 4 : 0) | (miles ? 8 : 0)
                | (blink && (blinkingTurn || blinkingBelt) ? 16 : 0);
    }

    private static boolean unbuckled(TelemetrySnapshot snap, TelemetryFields fields, Field field, int seat) {
        return fields.has(field) && snap.isSeatbeltKnown(seat) && !snap.seatbeltBuckled[seat];
    }

    boolean matches(TelemetrySnapshot snap, TelemetryFields selected, int state, long second, long request) {
        return snapshot != null && snapshot == snap && selected.equals(fields)
                && appearance == state && clockSecond == second && generation == request;
    }

    void clear() {
        snapshot = null;
        fields = null;
    }

    void remember(TelemetrySnapshot snap, TelemetryFields selected, int state, long second, long request) {
        snapshot = snap;
        fields = selected;
        appearance = state;
        clockSecond = second;
        generation = request;
    }
}
