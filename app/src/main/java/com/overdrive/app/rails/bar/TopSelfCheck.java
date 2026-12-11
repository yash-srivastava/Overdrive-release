package com.overdrive.app.rails.bar;

import android.graphics.Rect;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.rails.bar.BarContract;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The top band's self-check, run once per core start the first time the band is asked for: every step fails toward
 * BYD's own bar ({@code BarContract.TOP_*}, the reason shows under the launcher's toggle). Pure; {@link BarTop} reads
 * the dumps.
 *
 * <ol>
 *   <li>Android 10 to 13 ({@link #sdkSupport}).</li>
 *   <li>Our window adds without an error (BarTop).</li>
 *   <li>The status bar's frame reads, and our window lands exactly on it ({@link #frameCheck}).</li>
 *   <li>Android 12+: the band's surface is a trusted overlay, as {@code dumpsys input} says ({@link #trusted}).</li>
 *   <li>A pull-down window is known ({@link #pullDownWindow}).</li>
 *   <li>The first pull-down opens (BarTop, through {@link PullDown}).</li>
 * </ol>
 */
final class TopSelfCheck {
    /** BYD's pull-down windows, the first present wins: DiLink 3's panel, Android 13's shade, Android 10's status bar. */
    private static final String[] PULL_DOWN_WINDOWS = {
            TopDumps.BYD_QS_BAR, TopDumps.NOTIFICATION_SHADE, TopDumps.STATUS_BAR};
    /** One input window in {@code dumpsys input}'s list: {@code "  3: name='...', ..."}. */
    private static final Pattern INPUT_WINDOW = Pattern.compile("^\\s*\\d+: name='([^']*)'(.*)$");

    private TopSelfCheck() {}

    /** {@code TOP_OK} on Android 10 to 13 (SDK 29 to 33), else {@code TOP_SDK}. */
    static int sdkSupport(int sdk) {
        return sdk >= 29 && sdk <= 33 ? BarContract.TOP_OK : BarContract.TOP_SDK;
    }

    /** {@code TOP_OK} when our window's frame is exactly the status bar's, and not empty; else {@code TOP_NO_FRAME}. */
    static int frameCheck(@Nullable Rect status, @NonNull Rect ours) {
        return !TopDumps.empty(status) && TopDumps.same(status, ours) ? BarContract.TOP_OK : BarContract.TOP_NO_FRAME;
    }

    /** The pull-down window this head unit has ({@code dumpsys window windows}), or null when none is known. */
    @Nullable
    static String pullDownWindow(@NonNull String windowsDump) {
        for (String name : PULL_DOWN_WINDOWS) {
            if (TopDumps.hasWindow(windowsDump, name)) return name;
        }
        return null;
    }

    /**
     * Whether every input window of ours ({@code windowTitle}: the window itself and its SurfaceView's layer) is a
     * trusted overlay in {@code dumpsys input}: Android 13 says so in {@code inputConfig=... | TRUSTED_OVERLAY}, Android
     * 12 in {@code trustedOverlay=true}. False when none of ours is listed. An untrusted layer would mark every touch on
     * an app under or beside it as obscured, and drop the touches it passes through.
     */
    static boolean trusted(@NonNull String inputDump, @NonNull String windowTitle) {
        // Ours by the whole title: "a1b2c3 OverDriveBarTop", "SurfaceView[OverDriveBarTop](BLAST)#9" (13) or
        // "SurfaceView - OverDriveBarTop#9" (12), never "OverDriveBarTopSensor" (the sensor, untrusted and harmless).
        Pattern ours = Pattern.compile("(?:^|[^A-Za-z0-9_])" + Pattern.quote(windowTitle) + "(?:$|[^A-Za-z0-9_])");
        boolean any = false;
        for (String line : inputDump.split("\n")) {
            Matcher m = INPUT_WINDOW.matcher(line);
            if (!m.find() || !ours.matcher(m.group(1)).find()) continue;
            any = true;
            String rest = m.group(2);
            boolean trust = rest.contains("trustedOverlay=true") || inputConfigTrusted(rest);
            if (!trust) return false;
        }
        return any;
    }

    private static boolean inputConfigTrusted(String rest) {
        int k = rest.indexOf("inputConfig=");
        if (k < 0) return false;
        int end = rest.indexOf(", ", k);
        String config = end > k ? rest.substring(k, end) : rest.substring(k);
        return config.contains("TRUSTED_OVERLAY");
    }
}
