package com.overdrive.rails.widgets;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** One Widget Builder widget in core's store, or one of the ready-made ones the app ships, without its doc. */
public final class WidgetDocInfo implements Parcelable {
    /** Car-side id: "custom:" + the store id, or "bundled:" + the template's name. */
    @Nullable public String id;
    @Nullable public String name;
    /** Wall-clock ms of the doc's last change; a launcher fetches the doc again when it moves. */
    public long updatedMs;
    /** The owner put it on screen in the app's widgets overlay. */
    public boolean shown;
    /** A ready-made widget the app ships. */
    public boolean bundled;

    public WidgetDocInfo() {}

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = WidgetParcels.begin(p);
        p.writeString(id);
        p.writeString(name);
        p.writeLong(updatedMs);
        p.writeInt(shown ? 1 : 0);
        p.writeInt(bundled ? 1 : 0);
        WidgetParcels.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = WidgetParcels.open(p);
        id = WidgetParcels.readString(p, end);
        name = WidgetParcels.readString(p, end);
        updatedMs = WidgetParcels.readLong(p, end, 0L);
        shown = WidgetParcels.readInt(p, end, 0) == 1;
        bundled = WidgetParcels.readInt(p, end, 0) == 1;
        WidgetParcels.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<WidgetDocInfo> CREATOR = new Creator<WidgetDocInfo>() {
        @Override
        public WidgetDocInfo createFromParcel(Parcel in) {
            WidgetDocInfo d = new WidgetDocInfo();
            d.readFrom(in);
            return d;
        }

        @Override
        public WidgetDocInfo[] newArray(int size) {
            return new WidgetDocInfo[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "WidgetDocInfo{" + id + " " + updatedMs + (shown ? " shown" : "") + (bundled ? " bundled" : "") + "}";
    }
}
