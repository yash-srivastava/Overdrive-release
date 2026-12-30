package com.overdrive.app.server;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.can.AdasCanGroup;
import com.overdrive.app.byd.can.AdasCanMonitor;
import com.overdrive.app.byd.can.AdasCanSnapshot;
import com.overdrive.app.byd.can.AdasTarget;
import com.overdrive.app.byd.can.Fresh;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.OutputStream;
import java.util.EnumSet;
import java.util.Locale;

/**
 * GET /api/adas/objects: the objects the car's radar reports around it right now, the ones the launcher's traffic view
 * draws. Read-only. Each request keeps the object reports on for {@link #LEASE_MS}, so they run only while somebody
 * polls, and the first answers after a pause can be empty. The reports exist only while the ignition is on.
 *
 * <p>Axes follow RailsTrafficSource: {@code rightM} is positive to the right and {@code forwardM} to the front. The
 * signs and the origin of the car's values are unverified (see AdasTarget).
 */
public final class AdasObjectsApiHandler {
    public static final String PATH = "/api/adas/objects";
    static final long LEASE_MS = 10_000L;
    private static final String OWNER = "api.adas.objects";

    private AdasObjectsApiHandler() {}

    public static boolean handle(String method, String path, OutputStream out) throws Exception {
        if (!PATH.equals(path) && !path.startsWith(PATH + "?")) return false;
        if (!"GET".equals(method)) {
            HttpResponse.sendError(out, 405, "Method Not Allowed");
            return true;
        }
        AdasCanMonitor monitor = BydDataCollector.getInstance().adasCan();
        if (monitor != null) monitor.demandFor(OWNER, EnumSet.of(AdasCanGroup.TARGETS), LEASE_MS);
        HttpResponse.sendJson(out, json(monitor != null, monitor != null ? monitor.snapshot() : AdasCanSnapshot.EMPTY).toString());
        return true;
    }

    /** {@code supported}: this car has the reports. {@code active}: they are on, so no objects means none are seen. */
    static JSONObject json(boolean supported, AdasCanSnapshot s) throws JSONException {
        JSONArray objects = new JSONArray();
        for (Fresh<AdasTarget> f : s.getTargets()) {
            AdasTarget t = f.getValue();
            objects.put(new JSONObject()
                    .put("slot", t.getSlot().name().toLowerCase(Locale.ROOT))
                    .put("type", t.getCls().name().toLowerCase(Locale.ROOT))
                    .put("rightM", metres(-t.getX()))
                    .put("forwardM", metres(t.getSlot().getRear() ? -t.getY() : t.getY()))
                    .put("ageMs", f.getAgeMs()));
        }
        return new JSONObject().put("success", true).put("supported", supported)
                .put("active", s.getAtMs() != 0L).put("objects", objects);
    }

    private static double metres(float v) {
        return Math.round(v * 10f) / 10.0;
    }
}
