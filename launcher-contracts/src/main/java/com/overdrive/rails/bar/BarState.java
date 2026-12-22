package com.overdrive.rails.bar;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** The bar and BYD's bar as core sees them. */
public final class BarState implements Parcelable {
    public int version = BarContract.VERSION;
    /** {@link BarContract#PHASE_OFF} and so on. */
    public int phase;
    /** {@link BarContract#PLATFORM_OK} and so on. */
    public int platform;
    /** What BYD's bar is: {@link BarContract#BYD_NAVIGATION_BAR} and so on. */
    public int bydBar;
    /** {@link BarContract#BYD_SHOWN}, {@link BarContract#BYD_HIDDEN} or {@link BarContract#BYD_COVERED}. */
    public int bydState;
    /** The window or package BYD's bar belongs to, when found. */
    @Nullable public String bydOwner;
    /** BYD's bar's height in px when seen, else 0. */
    public int bydHeightPx;
    /**
     * The band reserved at the bottom of display 0 now, in px; 0 when apps have the whole screen. Auto-hidden it is 0,
     * but while the bar steps aside for BYD's own screen (the camera view, R), when BYD's bar is left as it is, it is
     * the band still in force (older cores said 0 then too). slimband: our band over the home, which may reach over the
     * home's window by what it is taller than BYD's own bar ({@link BarContract#VERSION_SLIM_BAND}).
     */
    public int bandPx;
    /** Slid away over a full-screen app. */
    public boolean autoHidden;
    /** Back over the full-screen app after an edge swipe. */
    public boolean revealed;
    /** The expanded surface is up. */
    public boolean expanded;
    /** The journal holds BYD's original settings: they are changed now, or being put back. */
    public boolean journalHeld;
    public int displayWidth;
    public int displayHeight;
    public int densityDpi;
    /** Why the bar last came down or failed (English, for logs and the editor's detail line). */
    @Nullable public String reason;
    /** elapsedRealtime of the last phase change. */
    public long sinceMs;
    /** What {@link BarContract#KEY_SCREEN_OFF} does here: {@link BarContract#SCREEN_OFF_NONE} or SCREEN_OFF_BACKLIGHT. */
    public int screenOff;
    /**
     * What the bar's Rotate screen key can do here: {@link BarContract#SCREEN_ROTATE_TOGGLE}, or
     * {@link BarContract#SCREEN_ROTATE_NONE} (an older core, or core found this head unit's screen doesn't turn).
     */
    public int screenRotate;
    /**
     * Whether the bar's Seat memory key can recall and save this car's memory positions:
     * {@link BarContract#SEAT_MEMORY_DRIVER}, or {@link BarContract#SEAT_MEMORY_NONE} (an older core, or a car that
     * says it has no seat memory).
     */
    public int seatMemory;
    /** From {@link BarContract#VERSION_TOP_BAR}: {@code TOP_*}, whether the top band can run here, else why not. */
    public int topSupport = BarContract.TOP_UNCHECKED;
    /** {@code PHASE_*}: the top band's own phase. */
    public int topPhase;
    /** {@code TOP_ASIDE_*}: why the top band is aside now; {@link BarContract#TOP_ASIDE_NONE} while it shows. */
    public int topAside = BarContract.TOP_ASIDE_OFF;
    /** The top band's frame on display 0 in px (BYD's status bar's); all 0 when there is none. */
    public int topLeft, topTop, topRight, topBottom;
    /** Why {@link #topSupport} isn't {@link BarContract#TOP_OK}, in English, for logs. */
    @Nullable public String topReason;
    /**
     * From {@link BarContract#VERSION_HELD_TAPS}: how many taps core held off since it started, on our bar shown over
     * BYD's camera view while the car is in R (none of them reaches the launcher). It only counts on: a launcher that
     * sees it rise says why nothing happened. Older cores read 0.
     */
    public int heldTaps;
    /**
     * From {@link BarContract#VERSION_HELD_TAPS}: what our bar does over BYD's camera view now,
     * {@link BarContract#NATIVE_SHOWN} and so on; {@link BarContract#NATIVE_NONE} without one (and from older cores).
     */
    public int nativeMode = BarContract.NATIVE_NONE;
    /**
     * From {@link BarContract#VERSION_BAR_FIT}: while our bar is shown over BYD's camera view in a band taller than
     * BYD's own bar, the height in px the bar itself is drawn at, along the band's bottom (BYD's bar's own); the band
     * above it, which reaches up to where BYD's view ends so that nothing of BYD's bar shows, is the bar's own ground.
     * 0: the bar fills its band as ever (and from older cores). Core says 0 again since lv2-reverseband: over BYD's
     * view the band runs from where the view ends, and the bar fills it, with no strip of bare ground above it.
     */
    public int fitPx;

    public BarState() {}

    @NonNull
    public BarState copy() {
        BarState s = new BarState();
        s.copyFrom(this);
        return s;
    }

    public void copyFrom(@NonNull BarState o) {
        version = o.version;
        phase = o.phase;
        platform = o.platform;
        bydBar = o.bydBar;
        bydState = o.bydState;
        bydOwner = o.bydOwner;
        bydHeightPx = o.bydHeightPx;
        bandPx = o.bandPx;
        autoHidden = o.autoHidden;
        revealed = o.revealed;
        expanded = o.expanded;
        journalHeld = o.journalHeld;
        displayWidth = o.displayWidth;
        displayHeight = o.displayHeight;
        densityDpi = o.densityDpi;
        reason = o.reason;
        sinceMs = o.sinceMs;
        screenOff = o.screenOff;
        screenRotate = o.screenRotate;
        seatMemory = o.seatMemory;
        topSupport = o.topSupport;
        topPhase = o.topPhase;
        topAside = o.topAside;
        topLeft = o.topLeft;
        topTop = o.topTop;
        topRight = o.topRight;
        topBottom = o.topBottom;
        topReason = o.topReason;
        heldTaps = o.heldTaps;
        nativeMode = o.nativeMode;
        fitPx = o.fitPx;
    }

    /** Our bar is the system bar now (BYD's bar hidden or covered). */
    public boolean isUp() {
        return phase == BarContract.PHASE_UP;
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = BarParcels.begin(p);
        p.writeInt(version);
        p.writeInt(phase);
        p.writeInt(platform);
        p.writeInt(bydBar);
        p.writeInt(bydState);
        p.writeString(bydOwner);
        p.writeInt(bydHeightPx);
        p.writeInt(bandPx);
        p.writeInt(autoHidden ? 1 : 0);
        p.writeInt(revealed ? 1 : 0);
        p.writeInt(expanded ? 1 : 0);
        p.writeInt(journalHeld ? 1 : 0);
        p.writeInt(displayWidth);
        p.writeInt(displayHeight);
        p.writeInt(densityDpi);
        p.writeString(reason);
        p.writeLong(sinceMs);
        p.writeInt(screenOff);
        p.writeInt(screenRotate);
        p.writeInt(seatMemory);
        p.writeInt(topSupport);
        p.writeInt(topPhase);
        p.writeInt(topAside);
        p.writeInt(topLeft);
        p.writeInt(topTop);
        p.writeInt(topRight);
        p.writeInt(topBottom);
        p.writeString(topReason);
        p.writeInt(heldTaps);
        p.writeInt(nativeMode);
        p.writeInt(fitPx);
        BarParcels.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = BarParcels.open(p);
        version = BarParcels.readInt(p, end, 1);
        phase = BarParcels.readInt(p, end, BarContract.PHASE_OFF);
        platform = BarParcels.readInt(p, end, BarContract.PLATFORM_OK);
        bydBar = BarParcels.readInt(p, end, BarContract.BYD_UNKNOWN);
        bydState = BarParcels.readInt(p, end, BarContract.BYD_SHOWN);
        bydOwner = BarParcels.readString(p, end);
        bydHeightPx = BarParcels.readInt(p, end, 0);
        bandPx = BarParcels.readInt(p, end, 0);
        autoHidden = BarParcels.readBoolean(p, end, false);
        revealed = BarParcels.readBoolean(p, end, false);
        expanded = BarParcels.readBoolean(p, end, false);
        journalHeld = BarParcels.readBoolean(p, end, false);
        displayWidth = BarParcels.readInt(p, end, 0);
        displayHeight = BarParcels.readInt(p, end, 0);
        densityDpi = BarParcels.readInt(p, end, 0);
        reason = BarParcels.readString(p, end);
        sinceMs = BarParcels.readLong(p, end, 0L);
        screenOff = BarParcels.readInt(p, end, BarContract.SCREEN_OFF_NONE);
        screenRotate = BarParcels.readInt(p, end, BarContract.SCREEN_ROTATE_NONE);
        seatMemory = BarParcels.readInt(p, end, BarContract.SEAT_MEMORY_NONE);
        topSupport = BarParcels.readInt(p, end, BarContract.TOP_OLD_CORE);
        topPhase = BarParcels.readInt(p, end, BarContract.PHASE_OFF);
        topAside = BarParcels.readInt(p, end, BarContract.TOP_ASIDE_OFF);
        topLeft = BarParcels.readInt(p, end, 0);
        topTop = BarParcels.readInt(p, end, 0);
        topRight = BarParcels.readInt(p, end, 0);
        topBottom = BarParcels.readInt(p, end, 0);
        topReason = BarParcels.readString(p, end);
        heldTaps = BarParcels.readInt(p, end, 0);
        nativeMode = BarParcels.readInt(p, end, BarContract.NATIVE_NONE);
        fitPx = BarParcels.readInt(p, end, 0);
        BarParcels.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<BarState> CREATOR = new Creator<BarState>() {
        @Override
        public BarState createFromParcel(Parcel in) {
            BarState s = new BarState();
            s.readFrom(in);
            return s;
        }

        @Override
        public BarState[] newArray(int size) {
            return new BarState[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "BarState{" + BarContract.phaseName(phase) + " platform=" + platform + " byd=" + bydBar + "/" + bydState
                + (bydOwner != null ? " (" + bydOwner + " " + bydHeightPx + "px)" : "") + " band=" + bandPx
                + (autoHidden ? " autoHidden" : "") + (revealed ? " revealed" : "") + (expanded ? " expanded" : "")
                + (journalHeld ? " journal" : "") + " " + displayWidth + "x" + displayHeight + "@" + densityDpi
                + (screenOff == BarContract.SCREEN_OFF_BACKLIGHT ? " screenOff=backlight" : "")
                + (screenRotate == BarContract.SCREEN_ROTATE_TOGGLE ? " rotate" : "")
                + (seatMemory == BarContract.SEAT_MEMORY_DRIVER ? " seatMemory" : "")
                + " top=" + topSupport + "/" + BarContract.phaseName(topPhase) + "/aside" + topAside
                + (topBottom > topTop ? " [" + topLeft + "," + topTop + "][" + topRight + "," + topBottom + "]" : "")
                + (nativeMode != BarContract.NATIVE_NONE ? " native=" + nativeMode : "")
                + (fitPx > 0 ? " fit=" + fitPx : "")
                + (heldTaps > 0 ? " heldTaps=" + heldTaps : "")
                + (reason != null ? " reason=" + reason : "") + "}";
    }
}
