package com.overdrive.rails;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;

/**
 * The radar's objects and lanes around the car, from the ADAS CAN reports, at most 15 times a second while a client
 * has traffic enabled. Every frame is complete. Objects are stored as parallel arrays (object {@code i} is
 * {@code id[i]}, {@code cls[i]}, ...) for {@code i < count}, so reading a frame allocates nothing.
 *
 * <p>Ego frame: {@code lateralM} is metres to the right of the car's centreline, {@code longitudinalM} metres ahead of
 * the radar reference (negative behind). These follow the cluster's default reading of the CAN reports, which no car
 * has confirmed yet (lateral sign, rear direction, origin). {@code headingDeg} and {@code speedMps} are core's
 * estimate from successive reports (NaN until it has one, see {@link #FLAG_MOTION}).
 */
public final class TrafficFrame implements Parcelable {
    public static final int MAX_OBJECTS = 16;

    /** cls. */
    public static final int CLASS_UNKNOWN = 0, CLASS_CAR = 1, CLASS_TRUCK = 2, CLASS_TWO_WHEELER = 3,
            CLASS_PEDESTRIAN = 4;
    /** side: the radar slot's side. */
    public static final int SIDE_CENTER = 0, SIDE_LEFT = 1, SIDE_RIGHT = 2;
    /** flags bits. */
    public static final int FLAG_REAR = 1;
    /** The radar's primary target (the one cruise follows). */
    public static final int FLAG_PRIMARY = 1 << 1;
    /** headingDeg and speedMps hold an estimate. */
    public static final int FLAG_MOTION = 1 << 2;
    /** lane*Type. */
    public static final int LANE_UNKNOWN = -1, LANE_NONE = 0, LANE_SOLID = 1, LANE_DASHED = 2;

    // Fields per object on the wire; a newer core may send more, which this version skips.
    private static final int OBJECT_FIELDS = 8;

    /** Core's traffic send sequence. */
    public long seq;
    /** SystemClock.elapsedRealtime of the reports, on the head unit's clock. */
    public long atMs;
    /** The car's own speed, NaN when unknown. */
    public float egoSpeedKmh = Float.NaN;

    public int count;
    /** Stable while core tracks the object in one radar slot. */
    public final int[] id = new int[MAX_OBJECTS];
    public final int[] cls = new int[MAX_OBJECTS];
    public final float[] lateralM = new float[MAX_OBJECTS];
    public final float[] longitudinalM = new float[MAX_OBJECTS];
    /** Ground heading relative to the car's, degrees, positive to the right; NaN when unknown. */
    public final float[] headingDeg = new float[MAX_OBJECTS];
    /** Ground speed, m/s; NaN when unknown. */
    public final float[] speedMps = new float[MAX_OBJECTS];
    public final int[] side = new int[MAX_OBJECTS];
    public final int[] flags = new int[MAX_OBJECTS];

    /** The painted lines either side of the car's lane. Offsets are metres to the right; NaN when unknown. */
    public int laneLeftType = LANE_UNKNOWN;
    public float laneLeftOffsetM = Float.NaN;
    public int laneRightType = LANE_UNKNOWN;
    public float laneRightOffsetM = Float.NaN;
    /** Lane curvature, 1/m, positive bending right; NaN when unknown. */
    public float laneCurvature = Float.NaN;

    /** Blind-spot level per side (0 clear, 1 or 2 occupied), or VehicleSnapshot.UNKNOWN. */
    public int bsdLeft = VehicleSnapshot.UNKNOWN;
    public int bsdRight = VehicleSnapshot.UNKNOWN;

    public TrafficFrame() {}

    /** No objects, lanes and blind spot unknown. */
    public void clear() {
        count = 0;
        laneLeftType = LANE_UNKNOWN;
        laneLeftOffsetM = Float.NaN;
        laneRightType = LANE_UNKNOWN;
        laneRightOffsetM = Float.NaN;
        laneCurvature = Float.NaN;
        bsdLeft = VehicleSnapshot.UNKNOWN;
        bsdRight = VehicleSnapshot.UNKNOWN;
    }

    /** Copies everything from {@code o}. Allocation-free. */
    public void copyFrom(@NonNull TrafficFrame o) {
        seq = o.seq;
        atMs = o.atMs;
        egoSpeedKmh = o.egoSpeedKmh;
        int n = Math.min(o.count, MAX_OBJECTS);
        count = n;
        System.arraycopy(o.id, 0, id, 0, n);
        System.arraycopy(o.cls, 0, cls, 0, n);
        System.arraycopy(o.lateralM, 0, lateralM, 0, n);
        System.arraycopy(o.longitudinalM, 0, longitudinalM, 0, n);
        System.arraycopy(o.headingDeg, 0, headingDeg, 0, n);
        System.arraycopy(o.speedMps, 0, speedMps, 0, n);
        System.arraycopy(o.side, 0, side, 0, n);
        System.arraycopy(o.flags, 0, flags, 0, n);
        laneLeftType = o.laneLeftType;
        laneLeftOffsetM = o.laneLeftOffsetM;
        laneRightType = o.laneRightType;
        laneRightOffsetM = o.laneRightOffsetM;
        laneCurvature = o.laneCurvature;
        bsdLeft = o.bsdLeft;
        bsdRight = o.bsdRight;
    }

    /** Whether the content (not seq or time) equals {@code o}'s. */
    public boolean sameContent(@NonNull TrafficFrame o) {
        if (count != o.count || !same(egoSpeedKmh, o.egoSpeedKmh) || laneLeftType != o.laneLeftType
                || laneRightType != o.laneRightType || !same(laneLeftOffsetM, o.laneLeftOffsetM)
                || !same(laneRightOffsetM, o.laneRightOffsetM) || !same(laneCurvature, o.laneCurvature)
                || bsdLeft != o.bsdLeft || bsdRight != o.bsdRight) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            if (id[i] != o.id[i] || cls[i] != o.cls[i] || side[i] != o.side[i] || flags[i] != o.flags[i]
                    || !same(lateralM[i], o.lateralM[i]) || !same(longitudinalM[i], o.longitudinalM[i])
                    || !same(headingDeg[i], o.headingDeg[i]) || !same(speedMps[i], o.speedMps[i])) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flagsIgnored) {
        p.writeLong(seq);
        p.writeLong(atMs);
        int head = ParcelGroups.begin(p);
        p.writeFloat(egoSpeedKmh);
        ParcelGroups.end(p, head);

        int objects = ParcelGroups.begin(p);
        int n = Math.min(count, MAX_OBJECTS);
        p.writeInt(n);
        p.writeInt(OBJECT_FIELDS);
        for (int i = 0; i < n; i++) {
            p.writeInt(id[i]);
            p.writeInt(cls[i]);
            p.writeFloat(lateralM[i]);
            p.writeFloat(longitudinalM[i]);
            p.writeFloat(headingDeg[i]);
            p.writeFloat(speedMps[i]);
            p.writeInt(side[i]);
            p.writeInt(flags[i]);
        }
        ParcelGroups.end(p, objects);

        int scene = ParcelGroups.begin(p);
        p.writeInt(laneLeftType);
        p.writeFloat(laneLeftOffsetM);
        p.writeInt(laneRightType);
        p.writeFloat(laneRightOffsetM);
        p.writeFloat(laneCurvature);
        p.writeInt(bsdLeft);
        p.writeInt(bsdRight);
        ParcelGroups.end(p, scene);
    }

    /** Reads a frame written by any version over this one. Allocation-free. */
    public void readFrom(@NonNull Parcel p) {
        seq = p.readLong();
        atMs = p.readLong();
        int end = ParcelGroups.open(p);
        egoSpeedKmh = ParcelGroups.readFloat(p, end, Float.NaN);
        ParcelGroups.close(p, end);

        end = ParcelGroups.open(p);
        int n = ParcelGroups.readInt(p, end, 0);
        int fields = ParcelGroups.readInt(p, end, 0);
        int kept = 0;
        for (int i = 0; i < n && fields >= OBJECT_FIELDS && p.dataPosition() + fields * 4 <= end; i++) {
            int recordEnd = p.dataPosition() + fields * 4;
            if (kept < MAX_OBJECTS) {
                id[kept] = p.readInt();
                cls[kept] = p.readInt();
                lateralM[kept] = p.readFloat();
                longitudinalM[kept] = p.readFloat();
                headingDeg[kept] = p.readFloat();
                speedMps[kept] = p.readFloat();
                side[kept] = p.readInt();
                flags[kept] = p.readInt();
                kept++;
            }
            p.setDataPosition(recordEnd);
        }
        count = kept;
        ParcelGroups.close(p, end);

        end = ParcelGroups.open(p);
        laneLeftType = ParcelGroups.readInt(p, end, LANE_UNKNOWN);
        laneLeftOffsetM = ParcelGroups.readFloat(p, end, Float.NaN);
        laneRightType = ParcelGroups.readInt(p, end, LANE_UNKNOWN);
        laneRightOffsetM = ParcelGroups.readFloat(p, end, Float.NaN);
        laneCurvature = ParcelGroups.readFloat(p, end, Float.NaN);
        bsdLeft = ParcelGroups.readInt(p, end, VehicleSnapshot.UNKNOWN);
        bsdRight = ParcelGroups.readInt(p, end, VehicleSnapshot.UNKNOWN);
        ParcelGroups.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    private static final TrafficFrame[] POOL = new TrafficFrame[4];
    private static int pooled;

    static TrafficFrame obtain() {
        synchronized (POOL) {
            if (pooled > 0) {
                TrafficFrame f = POOL[--pooled];
                POOL[pooled] = null;
                return f;
            }
        }
        return new TrafficFrame();
    }

    /** Returns an instance from {@link #CREATOR} that nothing else references. */
    void recycle() {
        synchronized (POOL) {
            if (pooled < POOL.length) POOL[pooled++] = this;
        }
    }

    public static final Creator<TrafficFrame> CREATOR = new Creator<TrafficFrame>() {
        @Override
        public TrafficFrame createFromParcel(Parcel in) {
            TrafficFrame f = obtain();
            f.readFrom(in);
            return f;
        }

        @Override
        public TrafficFrame[] newArray(int size) {
            return new TrafficFrame[size];
        }
    };

    private static boolean same(float a, float b) {
        return Float.floatToIntBits(a) == Float.floatToIntBits(b);
    }

    @NonNull
    @Override
    public String toString() {
        return "TrafficFrame{seq=" + seq + " count=" + count + " bsd=" + bsdLeft + "/" + bsdRight + "}";
    }
}
