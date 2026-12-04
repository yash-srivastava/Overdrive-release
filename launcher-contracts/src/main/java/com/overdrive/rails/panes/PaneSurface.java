package com.overdrive.rails.panes;

import android.os.Build;
import android.os.Parcel;
import android.os.Parcelable;
import android.view.SurfaceControl;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * A pane's output layer: the SurfaceControl core's virtual display renders into, {@link #width} by {@link #height}
 * pixels. The launcher reparents it under a SurfaceView of its own and shows it; core keeps rendering into it whether
 * or not it is shown, so it always holds the app's latest frame. A new {@link #generation} (after a resize) replaces
 * the previous layer; keep showing the previous one until {@code onFrame} names the new generation.
 *
 * <p>Needs Android 10 (API 29), where SurfaceControl became parcelable. Earlier, {@link #control} is always null.
 */
public final class PaneSurface implements Parcelable {
    public int paneId;
    public int generation;
    public int width;
    public int height;
    @Nullable public SurfaceControl control;

    public PaneSurface() {}

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = PaneParcels.begin(p);
        p.writeInt(paneId);
        p.writeInt(generation);
        p.writeInt(width);
        p.writeInt(height);
        boolean has = control != null && Build.VERSION.SDK_INT >= 29;
        p.writeInt(has ? 1 : 0);
        if (has) control.writeToParcel(p, flags);
        PaneParcels.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = PaneParcels.open(p);
        paneId = PaneParcels.readInt(p, end, 0);
        generation = PaneParcels.readInt(p, end, 0);
        width = PaneParcels.readInt(p, end, 0);
        height = PaneParcels.readInt(p, end, 0);
        boolean has = PaneParcels.readInt(p, end, 0) == 1;
        if (has && Build.VERSION.SDK_INT >= 29 && p.dataPosition() < end) {
            control = SurfaceControl.CREATOR.createFromParcel(p);
        }
        PaneParcels.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<PaneSurface> CREATOR = new Creator<PaneSurface>() {
        @Override
        public PaneSurface createFromParcel(Parcel in) {
            PaneSurface s = new PaneSurface();
            s.readFrom(in);
            return s;
        }

        @Override
        public PaneSurface[] newArray(int size) {
            return new PaneSurface[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "PaneSurface{#" + paneId + " gen " + generation + " " + width + "x" + height
                + (control == null ? " none" : "") + "}";
    }
}
