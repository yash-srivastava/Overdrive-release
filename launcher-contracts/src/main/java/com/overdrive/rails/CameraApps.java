package com.overdrive.rails;

import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * BYD's own camera apps, whose view (R, the 360 view, the turn-signal side view, the radar's) the head unit needs
 * whenever the car opens it. Shared by core and the launcher so every check agrees: reverse priority, the bar's native
 * screens, the panes, Modes and the cluster's Navigator.
 *
 * <p>panecam: never a pane app. BYD's own rules open the view on the head unit (R, the 360 key, a turn signal, the
 * radar), and on DiLink 5 it draws on a hardware plane under Android's picture, where a pane's display shows nothing of
 * it. Put in a pane on a Sealion 7 (log 2026-12-18), it drew nothing, ended by itself, was read as the pane's app
 * leaving when BYD opened it on the head unit, and was started in the pane again.
 */
public final class CameraApps {
    private CameraApps() {}

    /** BYD's camera view on DiLink 3, 4 and 100: {@code com.byd.avc/.AutoVideoActivity}. */
    public static final String AVC = "com.byd.avc";
    /** DiLink 5's camera view, the 360 view (the Sealion 7's {@code com.byd.avm/.MainActivity}). */
    public static final String AVM = "com.byd.avm";
    /** DiLink 5's camera service ({@code com.ts.avm.AvmAndroidService}, TsAvmCoordinator's): no screen of its own. */
    public static final String AVM_SERVICE = "com.ts.avm";

    /** Every one of them. */
    public static final List<String> ALL = Collections.unmodifiableList(Arrays.asList(AVC, AVM, AVM_SERVICE));

    /** Whether {@code pkg} is one of BYD's camera apps (an exact package name; null never is). */
    public static boolean isCameraApp(@Nullable String pkg) {
        return AVC.equals(pkg) || AVM.equals(pkg) || AVM_SERVICE.equals(pkg);
    }
}
