package com.overdrive.rails.bar;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;

/** The app in front on display 0 and the ones running, from core's task watcher. */
public final class BarApps implements Parcelable {
    /** The package of the task in front on display 0, or null when unknown. */
    @Nullable public String foreground;
    /** The task in front is the default home app. */
    public boolean foregroundHome;
    /** The app in front draws full screen (status bar hidden): video, cameras, projection. */
    public boolean fullscreen;
    /** Packages with a running task, most recent first, at most 32. */
    @NonNull public String[] running = BarParcels.EMPTY;

    public BarApps() {}

    public boolean isRunning(@Nullable String pkg) {
        if (pkg == null) return false;
        for (String r : running) if (pkg.equals(r)) return true;
        return false;
    }

    public boolean sameAs(@NonNull BarApps o) {
        return foregroundHome == o.foregroundHome && fullscreen == o.fullscreen
                && (foreground == null ? o.foreground == null : foreground.equals(o.foreground))
                && Arrays.equals(running, o.running);
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = BarParcels.begin(p);
        p.writeString(foreground);
        p.writeInt(foregroundHome ? 1 : 0);
        p.writeInt(fullscreen ? 1 : 0);
        BarParcels.writeStrings(p, running);
        BarParcels.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = BarParcels.open(p);
        foreground = BarParcels.readString(p, end);
        foregroundHome = BarParcels.readBoolean(p, end, false);
        fullscreen = BarParcels.readBoolean(p, end, false);
        running = BarParcels.readStrings(p, end);
        BarParcels.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<BarApps> CREATOR = new Creator<BarApps>() {
        @Override
        public BarApps createFromParcel(Parcel in) {
            BarApps a = new BarApps();
            a.readFrom(in);
            return a;
        }

        @Override
        public BarApps[] newArray(int size) {
            return new BarApps[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "BarApps{front=" + foreground + (foregroundHome ? " (home)" : "") + (fullscreen ? " fullscreen" : "")
                + " running=" + Arrays.toString(running) + "}";
    }
}
