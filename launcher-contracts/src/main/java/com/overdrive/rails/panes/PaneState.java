package com.overdrive.rails.panes;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** A pane as core sees it: its phase, its display and app, its size, input focus and the IME. */
public final class PaneState implements Parcelable {
    public int paneId;
    /** Increases with every change, per pane. */
    public int seq;
    /** {@link PanesContract}{@code .PHASE_*}. */
    public int phase = PanesContract.PHASE_EMPTY;
    /** {@link PanesContract}{@code .REASON_*}. */
    public int reason = PanesContract.REASON_NONE;
    /** {@link PanesContract}{@code .STATE_*}. */
    public int flags;
    public int displayId = -1;
    /** The app's task, -1 when none. */
    public int taskId = -1;
    /** The app: the one asked for, or the one running. */
    @Nullable public String packageName;
    /** The activity on top of the pane's task, when known. */
    @Nullable public String className;
    public int width;
    public int height;
    public int densityDpi;
    /** Height in pixels of the IME on the head unit while it serves this pane; 0 when hidden or in the pane. */
    public int imeHeight;
    /** The output generation that holds the app's frames (0: none yet); see {@link PaneSurface#generation}. */
    public int frameGeneration;
    /** panefit: the owner's fit core applies to the app here ({@link PaneFit}{@code .MODE_*}; UNSET for a pre-panefit launcher). */
    public int fitMode = PaneFit.MODE_UNSET;
    /** panefit: what the display is now ({@link PaneFit}{@code .KIND_*}); {@link PaneFit#KIND_UNKNOWN} from a core before panefit. */
    public int fitKind = PaneFit.KIND_UNKNOWN;
    /** panefit: the app's shape as core sees it ({@link PaneFit}{@code .SHAPE_*}). */
    public int fitShape;
    /**
     * panesize: the owner's Size core applies to the app here, a percentage ({@link PaneFit#SIZE_AUTO} when none
     * applies); {@link PaneFit#SIZE_UNSET} from a core before panesize, or for a launcher before it.
     */
    public int sizePercent = PaneFit.SIZE_UNSET;

    public PaneState() {}

    public boolean has(int flag) {
        return (flags & flag) != 0;
    }

    public void copyFrom(@NonNull PaneState o) {
        paneId = o.paneId;
        seq = o.seq;
        phase = o.phase;
        reason = o.reason;
        flags = o.flags;
        displayId = o.displayId;
        taskId = o.taskId;
        packageName = o.packageName;
        className = o.className;
        width = o.width;
        height = o.height;
        densityDpi = o.densityDpi;
        imeHeight = o.imeHeight;
        frameGeneration = o.frameGeneration;
        fitMode = o.fitMode;
        fitKind = o.fitKind;
        fitShape = o.fitShape;
        sizePercent = o.sizePercent;
    }

    @NonNull
    public PaneState copy() {
        PaneState s = new PaneState();
        s.copyFrom(this);
        return s;
    }

    /** True when the fields a client shows differ (the sequence number aside). */
    public boolean differs(@NonNull PaneState o) {
        return phase != o.phase || reason != o.reason || flags != o.flags || displayId != o.displayId
                || taskId != o.taskId || !same(packageName, o.packageName) || !same(className, o.className)
                || width != o.width || height != o.height || densityDpi != o.densityDpi || imeHeight != o.imeHeight
                || frameGeneration != o.frameGeneration || fitMode != o.fitMode || fitKind != o.fitKind
                || fitShape != o.fitShape || sizePercent != o.sizePercent;
    }

    private static boolean same(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = PaneParcels.begin(p);
        p.writeInt(paneId);
        p.writeInt(seq);
        p.writeInt(phase);
        p.writeInt(reason);
        p.writeInt(this.flags);
        p.writeInt(displayId);
        p.writeInt(taskId);
        p.writeString(packageName);
        p.writeString(className);
        p.writeInt(width);
        p.writeInt(height);
        p.writeInt(densityDpi);
        p.writeInt(imeHeight);
        p.writeInt(frameGeneration);
        p.writeInt(fitMode);
        p.writeInt(fitKind);
        p.writeInt(fitShape);
        p.writeInt(sizePercent);
        PaneParcels.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = PaneParcels.open(p);
        paneId = PaneParcels.readInt(p, end, 0);
        seq = PaneParcels.readInt(p, end, 0);
        phase = PaneParcels.readInt(p, end, PanesContract.PHASE_EMPTY);
        reason = PaneParcels.readInt(p, end, PanesContract.REASON_NONE);
        flags = PaneParcels.readInt(p, end, 0);
        displayId = PaneParcels.readInt(p, end, -1);
        taskId = PaneParcels.readInt(p, end, -1);
        packageName = PaneParcels.readString(p, end);
        className = PaneParcels.readString(p, end);
        width = PaneParcels.readInt(p, end, 0);
        height = PaneParcels.readInt(p, end, 0);
        densityDpi = PaneParcels.readInt(p, end, 0);
        imeHeight = PaneParcels.readInt(p, end, 0);
        frameGeneration = PaneParcels.readInt(p, end, 0);
        fitMode = PaneParcels.readInt(p, end, PaneFit.MODE_UNSET);
        fitKind = PaneParcels.readInt(p, end, PaneFit.KIND_UNKNOWN);
        fitShape = PaneParcels.readInt(p, end, 0);
        sizePercent = PaneParcels.readInt(p, end, PaneFit.SIZE_UNSET);
        PaneParcels.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<PaneState> CREATOR = new Creator<PaneState>() {
        @Override
        public PaneState createFromParcel(Parcel in) {
            PaneState s = new PaneState();
            s.readFrom(in);
            return s;
        }

        @Override
        public PaneState[] newArray(int size) {
            return new PaneState[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "PaneState{#" + paneId + " " + PanesContract.phaseName(phase)
                + (reason == PanesContract.REASON_NONE ? "" : "(" + PanesContract.reasonName(reason) + ")")
                + " d" + displayId + " t" + taskId + " " + packageName + " " + width + "x" + height + "@" + densityDpi
                + " flags=" + flags + (imeHeight > 0 ? " ime=" + imeHeight : "") + " frames@" + frameGeneration
                + " fit " + PaneFit.modeName(fitMode) + "/" + PaneFit.kindName(fitKind)
                + (sizePercent != PaneFit.SIZE_UNSET && sizePercent != PaneFit.SIZE_AUTO
                        ? " size " + PaneFit.sizeName(sizePercent) : "")
                + " seq=" + seq + "}";
    }
}
