package com.overdrive.app.power;

import com.overdrive.app.remoteaccess.ProximitySafeZonePolicy;

import java.util.Collections;
import java.util.List;

/**
 * Decision for the DiLink 5 parked keep-alive "skip in safe zones" option.
 *
 * <p>Reuses the exact safe-zone geometry gate of the proximity restriction:
 * only a confident {@code INSIDE} result skips the parked hold. Unknown, stale,
 * inaccurate or boundary positions and any selection/geometry problem keep the
 * current behaviour (hold the head unit awake). Pure Java, so the decision is
 * unit-testable on the JVM.
 */
public final class Di5SafeZoneSkipPolicy {

    public static final String STATE_INSIDE = "INSIDE";
    public static final String STATE_OUTSIDE = "OUTSIDE";
    public static final String STATE_UNKNOWN = "UNKNOWN";
    public static final String STATE_DISABLED = "DISABLED";

    private Di5SafeZoneSkipPolicy() {}

    /** Immutable check result for the lease state machine, status file and API. */
    public static final class Result {
        public final String state;
        public final String reason;
        public final String zoneId;
        public final String zoneName;

        private Result(String state, String reason, String zoneId, String zoneName) {
            this.state = state == null ? STATE_UNKNOWN : state;
            this.reason = reason == null ? "" : reason;
            this.zoneId = zoneId == null ? "" : zoneId;
            this.zoneName = zoneName == null ? "" : zoneName;
        }

        public boolean isInside() {
            return STATE_INSIDE.equals(state);
        }

        /** The status string for a skipped park, e.g. {@code skipped: in safe zone Home}. */
        public String skipReason() {
            String name = zoneName.isEmpty() ? zoneId : zoneName;
            return "skipped: in safe zone " + name;
        }

        public static Result disabled() {
            return new Result(STATE_DISABLED, "disabled", "", "");
        }

        /** Restore a skip decision latched from CameraDaemon's INSIDE result. */
        public static Result inside(String zoneId, String zoneName) {
            return new Result(STATE_INSIDE, "inside_safe_zone", zoneId, zoneName);
        }

        public static Result unknown(String reason) {
            return new Result(STATE_UNKNOWN, reason, "", "");
        }
    }

    /**
     * Evaluate the configured selection against the current fix and zone geometry.
     * The selection must already be validated; a malformed or missing zone still
     * resolves to UNKNOWN (hold) through {@link ProximitySafeZonePolicy}.
     */
    public static Result evaluate(List<String> selectedIds,
                                  List<ProximitySafeZonePolicy.Zone> zones,
                                  ProximitySafeZonePolicy.Fix fix) {
        List<String> ids = selectedIds == null ? Collections.<String>emptyList() : selectedIds;
        ProximitySafeZonePolicy.Result result = ProximitySafeZonePolicy.evaluate(
                true, true, false, false, ids, zones, fix, null);
        if (!STATE_INSIDE.equals(result.state)) {
            return new Result(result.state, result.reason, "", "");
        }
        String matchedId = "";
        String matchedName = "";
        for (String id : ids) {
            if (id == null) continue;
            ProximitySafeZonePolicy.Result single = ProximitySafeZonePolicy.evaluate(
                    true, true, false, false, Collections.singletonList(id), zones, fix, null);
            if (!STATE_INSIDE.equals(single.state)) continue;
            matchedId = id;
            matchedName = nameFor(zones, id);
            break;
        }
        return new Result(STATE_INSIDE, result.reason, matchedId, matchedName);
    }

    private static String nameFor(List<ProximitySafeZonePolicy.Zone> zones, String id) {
        if (zones == null) return "";
        for (ProximitySafeZonePolicy.Zone zone : zones) {
            if (zone != null && id.equals(zone.id)) {
                return zone.name == null ? "" : zone.name;
            }
        }
        return "";
    }
}
