package com.overdrive.rails.panes;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;

/**
 * What the launcher asks for when it opens a pane: its key (stable across launcher restarts, so a pane is reclaimed
 * rather than made again), the display size in pixels and density, and the backdrop colour the display shows under
 * the app (never black).
 */
public final class PaneSpec implements Parcelable {
    /** 1..32 of [A-Za-z0-9:_.-], unique per launcher; see {@link PanesContract#validKey}. */
    public String key;
    public int width;
    public int height;
    public int densityDpi;
    /** {@link PanesContract}{@code .SPEC_*}. */
    public int flags;
    /** Opaque ARGB under the app while it starts or relayouts. */
    public int backdropArgb = 0xFF081310;

    public PaneSpec() {}

    public PaneSpec(@NonNull String key, int width, int height, int densityDpi, int flags, int backdropArgb) {
        this.key = key;
        this.width = width;
        this.height = height;
        this.densityDpi = densityDpi;
        this.flags = flags;
        this.backdropArgb = backdropArgb;
    }

    public boolean valid() {
        return PanesContract.validKey(key) && PanesContract.validSize(width, height, densityDpi);
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = PaneParcels.begin(p);
        p.writeString(key);
        p.writeInt(width);
        p.writeInt(height);
        p.writeInt(densityDpi);
        p.writeInt(this.flags);
        p.writeInt(backdropArgb);
        PaneParcels.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = PaneParcels.open(p);
        key = PaneParcels.readString(p, end);
        width = PaneParcels.readInt(p, end, 0);
        height = PaneParcels.readInt(p, end, 0);
        densityDpi = PaneParcels.readInt(p, end, 0);
        flags = PaneParcels.readInt(p, end, 0);
        backdropArgb = PaneParcels.readInt(p, end, 0xFF081310);
        PaneParcels.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<PaneSpec> CREATOR = new Creator<PaneSpec>() {
        @Override
        public PaneSpec createFromParcel(Parcel in) {
            PaneSpec s = new PaneSpec();
            s.readFrom(in);
            return s;
        }

        @Override
        public PaneSpec[] newArray(int size) {
            return new PaneSpec[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "PaneSpec{" + key + " " + width + "x" + height + "@" + densityDpi + " flags=" + flags + "}";
    }
}
