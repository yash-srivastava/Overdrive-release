package com.overdrive.rails;

import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.rails.panes.PanesContract;

/**
 * BYD's phone projection receivers, Apple CarPlay and Android Auto, as core's bar, the panes and the launcher treat
 * them. Shared by core and the launcher so both sides decide the same way. DiLink 5 has receivers of its own
 * ({@link #ANDROID_AUTO_DILINK5}, {@link #CARPLAY_DILINK5}).
 *
 * <p>Both draw the phone's picture between BYD's status bar and BYD's bar with fixed margins, in a window laid out
 * under every bar (so no inset or margin moves it), and both turn an upright screen to landscape whenever they come
 * forward. So our bar is no taller than BYD's while one is in front, and leaving CarPlay tells it the head unit took
 * the screen back, as BYD's bar does.
 *
 * <p>projpane: they go into a pane only as an experiment the owner switches on, in a tile at least
 * {@link #PANE_MIN_WIDTH} of the head unit wide, while the head unit is landscape: core runs them on a display the
 * head unit's full size and density, so the picture they negotiated with the phone (the head unit's height less both
 * bars) and their touch mapping stay exactly as full screen, and the launcher scales that display into the tile. Their
 * screen ({@link #screenOf}) is not exported: CarPlay's service opens it with no display (Android puts a new one on
 * the head unit), and core moves it into the pane.
 *
 * <p>projbands: BYD's own receivers' video screens are known from their code ({@link #knownBands}): the picture the
 * phone sends is the head unit's real size less the framework's {@code status_bar_height} and
 * {@code navigation_bar_height}, between two strips of exactly those heights at the top and bottom of the window,
 * painted BYD's bar colour. Full screen our top band and bar fill those strips exactly, never more; in a pane the
 * strips are cropped off ({@link #frameworkPx} at the density the receiver laid them out in).
 */
public final class ProjectionApps {
    private ProjectionApps() {}

    /** BYD's Apple CarPlay receiver. */
    public static final String CARPLAY = "com.byd.carplay.ui";
    /** BYD's Android Auto receiver. */
    public static final String ANDROID_AUTO = "com.byd.androidauto";
    /** The same Android Auto receiver under Google's package, which BYD's own home also looks for. */
    public static final String ANDROID_AUTO_SINK = "com.google.android.projection.sink";
    /**
     * DiLink 5's Android Auto receiver (the Sealion 7's firmware). Its firmware library opens its screen in a new
     * task with no display and a fixed 1920x1080, whenever the phone asks to show its picture. Known as an ordinary
     * app, it ran in a pane at the head unit's app area, 90 px shorter, and its re-opens were not brought into the pane.
     */
    public static final String ANDROID_AUTO_DILINK5 = "com.ts.androidauto.app";
    /**
     * DiLink 5's Apple CarPlay receiver, its Android Auto receiver's twin on the same firmware. Its firmware library
     * ({@code ts-carplay-adapter.jar}) only passes the platform's video focus on to it (a broadcast with a priority), so
     * the app opens its own screen, whose name no firmware dump or log we have shows: {@link #isScreen} takes any of
     * its activities, and the pane's placement lines name the one it showed. Not known as a projection app, it would run
     * in a pane at the head unit's app area, as its Android Auto twin did. BYD's hand-over ({@link #handOver}) is for
     * BYD's CarPlay only.
     */
    public static final String CARPLAY_DILINK5 = "com.ts.carplay.app";

    /**
     * What BYD's bar sends CarPlay when the driver leaves it through the bar. CarPlay's screen then tells the iPhone the
     * head unit took the screen (so Siri, calls and navigation prompts ask for it again) and closes itself. Only that
     * screen listens, and only while it exists. {@link #EXTRA_DEST} says where the driver went; CarPlay only logs it.
     */
    public static final String ACTION_CLOSE_CARPLAY = "byd.intent.action.CLOSE_CARPLAY_BY_NAVIGATIONBAR";
    public static final String EXTRA_DEST = "dest";

    /** projpane: the narrowest pane, as a share of the head unit's width, that offers a phone projection app. */
    public static final float PANE_MIN_WIDTH = 0.45f;

    /** CarPlay's video screen (not exported; its service opens it). */
    public static final String CARPLAY_SCREEN = "com.byd.carplay.ui.VideoActivity";
    /** Android Auto's video screen, under both of its packages (not exported; its launcher entry opens it). */
    public static final String ANDROID_AUTO_SCREEN = "com.google.android.projection.sink.ui.AAPVideoActivity";
    /** DiLink 5's Android Auto video screen: its launcher entry, which it also opens for the phone's picture. */
    public static final String ANDROID_AUTO_DILINK5_SCREEN = "com.ts.androidauto.app.display.AapActivity";

    /** The name prefix of the display the main app shows a projection app on for the cluster. */
    public static final String DISPLAY_PREFIX = "OverDriveProjection-";

    /** Whether {@code pkg} is one of the phone projection receivers. */
    public static boolean isProjection(@Nullable String pkg) {
        return CARPLAY.equals(pkg) || ANDROID_AUTO.equals(pkg) || ANDROID_AUTO_SINK.equals(pkg)
                || ANDROID_AUTO_DILINK5.equals(pkg) || CARPLAY_DILINK5.equals(pkg);
    }

    /** Whether {@code pkg} is a CarPlay receiver, BYD's or DiLink 5's (the rest are Android Auto's). */
    public static boolean isCarPlay(@Nullable String pkg) {
        return CARPLAY.equals(pkg) || CARPLAY_DILINK5.equals(pkg);
    }

    /** projbands: the framework dimen BYD's receivers leave free at the top of their window. */
    public static final String STATUS_BAR_HEIGHT = "status_bar_height";
    /** projbands: the framework dimen BYD's receivers leave free at the bottom of their window. */
    public static final String NAVIGATION_BAR_HEIGHT = "navigation_bar_height";

    /**
     * projbands: whether {@code pkg} is one of BYD's receivers whose video screen's strips are known from its own code:
     * CarPlay ({@code surface_layout}'s margins) and Android Auto under both of its packages ({@code activity_video}'s
     * margins and strips). Not DiLink 5's receivers: no code of theirs on hand shows their layout, so they keep what
     * they had.
     */
    public static boolean knownBands(@Nullable String pkg) {
        return CARPLAY.equals(pkg) || ANDROID_AUTO.equals(pkg) || ANDROID_AUTO_SINK.equals(pkg);
    }

    /**
     * projbands: whether the activity {@code topPackage}/{@code topClass} is the video screen ({@link #screenOf}) of
     * receiver {@code pkg} whose strips are known ({@link #knownBands}): the one window that lays the picture out
     * between them. Its other screens (the floating connect and device dialogs) don't.
     */
    public static boolean bandedScreen(@Nullable String pkg, @Nullable String topPackage, @Nullable String topClass) {
        return knownBands(pkg) && screenOf(pkg) != null && isScreen(pkg, topPackage, topClass);
    }

    /**
     * projbands: the framework dimen {@code name} ({@link #STATUS_BAR_HEIGHT} or {@link #NAVIGATION_BAR_HEIGHT}) in
     * whole px at {@code densityDpi}, as a receiver laid out at that density reads it (getDimensionPixelSize); the
     * system's own density for 0. From {@code Resources.getSystem()}, whose own density may be the panel's first one
     * in a process without an app (core). 0 when it can't be read.
     */
    public static int frameworkPx(@NonNull String name, int densityDpi) {
        try {
            android.content.res.Resources r = android.content.res.Resources.getSystem();
            int id = r.getIdentifier(name, "dimen", "android");
            if (id == 0) return 0;
            if (densityDpi <= 0) return Math.max(0, r.getDimensionPixelSize(id));
            android.util.TypedValue v = new android.util.TypedValue();
            r.getValue(id, v, true);
            if (v.type != android.util.TypedValue.TYPE_DIMENSION) return Math.max(0, r.getDimensionPixelSize(id));
            // (dp and px are all a bar's height is given in: the font scale stays the system's)
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            m.setTo(r.getDisplayMetrics());
            m.densityDpi = densityDpi;
            m.density = densityDpi / (float) android.util.DisplayMetrics.DENSITY_DEFAULT;
            return Math.max(0, android.util.TypedValue.complexToDimensionPixelSize(v.data, m));
        } catch (Throwable unreadable) {
            return 0;
        }
    }

    /**
     * projpane: the receiver's video screen activity, or null for an app that isn't a projection receiver and for
     * {@link #CARPLAY_DILINK5}, whose screen isn't known ({@link #isScreen}).
     */
    @Nullable
    public static String screenOf(@Nullable String pkg) {
        if (CARPLAY.equals(pkg)) return CARPLAY_SCREEN;
        if (ANDROID_AUTO.equals(pkg) || ANDROID_AUTO_SINK.equals(pkg)) return ANDROID_AUTO_SCREEN;
        if (ANDROID_AUTO_DILINK5.equals(pkg)) return ANDROID_AUTO_DILINK5_SCREEN;
        return null;
    }

    /**
     * projpane: whether the activity {@code topPackage}/{@code topClass} is receiver {@code pkg}'s video screen: the one
     * {@link #screenOf} names, or any activity of its own package for a receiver whose screen isn't known
     * ({@link #CARPLAY_DILINK5}). False for an app that isn't a projection receiver.
     */
    public static boolean isScreen(@Nullable String pkg, @Nullable String topPackage, @Nullable String topClass) {
        if (!isProjection(pkg) || !pkg.equals(topPackage) || topClass == null || topClass.isEmpty()) return false;
        String screen = screenOf(pkg);
        return screen == null || screen.equals(topClass);
    }

    /**
     * projpane: whether a pane {@code paneWidthPx} wide may hold a phone projection app on a head unit whose longer
     * side is {@code headUnitWidthPx}: at least {@link #PANE_MIN_WIDTH} of it (split screen's panes and the wide
     * tiles), so the scaled phone picture stays readable. False while either is unknown.
     */
    public static boolean fitsPane(int paneWidthPx, int headUnitWidthPx) {
        return paneWidthPx > 0 && headUnitWidthPx > 0 && paneWidthPx >= Math.ceil(PANE_MIN_WIDTH * headUnitWidthPx);
    }

    /**
     * projpane: why a phone projection app can't go into a pane now, as a {@link PanesContract} reason, or
     * {@link PanesContract#REASON_NONE}: the launch didn't offer it ({@link PanesContract#APP_PROJECTION_OK}: the
     * owner's setting is off), the head unit stands upright (the receiver would turn it as its screen resumed; turning
     * it also widens an upright screen's narrow tiles, so that is said first), the cluster shows it, or the tile is too
     * narrow ({@link #fitsPane}).
     */
    public static int paneRefusal(int appFlags, int paneWidthPx, int headUnitWidthPx, boolean upright, boolean onCluster) {
        if ((appFlags & PanesContract.APP_PROJECTION_OK) == 0) return PanesContract.REASON_DISPLAY_DENIED;
        if (upright) return PanesContract.REASON_PROJECTION_UPRIGHT;
        if (onCluster) return PanesContract.REASON_PROJECTION_CLUSTER;
        if (!fitsPane(paneWidthPx, headUnitWidthPx)) return PanesContract.REASON_PROJECTION_SMALL;
        return PanesContract.REASON_NONE;
    }

    /**
     * projpane: whether the head unit's screen stands upright, as the receivers read it: BYD's physical orientation
     * ({@code physical}, IWindowManager.getPhysicalWindowOrientation, BYD firmware only) 1 or 3 is upright, 0 or 2
     * landscape; without it, display 0's real size ({@code width} x {@code height}) taller than wide.
     */
    public static boolean upright(@Nullable Integer physical, int width, int height) {
        if (physical != null) {
            if (physical == 0 || physical == 2) return false;
            if (physical == 1 || physical == 3) return true;
        }
        return width > 0 && height > width;
    }

    /** Whether a display of this name is the cluster's projection display. */
    public static boolean isProjectionDisplay(@Nullable String displayName) {
        return displayName != null && displayName.startsWith(DISPLAY_PREFIX);
    }

    /**
     * Whether leaving {@code front} (the app in front of the head unit) for {@code dest} needs CarPlay's hand-over:
     * CarPlay is in front and the driver goes anywhere else. Android Auto hands its screen back by itself when it stops.
     * BYD's CarPlay only: the broadcast is for BYD's package, and DiLink 5's CarPlay ({@link #CARPLAY_DILINK5}) follows
     * its platform's video focus instead.
     */
    public static boolean needsHandOver(@Nullable String front, @Nullable String dest) {
        return CARPLAY.equals(front) && !CARPLAY.equals(dest);
    }

    /** The hand-over broadcast, for CarPlay's own package only (on the foreground queue: the driver just left it). */
    @NonNull
    public static Intent handOver(@Nullable String dest) {
        return new Intent(ACTION_CLOSE_CARPLAY).setPackage(CARPLAY).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(EXTRA_DEST, dest != null ? dest : "home");
    }

    /**
     * The band while {@code front} is in front: BYD's own bar's height ({@code bydBarPx}) over a projection app, which
     * keeps only that strip free below its picture; {@code bandPx} otherwise, and when BYD's bar's height is unknown or
     * not smaller.
     */
    public static int bandFor(@Nullable String front, int bandPx, int bydBarPx) {
        return bandFor(front, bandPx, bydBarPx, 0);
    }

    /**
     * projbands: {@link #bandFor(String, int, int)}, but over a receiver whose strips are known ({@link #knownBands})
     * exactly its bottom strip ({@code stripPx}, the framework's navigation_bar_height the receiver laid out with)
     * where that is known (more than 0): our bar fills the strip and covers none of the picture, whatever BYD's own bar
     * measures or is.
     */
    public static int bandFor(@Nullable String front, int bandPx, int bydBarPx, int stripPx) {
        if (stripPx > 0 && knownBands(front)) return stripPx;
        return isProjection(front) && bydBarPx > 0 && bydBarPx < bandPx ? bydBarPx : bandPx;
    }

    /**
     * projbands: our band over a receiver whose strips are known, its bottom strip {@code stripPx}: that strip, or BYD's
     * own bar where that stays shown whatever we do ({@code bydShownPx}: in cover mode, or a bottom window that isn't a
     * navigation bar) and is taller, so ours covers it whole and hides no row of the picture it doesn't, as before; never
     * taller than our own band ({@code bandPx}) for that. 0 while the strip isn't known.
     */
    public static int receiverBand(int stripPx, int bydShownPx, int bandPx) {
        if (stripPx <= 0) return 0;
        return Math.max(stripPx, Math.min(bydShownPx, bandPx));
    }

    /**
     * projbands: how much of display 0's bottom core keeps from every app (its overscan band) while a receiver whose
     * strips are known is in front, its bottom strip {@code stripPx}: none, because the receiver made the phone's
     * picture for its window being the whole display, and a band kept from it shortens even that window, lifting its
     * strip above ours. Only BYD's own bar of exactly the strip's height ({@code bydBarPx}) lying in it under ours
     * ({@code inStrip}: parked there, or shown there in cover mode) is kept, which takes nothing more from the window.
     */
    public static int receiverMargin(int stripPx, int bydBarPx, boolean inStrip) {
        return inStrip ? receiverParkBand(stripPx, bydBarPx) : 0;
    }

    /**
     * projbands: the band BYD's bar parks under while such a receiver is in front ({@link #receiverMargin}): its strip
     * where BYD's bar is exactly that tall, so parked it keeps nothing of the receiver's window; none otherwise (BYD's
     * bar stays hidden by policy, our bar over the strip).
     */
    public static int receiverParkBand(int stripPx, int bydBarPx) {
        return stripPx > 0 && bydBarPx == stripPx ? stripPx : 0;
    }
}
