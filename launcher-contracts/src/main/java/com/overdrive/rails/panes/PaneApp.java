package com.overdrive.rails.panes;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The app to run in a pane: a package and optionally the activity to start (its launcher entry when null). An app
 * whose task already runs elsewhere moves into the pane rather than starting twice.
 */
public final class PaneApp implements Parcelable {
    @Nullable public String packageName;
    /** Fully qualified activity class, or null for the package's launcher entry. */
    @Nullable public String className;
    public int flags;
    /**
     * panefit: the owner's fit for this app ({@link PaneFit}{@code .MODE_*}); {@link PaneFit#MODE_UNSET} keeps the
     * pane's. A core from before panefit ignores it.
     */
    public int fit;
    /**
     * panesize: the owner's Size for this app, a percentage ({@link PaneFit}{@code .SIZE_*});
     * {@link PaneFit#SIZE_UNSET} keeps the pane's. A core from before panesize ignores it.
     */
    public int size;

    public PaneApp() {}

    public PaneApp(@NonNull String packageName, @Nullable String className) {
        this.packageName = packageName;
        this.className = className;
    }

    /** Package names and class names are plain Java identifiers joined by dots (and $ for classes). */
    public boolean valid() {
        return validName(packageName, false) && (className == null || validName(className, true));
    }

    private static boolean validName(String s, boolean allowDollar) {
        if (s == null || s.isEmpty() || s.length() > 255) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.'
                    || c == '_' || (allowDollar && c == '$');
            if (!ok) return false;
        }
        return true;
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = PaneParcels.begin(p);
        p.writeString(packageName);
        p.writeString(className);
        p.writeInt(this.flags);
        p.writeInt(fit);
        p.writeInt(size);
        PaneParcels.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = PaneParcels.open(p);
        packageName = PaneParcels.readString(p, end);
        className = PaneParcels.readString(p, end);
        flags = PaneParcels.readInt(p, end, 0);
        fit = PaneParcels.readInt(p, end, PaneFit.MODE_UNSET);
        size = PaneParcels.readInt(p, end, PaneFit.SIZE_UNSET);
        PaneParcels.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<PaneApp> CREATOR = new Creator<PaneApp>() {
        @Override
        public PaneApp createFromParcel(Parcel in) {
            PaneApp a = new PaneApp();
            a.readFrom(in);
            return a;
        }

        @Override
        public PaneApp[] newArray(int size) {
            return new PaneApp[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "PaneApp{" + packageName + (className == null ? "" : "/" + className) + "}";
    }
}
