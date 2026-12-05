package com.overdrive.app.rails.host;

import com.overdrive.app.byd.can.AdasCanSnapshot;
import com.overdrive.app.byd.can.AdasTarget;
import com.overdrive.app.byd.can.BlindSpotLevels;
import com.overdrive.app.byd.can.Fresh;
import com.overdrive.app.byd.can.LaneLine;
import com.overdrive.app.byd.can.LaneLineType;
import com.overdrive.app.byd.can.TargetClass;
import com.overdrive.app.byd.can.TargetSlot;
import com.overdrive.rails.TrafficFrame;
import com.overdrive.rails.VehicleSnapshot;

import java.util.List;

/**
 * Turns the ADAS CAN radar slots into a {@link TrafficFrame}. Each slot keeps one tracked object: its id stays while the
 * slot reports the same object (no jump, no gap), and its motion is estimated from successive reports
 * (relative velocity, smoothed; ground speed and heading follow with the ego speed). Conventions follow the cluster's
 * default reading of the reports, unverified on a car: CAN x is positive to the left, a rear slot's y is metres behind.
 * A class change alone keeps the id: the radar flips an object between car and two-wheeler now and then (28 times in
 * 20 minutes on 2026-12-05), and a new id made the launcher fade the object out and a new one in, while for the same id
 * its class vote changes the sprite only once three reports agree.
 * Fixed storage; nothing is allocated per frame. Feed thread only.
 */
final class RailsTrafficSource {
    private static final TargetSlot[] SLOTS = TargetSlot.values();
    /** A slot empty for longer than this starts a new object. */
    private static final long LOST_MS = 600L;
    /** A report this far from the last one is another object. */
    private static final float JUMP_M = 6f;
    /** Velocity smoothing per report. */
    private static final float ALPHA = 0.35f;

    private final int[] trackId = new int[SLOTS.length];
    private final float[] lastX = new float[SLOTS.length];
    private final float[] lastZ = new float[SLOTS.length];
    private final long[] lastAt = new long[SLOTS.length];
    private final long[] seenAt = new long[SLOTS.length];
    private final float[] vx = new float[SLOTS.length];
    private final float[] vz = new float[SLOTS.length];
    private final int[] samples = new int[SLOTS.length];
    private int nextId = 1;

    /** Forgets every track (traffic turned off). */
    void reset() {
        for (int i = 0; i < SLOTS.length; i++) {
            trackId[i] = 0;
            samples[i] = 0;
        }
    }

    /** Fills {@code out} from {@code s}; false when the reports are off (out is then empty). */
    boolean fill(TrafficFrame out, AdasCanSnapshot s, float egoKmh, long now) {
        out.clear();
        out.egoSpeedKmh = egoKmh;
        if (s == null || s.getAtMs() == 0L) return false;
        out.atMs = s.getAtMs();
        List<Fresh<AdasTarget>> targets = s.getTargets();
        for (int k = 0, n = targets.size(); k < n && out.count < TrafficFrame.MAX_OBJECTS; k++) {
            Fresh<AdasTarget> f = targets.get(k);
            AdasTarget t = f.getValue();
            TargetSlot slotEnum = t.getSlot();
            int slot = slotEnum.ordinal();
            boolean rear = slotEnum.getRear();
            int cls = classOf(t.getCls());
            float lat = -t.getX();
            float lon = rear ? -t.getY() : t.getY();
            long at = f.getAtMs();
            float jump = (float) Math.hypot(lat - lastX[slot], lon - lastZ[slot]);
            boolean fresh = trackId[slot] == 0 || now - seenAt[slot] > LOST_MS
                    || (jump > JUMP_M && samples[slot] > 0);
            if (fresh) {
                trackId[slot] = nextId++;
                if (nextId <= 0) nextId = 1;
                samples[slot] = 0;
                vx[slot] = 0f;
                vz[slot] = 0f;
            } else if (at > lastAt[slot]) {
                float dt = (at - lastAt[slot]) / 1000f;
                if (dt >= 0.02f && dt <= 1f) {
                    float mx = (lat - lastX[slot]) / dt;
                    float mz = (lon - lastZ[slot]) / dt;
                    if (samples[slot] == 0) {
                        vx[slot] = mx;
                        vz[slot] = mz;
                    } else {
                        vx[slot] += ALPHA * (mx - vx[slot]);
                        vz[slot] += ALPHA * (mz - vz[slot]);
                    }
                    samples[slot]++;
                }
            }
            if (fresh || at > lastAt[slot]) {
                lastX[slot] = lat;
                lastZ[slot] = lon;
                lastAt[slot] = Math.max(at, lastAt[slot]);
            }
            seenAt[slot] = now;

            int i = out.count++;
            out.id[i] = trackId[slot];
            out.cls[i] = cls;
            out.lateralM[i] = round(lat, 10f);
            out.longitudinalM[i] = round(lon, 10f);
            int flags = (rear ? TrafficFrame.FLAG_REAR : 0) | (t.getPrimary() ? TrafficFrame.FLAG_PRIMARY : 0);
            if (samples[slot] >= 2 && !Float.isNaN(egoKmh)) {
                float gx = vx[slot];
                float gz = egoKmh / 3.6f + vz[slot];
                out.speedMps[i] = round(Math.hypot(gx, gz), 10f);
                out.headingDeg[i] = round(Math.toDegrees(Math.atan2(gx, gz)), 1f);
                flags |= TrafficFrame.FLAG_MOTION;
            } else {
                out.speedMps[i] = Float.NaN;
                out.headingDeg[i] = Float.NaN;
            }
            out.side[i] = sideOf(slotEnum);
            out.flags[i] = flags;
        }
        Fresh<LaneLine> left = s.getLaneLeft();
        Fresh<LaneLine> right = s.getLaneRight();
        out.laneLeftType = left != null ? laneType(left.getValue().getType()) : TrafficFrame.LANE_UNKNOWN;
        out.laneLeftOffsetM = left != null ? round(-left.getValue().getOffsetM(), 100f) : Float.NaN;
        out.laneRightType = right != null ? laneType(right.getValue().getType()) : TrafficFrame.LANE_UNKNOWN;
        out.laneRightOffsetM = right != null ? round(-right.getValue().getOffsetM(), 100f) : Float.NaN;
        Float curvature = left != null ? left.getValue().getCurvaturePerM() : null;
        out.laneCurvature = curvature != null ? round(-curvature, 100_000f) : Float.NaN;
        Fresh<BlindSpotLevels> bsd = s.getBsd();
        int l = bsd != null ? bsd.getValue().getLeft() : -1;
        int r = bsd != null ? bsd.getValue().getRight() : -1;
        out.bsdLeft = l >= 0 ? l : VehicleSnapshot.UNKNOWN;
        out.bsdRight = r >= 0 ? r : VehicleSnapshot.UNKNOWN;
        return true;
    }

    private static int classOf(TargetClass c) {
        if (c == null) return TrafficFrame.CLASS_UNKNOWN;
        switch (c) {
            case CAR: return TrafficFrame.CLASS_CAR;
            case TRUCK: return TrafficFrame.CLASS_TRUCK;
            case TWO_WHEELER: return TrafficFrame.CLASS_TWO_WHEELER;
            case PEDESTRIAN: return TrafficFrame.CLASS_PEDESTRIAN;
            default: return TrafficFrame.CLASS_UNKNOWN;
        }
    }

    private static int sideOf(TargetSlot s) {
        switch (s) {
            case FRONT_LEFT:
            case REAR_LEFT:
                return TrafficFrame.SIDE_LEFT;
            case FRONT_RIGHT:
            case REAR_RIGHT:
                return TrafficFrame.SIDE_RIGHT;
            default:
                return TrafficFrame.SIDE_CENTER;
        }
    }

    private static int laneType(LaneLineType t) {
        if (t == null) return TrafficFrame.LANE_UNKNOWN;
        switch (t) {
            case SOLID: return TrafficFrame.LANE_SOLID;
            case DASHED: return TrafficFrame.LANE_DASHED;
            default: return TrafficFrame.LANE_NONE;
        }
    }

    private static float round(double v, float steps) {
        return Math.round(v * steps) / steps;
    }
}
