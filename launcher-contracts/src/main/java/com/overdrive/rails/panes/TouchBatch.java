package com.overdrive.rails.panes;

import android.os.Parcel;
import android.os.Parcelable;
import android.view.MotionEvent;

import androidx.annotation.NonNull;

/**
 * One touch event for a pane, with its batched samples: the action, the pointers, and per sample its time and each
 * pointer's position in the pane display's pixels. Times are {@code SystemClock.uptimeMillis()}, the clock both
 * processes share, so the app sees the real gesture speed. A sender reuses one batch: {@link #clear}, then
 * {@link #pointers} and one {@link #sample} per sample; nothing is allocated after the first use.
 */
public final class TouchBatch implements Parcelable {
    public static final int MAX_POINTERS = 10;
    public static final int MAX_SAMPLES = 64;

    /** Masked action: DOWN, UP, MOVE, CANCEL, POINTER_DOWN or POINTER_UP. */
    public int action;
    /** The pointer index of a POINTER_DOWN or POINTER_UP. */
    public int actionIndex;
    public long downTime;
    public int source = 0x00001002; // InputDevice.SOURCE_TOUCHSCREEN
    /** MotionEvent flags to keep (for example FLAG_WINDOW_IS_OBSCURED is never sent). */
    public int flags;
    public int pointerCount;
    public final int[] ids = new int[MAX_POINTERS];
    public final int[] toolTypes = new int[MAX_POINTERS];
    public int sampleCount;
    public final long[] times = new long[MAX_SAMPLES];
    /** Positions, sample-major: sample s, pointer i at [s * pointerCount + i]. */
    public float[] xs = new float[MAX_POINTERS * 4];
    public float[] ys = new float[MAX_POINTERS * 4];
    public float[] pressures = new float[MAX_POINTERS * 4];

    public TouchBatch() {}

    public void clear() {
        action = 0;
        actionIndex = 0;
        downTime = 0L;
        flags = 0;
        pointerCount = 0;
        sampleCount = 0;
    }

    /** Sets the pointers of this event; call before the first {@link #sample}. Returns false past the limits. */
    public boolean pointers(int count) {
        if (count <= 0 || count > MAX_POINTERS) return false;
        pointerCount = count;
        sampleCount = 0;
        return true;
    }

    /** Appends a sample; positions are filled by the caller through {@link #set}. Returns its index, or -1. */
    public int sample(long uptimeMs) {
        if (pointerCount <= 0 || sampleCount >= MAX_SAMPLES) return -1;
        int need = (sampleCount + 1) * pointerCount;
        if (need > xs.length) grow(need);
        times[sampleCount] = uptimeMs;
        return sampleCount++;
    }

    /** Position of pointer index {@code i} in sample {@code s}. */
    public void set(int s, int i, float x, float y, float pressure) {
        int k = s * pointerCount + i;
        xs[k] = x;
        ys[k] = y;
        pressures[k] = pressure;
    }

    private void grow(int need) {
        int n = Math.max(need, xs.length * 2);
        xs = java.util.Arrays.copyOf(xs, n);
        ys = java.util.Arrays.copyOf(ys, n);
        pressures = java.util.Arrays.copyOf(pressures, n);
    }

    public float x(int s, int i) {
        return xs[s * pointerCount + i];
    }

    public float y(int s, int i) {
        return ys[s * pointerCount + i];
    }

    public float pressure(int s, int i) {
        return pressures[s * pointerCount + i];
    }

    /** Whether the shape is consistent (pointer counts, sample counts, action index). */
    public boolean valid() {
        if (pointerCount <= 0 || pointerCount > MAX_POINTERS || sampleCount <= 0 || sampleCount > MAX_SAMPLES) return false;
        if (xs.length < sampleCount * pointerCount) return false;
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_CANCEL:
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_POINTER_UP:
                return actionIndex >= 0 && actionIndex < pointerCount && pointerCount >= 2;
            default:
                return false;
        }
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = PaneParcels.begin(p);
        p.writeInt(action);
        p.writeInt(actionIndex);
        p.writeLong(downTime);
        p.writeInt(source);
        p.writeInt(this.flags);
        int pc = Math.max(0, Math.min(pointerCount, MAX_POINTERS));
        int sc = Math.max(0, Math.min(sampleCount, MAX_SAMPLES));
        p.writeInt(pc);
        p.writeInt(sc);
        for (int i = 0; i < pc; i++) {
            p.writeInt(ids[i]);
            p.writeInt(toolTypes[i]);
        }
        for (int s = 0; s < sc; s++) {
            p.writeLong(times[s]);
            for (int i = 0; i < pc; i++) {
                int k = s * pc + i;
                p.writeFloat(xs[k]);
                p.writeFloat(ys[k]);
                p.writeFloat(pressures[k]);
            }
        }
        PaneParcels.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = PaneParcels.open(p);
        action = PaneParcels.readInt(p, end, MotionEvent.ACTION_CANCEL);
        actionIndex = PaneParcels.readInt(p, end, 0);
        downTime = PaneParcels.readLong(p, end, 0L);
        source = PaneParcels.readInt(p, end, 0x00001002);
        flags = PaneParcels.readInt(p, end, 0);
        int pc = PaneParcels.readInt(p, end, 0);
        int sc = PaneParcels.readInt(p, end, 0);
        if (pc < 0 || pc > MAX_POINTERS || sc < 0 || sc > MAX_SAMPLES) {
            pointerCount = 0;
            sampleCount = 0;
            PaneParcels.close(p, end);
            return;
        }
        pointerCount = pc;
        for (int i = 0; i < pc; i++) {
            ids[i] = PaneParcels.readInt(p, end, i);
            toolTypes[i] = PaneParcels.readInt(p, end, MotionEvent.TOOL_TYPE_FINGER);
        }
        if (sc * pc > xs.length) grow(sc * pc);
        int got = 0;
        for (int s = 0; s < sc; s++) {
            if (p.dataPosition() + 8 + 12L * pc > end) break;
            times[s] = p.readLong();
            for (int i = 0; i < pc; i++) {
                int k = s * pc + i;
                xs[k] = p.readFloat();
                ys[k] = p.readFloat();
                pressures[k] = p.readFloat();
            }
            got++;
        }
        sampleCount = got;
        PaneParcels.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<TouchBatch> CREATOR = new Creator<TouchBatch>() {
        @Override
        public TouchBatch createFromParcel(Parcel in) {
            TouchBatch b = new TouchBatch();
            b.readFrom(in);
            return b;
        }

        @Override
        public TouchBatch[] newArray(int size) {
            return new TouchBatch[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "TouchBatch{a=" + action + "/" + actionIndex + " p=" + pointerCount + " s=" + sampleCount + "}";
    }
}
