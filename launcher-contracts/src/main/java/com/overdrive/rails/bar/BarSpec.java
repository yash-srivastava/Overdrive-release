package com.overdrive.rails.bar;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;

/**
 * What the launcher wants from core's bar. The launcher owns the bar's settings and pushes them on attach and on every
 * change; core keeps the last one on disk so it can bring the launcher up again after a restart.
 */
public final class BarSpec implements Parcelable {
    /** The sender's {@link BarContract#VERSION}. */
    public int version = BarContract.VERSION;
    /** Our bar is the system bar on every screen ("Replace BYD's bar"). */
    public boolean enabled;
    /** Hide BYD's bar under ours ("Hide BYD's bar"); otherwise ours only covers it. */
    public boolean hideByd = true;
    /**
     * The band at the bottom of display 0, in px: the bar plus its margins, over our home. Apps give it up too, but for
     * a launcher from {@link BarContract#VERSION_SLIM_BAND} that draws a compact bar ({@link #compactBand}): over them
     * the band is BYD's own bar's height where BYD's bar fits under ours.
     */
    public int bandPx;
    /** {@link BarContract#AUTOHIDE_OFF} or {@link BarContract#AUTOHIDE_FULLSCREEN}. */
    public int autoHide;
    /** While auto-hidden, the edge strip that still takes touches (the reveal swipe), in px. */
    public int edgePx;
    /**
     * The launcher's home leaves the navigation bar shown while our bar is up (it hides only the status bar), so core
     * may park BYD's navigation bar under our band while the home is in front. Senders before this field read false.
     */
    public boolean homeShowsNavigation;
    /**
     * The launcher draws a compact bar in a band shorter than {@link #bandPx}, so core may keep the band to BYD's own
     * bar's height while a phone projection app is in front ({@link com.overdrive.rails.ProjectionApps#bandFor}).
     * Senders before this field read false.
     */
    public boolean compactBand;
    /**
     * The top band over BYD's status bar on every app ({@link BarContract#SURFACE_TOP}, Customise's "OverDrive top bar
     * over apps"), independent of {@link #enabled}. Senders before {@link BarContract#VERSION_TOP_BAR} read false.
     */
    public boolean topBar;

    public BarSpec() {}

    @NonNull
    public BarSpec copy() {
        BarSpec s = new BarSpec();
        s.version = version;
        s.enabled = enabled;
        s.hideByd = hideByd;
        s.bandPx = bandPx;
        s.autoHide = autoHide;
        s.edgePx = edgePx;
        s.homeShowsNavigation = homeShowsNavigation;
        s.compactBand = compactBand;
        s.topBar = topBar;
        return s;
    }

    public boolean sameAs(@NonNull BarSpec o) {
        return enabled == o.enabled && hideByd == o.hideByd && bandPx == o.bandPx && autoHide == o.autoHide
                && edgePx == o.edgePx && homeShowsNavigation == o.homeShowsNavigation && compactBand == o.compactBand
                && topBar == o.topBar;
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = BarParcels.begin(p);
        p.writeInt(version);
        p.writeInt(enabled ? 1 : 0);
        p.writeInt(hideByd ? 1 : 0);
        p.writeInt(bandPx);
        p.writeInt(autoHide);
        p.writeInt(edgePx);
        p.writeInt(homeShowsNavigation ? 1 : 0);
        p.writeInt(compactBand ? 1 : 0);
        p.writeInt(topBar ? 1 : 0);
        BarParcels.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = BarParcels.open(p);
        version = BarParcels.readInt(p, end, 1);
        enabled = BarParcels.readBoolean(p, end, false);
        hideByd = BarParcels.readBoolean(p, end, true);
        bandPx = BarParcels.readInt(p, end, 0);
        autoHide = BarParcels.readInt(p, end, BarContract.AUTOHIDE_OFF);
        edgePx = BarParcels.readInt(p, end, 0);
        homeShowsNavigation = BarParcels.readBoolean(p, end, false);
        compactBand = BarParcels.readBoolean(p, end, false);
        topBar = BarParcels.readBoolean(p, end, false);
        BarParcels.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<BarSpec> CREATOR = new Creator<BarSpec>() {
        @Override
        public BarSpec createFromParcel(Parcel in) {
            BarSpec s = new BarSpec();
            s.readFrom(in);
            return s;
        }

        @Override
        public BarSpec[] newArray(int size) {
            return new BarSpec[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "BarSpec{" + (enabled ? "on" : "off") + (hideByd ? " hide" : " cover") + " band=" + bandPx
                + " autoHide=" + autoHide + " edge=" + edgePx + (homeShowsNavigation ? " homeNav" : "")
                + (compactBand ? " compact" : "") + (topBar ? " top" : "") + " v" + version
                + "}";
    }
}
