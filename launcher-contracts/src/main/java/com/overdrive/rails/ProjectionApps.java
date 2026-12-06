package com.overdrive.rails;

import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * BYD's phone projection receivers, Apple CarPlay and Android Auto, as core's bar, the panes and the launcher treat
 * them. Shared by core and the launcher so both sides decide the same way.
 *
 * <p>Both draw the phone's picture between BYD's status bar and BYD's bar with fixed margins, in a window laid out
 * under every bar (so no inset or margin moves it), and both turn an upright screen to landscape whenever they come
 * forward. So they never go into a pane, our bar is no taller than BYD's while one is in front, and leaving CarPlay
 * tells it the head unit took the screen back, as BYD's bar does.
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
     * What BYD's bar sends CarPlay when the driver leaves it through the bar. CarPlay's screen then tells the iPhone the
     * head unit took the screen (so Siri, calls and navigation prompts ask for it again) and closes itself. Only that
     * screen listens, and only while it exists. {@link #EXTRA_DEST} says where the driver went; CarPlay only logs it.
     */
    public static final String ACTION_CLOSE_CARPLAY = "byd.intent.action.CLOSE_CARPLAY_BY_NAVIGATIONBAR";
    public static final String EXTRA_DEST = "dest";

    /** The name prefix of the display the main app shows a projection app on for the cluster. */
    public static final String DISPLAY_PREFIX = "OverDriveProjection-";

    /** Whether {@code pkg} is one of the phone projection receivers. */
    public static boolean isProjection(@Nullable String pkg) {
        return CARPLAY.equals(pkg) || ANDROID_AUTO.equals(pkg) || ANDROID_AUTO_SINK.equals(pkg);
    }

    /** Whether a display of this name is the cluster's projection display. */
    public static boolean isProjectionDisplay(@Nullable String displayName) {
        return displayName != null && displayName.startsWith(DISPLAY_PREFIX);
    }

    /**
     * Whether leaving {@code front} (the app in front of the head unit) for {@code dest} needs CarPlay's hand-over:
     * CarPlay is in front and the driver goes anywhere else. Android Auto hands its screen back by itself when it stops.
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
        return isProjection(front) && bydBarPx > 0 && bydBarPx < bandPx ? bydBarPx : bandPx;
    }
}
