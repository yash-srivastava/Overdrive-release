package com.overdrive.rails.bar;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** What a repair found and fixed ({@link BarContract#ITEM_POLICY_NAVIGATION} and so on). */
public final class BarRepair implements Parcelable {
    /** {@link BarContract#REPAIR_NOTHING}, {@link BarContract#REPAIR_FIXED}, ..._FAILED or ..._UNSUPPORTED. */
    public int status;
    /** Items that hid or squeezed the system bar before the repair. */
    public int found;
    /** Items the repair put back. */
    public int fixed;
    /** What was done, in English, for logs. */
    @Nullable public String detail;

    public BarRepair() {}

    @NonNull
    public static BarRepair of(int status, int found, int fixed, @Nullable String detail) {
        BarRepair r = new BarRepair();
        r.status = status;
        r.found = found;
        r.fixed = fixed;
        r.detail = detail;
        return r;
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = BarParcels.begin(p);
        p.writeInt(status);
        p.writeInt(found);
        p.writeInt(fixed);
        p.writeString(detail);
        BarParcels.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = BarParcels.open(p);
        status = BarParcels.readInt(p, end, BarContract.REPAIR_FAILED);
        found = BarParcels.readInt(p, end, 0);
        fixed = BarParcels.readInt(p, end, 0);
        detail = BarParcels.readString(p, end);
        BarParcels.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<BarRepair> CREATOR = new Creator<BarRepair>() {
        @Override
        public BarRepair createFromParcel(Parcel in) {
            BarRepair r = new BarRepair();
            r.readFrom(in);
            return r;
        }

        @Override
        public BarRepair[] newArray(int size) {
            return new BarRepair[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "BarRepair{status=" + status + " found=" + found + " fixed=" + fixed + " " + detail + "}";
    }
}
