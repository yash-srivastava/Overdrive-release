package com.overdrive.app.rails.bar;

import androidx.annotation.Nullable;

import com.overdrive.app.monitor.GearMonitor;
import com.overdrive.rails.CameraApps;
import com.overdrive.rails.bar.BarContract;

/**
 * BYD's own screens the bar holds for, whatever the auto-hide setting. BYD's bar and the band stay as they were while
 * one is up ({@link BarBydDefer}), and what our bar does follows from that ({@link #mode}):
 * <ul>
 *   <li>shown: where BYD's bar shows inside our band (parked, or covered in cover mode), over the camera view's bottom
 *   row, our bar stays drawn over it exactly as ever, covering no more of the view than BYD's bar does
 *   (lv2-reverseshown; before, it slid away over a plain black cover). In R it takes no taps. A band taller than
 *   BYD's bar (our medium and large sizes) is fitted to BYD's bar's own height meanwhile ({@link #overBand}).</li>
 *   <li>away: where nothing of BYD's shows in the band (the view hides the navigation bar itself, full screen with its
 *   picture reaching the bottom; or our policy hides BYD's bar) and our overscan keeps no band at the screen's bottom
 *   either, our bar slides away and its band window, left empty, takes no touches, so nothing of ours lies over the
 *   view. lv2-cambar: a band our overscan still keeps there (BYD's bar hidden by our policy when the view came up) is
 *   no app's, so ours stays shown in it rather than leave it empty; and on a screen turned with the view up (every
 *   write waiting, the overscan on the edge that was the bottom) what lies at the bottom as it stands decides.</li>
 *   <li>cover: the fallback, BYD's bar in the band while the launcher can't draw ours (dead, hung, gone, or before its
 *   first frame): a plain cover ({@link Cover}).</li>
 * </ul>
 * The hold ends {@link #SETTLE_MS} after the last reason ends.
 *
 * <p>The camera view is the case this is for. On DiLink 3 (the owner's Seal, logcat 2026-12-04 and 2026-12-05) it is
 * {@code com.byd.avc/.AutoVideoActivity}: BYD's own process starts it in a new task on display 0 from its gearbox rule
 * (R), its light rule (a turn signal: the side view) and its radar rule (an obstacle close by), keeps it up when R
 * ends (7 s after the last R to D there), and finishes it itself. BYD's settings open the same activity for the 360
 * view. Its window keeps the status bar and asks for no full screen, so neither auto-hide check sees it, yet it draws
 * to the panel's bottom edge: on Android 10 an activity's window gets the whole panel and the band only as an inset.
 *
 * <p>Three reasons hold the bar away: the car in R (before the camera view has even come up, and whatever app shows the
 * reverse picture), a listed package in front on display 0 (its task), and a listed package owning display 0's top
 * full-screen window as the window manager's policy has it (that window stands in when the task list can't be read).
 *
 * <p>Pure: every input is passed in, so it runs in a plain JVM test.
 */
final class BarNativeScreens {
    /** The car is in R. */
    static final int REVERSE = 1;
    /** A listed package's task is in front on display 0. */
    static final int FRONT = 1 << 1;
    /** A listed package owns display 0's top full-screen window. */
    static final int WINDOW = 1 << 2;

    /**
     * After the last reason ends, how long the bar stays away: R to N and back to R, or the camera view closing and
     * opening again (BYD reopens it for the next R or turn signal), never makes the bar flicker.
     */
    static final long SETTLE_MS = 1_500L;

    private BarNativeScreens() {}

    /**
     * Whether {@code pkg}'s screens, in front on display 0, hold the bar away (an exact package name; null is never
     * listed): BYD's camera apps ({@link CameraApps}: the camera view on DiLink 3, 4 and 100, DiLink 5's view and its
     * service; core's bar does not run on Android 11+ yet, so DiLink 5's are listed for when it does). Another BYD
     * screen that draws to the bottom edge while it is in use joins them here.
     */
    static boolean listed(@Nullable String pkg) {
        return CameraApps.isCameraApp(pkg);
    }

    /** The reasons that hold now: the gear, the app in front on display 0, and the owner of its top window. */
    static int reasons(boolean reverse, @Nullable String front, @Nullable String topWindow) {
        int r = 0;
        if (reverse) r |= REVERSE;
        if (listed(front)) r |= FRONT;
        if (listed(topWindow)) r |= WINDOW;
        return r;
    }

    /**
     * Whether the car is in R for the bar: a debug build's scripted gear first, then the gear monitor's fresh reading
     * (it polls the gearbox five times a second), else the last gear change heard (the monitor's reading went stale or
     * the monitor isn't running), unless ACC is known to be off (the monitor stops then, and an R it last heard must
     * not keep the bar away). Anything that isn't a gear (P 1 to S 6) is unknown.
     */
    static boolean reverse(int debugGear, int freshGear, int lastChange, boolean accKnownOff) {
        if (isGear(debugGear)) return debugGear == GearMonitor.GEAR_R;
        if (isGear(freshGear)) return freshGear == GearMonitor.GEAR_R;
        return !accKnownOff && lastChange == GearMonitor.GEAR_R;
    }

    /**
     * R by a reading of now (a debug build's scripted gear first), not by the last change heard: while it holds, a BYD
     * bar write that waits for the camera view is never forced ({@link BarBydDefer}). A stale R doesn't count, so a
     * gear monitor that stopped can't keep BYD's bar waiting for good.
     */
    static boolean freshReverse(int debugGear, int freshGear) {
        if (isGear(debugGear)) return debugGear == GearMonitor.GEAR_R;
        return freshGear == GearMonitor.GEAR_R;
    }

    static boolean isGear(int g) {
        return g >= GearMonitor.GEAR_P && g <= GearMonitor.GEAR_S;
    }

    /** A debug build's scripted gear: "R", "N", "D", "P" (any case, the first letter counts) or 1 to 6; else -1. */
    static int gearOf(@Nullable String s) {
        if (s == null) return -1;
        String t = s.trim();
        if (t.isEmpty()) return -1;
        switch (Character.toUpperCase(t.charAt(0))) {
            case 'P': return GearMonitor.GEAR_P;
            case 'R': return GearMonitor.GEAR_R;
            case 'N': return GearMonitor.GEAR_N;
            case 'D': return GearMonitor.GEAR_D;
            case 'M': return GearMonitor.GEAR_M;
            case 'S': return GearMonitor.GEAR_S;
            default: break;
        }
        try {
            int g = Integer.parseInt(t);
            return isGear(g) ? g : -1;
        } catch (NumberFormatException notANumber) {
            return -1;
        }
    }

    /** The reasons in a few English words, for the log. */
    static String describe(int reasons, @Nullable String front, @Nullable String topWindow) {
        StringBuilder b = new StringBuilder();
        if ((reasons & REVERSE) != 0) b.append("reverse");
        if ((reasons & FRONT) != 0) b.append(b.length() > 0 ? ", " : "").append(front).append(" in front");
        if ((reasons & WINDOW) != 0 && ((reasons & FRONT) == 0 || !topWindow.equals(front))) {
            b.append(b.length() > 0 ? ", " : "").append(topWindow).append("'s window on top");
        }
        return b.length() > 0 ? b.toString() : "nothing";
    }

    /**
     * lv2-reverse: the band px apps still lose while the bar steps aside for BYD's screen. BYD's bar writes wait then
     * ({@link BarBydDefer}), so the band last put in force stays reserved: our home keeps its layout instead of laying
     * out for a band of 0 and back. Away for anything else (a full-screen app) the band went back to the apps.
     */
    static int bandWhileAway(boolean writesHeld, int appliedBand) {
        return writesHeld ? Math.max(0, appliedBand) : 0;
    }

    // ── lv2-reverseshown: what our bar does over BYD's screen ───────────────────────────────────────────────────

    /** No hold (or no band window to hold): our bar as ever. */
    static final int MODE_NONE = BarContract.NATIVE_NONE;
    /**
     * Our bar stays drawn over BYD's screen, exactly as ever, with no slide away: BYD's bar shows inside our band (its
     * writes wait), over the camera view's bottom row, so ours covers no more of the view and keeps BYD's out of sight.
     */
    static final int MODE_SHOWN = BarContract.NATIVE_SHOWN;
    /**
     * The fallback: BYD's bar shows inside our band but the launcher can't draw ours (it died, hangs or left, or its
     * first frame is still to come): the band window paints a plain cover over BYD's bar instead.
     */
    static final int MODE_COVER = BarContract.NATIVE_COVER;
    /**
     * Our bar slides away, its band window left empty and passing every tap to the view: nothing of BYD's shows in our
     * band (the view hides the navigation bar itself, full screen with its picture reaching the bottom; or our policy
     * hides it).
     */
    static final int MODE_AWAY = BarContract.NATIVE_AWAY;

    /**
     * What our bar does over BYD's screen: {@code held}, a hold; {@code bydInBand}, BYD's bar shows inside our band
     * ({@link Cover#bydShows}); {@code barDraws}, the launcher draws our bar there.
     */
    static int mode(boolean held, boolean bydInBand, boolean barDraws) {
        return mode(held, bydInBand, false, barDraws);
    }

    /**
     * lv2-cambar: {@link #mode(boolean, boolean, boolean)} where our overscan alone keeps a band at the screen's bottom
     * ({@code reserved}, {@link #reserved}): BYD's bar hidden by our policy when BYD's screen came up, the band still in
     * force (its writes wait). No app lays out in it, so away would leave it empty under the view (the owner's photos,
     * 2026-12-19): ours stays shown in it instead, over nothing of the view. With no frame of the launcher's to show
     * there is nothing of BYD's to cover either: away, as before.
     */
    static int mode(boolean held, boolean bydInBand, boolean reserved, boolean barDraws) {
        if (!held) return MODE_NONE;
        if (bydInBand) return barDraws ? MODE_SHOWN : MODE_COVER;
        return reserved && barDraws ? MODE_SHOWN : MODE_AWAY;
    }

    /**
     * lv2-cambar: whether our overscan alone ({@code reservedPx}, {@link BarOverscan#bandAtBottom}) keeps enough of the
     * band ({@code bandPx}) at the screen's bottom for our bar to be drawn in it: at least {@link #LEAST_SHARE}, the
     * least the launcher fits its bar into. BYD's bar parked under ours leaves only the band less BYD's bar there (14 px
     * at medium over the Seal's 90 px bar), and a screen turned since the band was written none.
     */
    static boolean reserved(int reservedPx, int bandPx) {
        return bandPx > 0 && reservedPx >= (int) Math.ceil(bandPx * LEAST_SHARE);
    }

    /**
     * lv2-cambar: the band at the screen's bottom over BYD's screen as it stands: our overscan there ({@code
     * reservedPx}, {@link BarOverscan#bandAtBottom}) and BYD's bar where it shows in our band ({@code bydInBand},
     * {@code bydBarPx} tall, laid out right above that overscan). For the screen as it stood when BYD's screen came up
     * that is the band in force; turned since (every write waiting, our overscan along a side) only BYD's bar is left at
     * the bottom, or nothing.
     */
    static int bottomBand(int reservedPx, boolean bydInBand, int bydBarPx) {
        return Math.max(0, reservedPx) + (bydInBand ? Math.max(0, bydBarPx) : 0);
    }

    /** The mode in a word, for the log. */
    static String modeName(int mode) {
        switch (mode) {
            case MODE_SHOWN: return "shown";
            case MODE_COVER: return "cover";
            case MODE_AWAY: return "away";
            default: return "none";
        }
    }

    /**
     * For the line at a hold's end: the modes it went through ({@code seen}, bits {@code 1 << mode}) and the taps it
     * held off in R, as "shown", "shown, away; 2 taps held off in R".
     */
    static String modesSeen(int seen, int heldTaps) {
        StringBuilder b = new StringBuilder();
        for (int m = MODE_SHOWN; m <= MODE_AWAY; m++) {
            if ((seen & (1 << m)) == 0) continue;
            if (b.length() > 0) b.append(", ");
            b.append(modeName(m));
        }
        if (b.length() == 0) b.append("no bar");
        if (heldTaps > 0) {
            b.append("; ").append(heldTaps).append(heldTaps == 1 ? " tap" : " taps").append(" held off in R");
        }
        return b.toString();
    }

    /**
     * lv2-reverse: whether the band window stops every tap: only while the car is in R by a fresh reading, with our bar
     * shown over BYD's screen or the plain cover up (a stray tap must not take the driver off the reverse view, nor
     * press BYD's Home under the cover). Out of R (the view still up after R to D, a turn-signal, radar or hand-opened
     * 360 view, an R heard but gone stale) our bar works as ever, and the cover lets them through to BYD's bar under
     * it, so its keys still work with ours gone. Away, the empty band window passes them to the view.
     */
    static boolean swallows(int mode, boolean freshReverse) {
        return freshReverse && (mode == MODE_SHOWN || mode == MODE_COVER);
    }

    /** lv2-reverse: whether the band window takes touches: our bar's (no hold, or shown), else only to stop them. */
    static boolean touchable(int mode, boolean swallows) {
        return mode == MODE_NONE || mode == MODE_SHOWN || swallows;
    }

    /**
     * lv2-reverseshown: whether the bar's full-screen sheet (the climate panel, the seat memory picker, a panel) may
     * open while BYD's screen holds the bar: never in R, nor with our bar away or only its cover there, as it would
     * cover the camera view; out of R from our bar shown over the view, as Home leaving it is, the driver's own choice.
     */
    static boolean sheetAllowed(boolean held, int mode, boolean reverse) {
        return !held || (mode == MODE_SHOWN && !reverse);
    }

    /**
     * lv2-reverseshown: the band our bar keeps while shown over BYD's screen: the one its window has (from the edge
     * strip, the app in front's), and never less than the band BYD's bar is laid out for, so it covers that bar whole.
     */
    static int shownBand(int windowBand, int bydBand, int appBand) {
        return Math.max(windowBand > 0 ? windowBand : appBand, Math.max(0, bydBand));
    }

    /**
     * lv2-cambar: {@link #shownBand(int, int, int)} with the band at the bottom as it stands ({@code bottomBand},
     * {@link #bottomBand}), on a screen that may have turned since the band in force was written ({@code turned}, that
     * write waiting for BYD's screen). The window's band (and the app's) then belong to the edge that was the bottom:
     * kept, ours went on covering the band less BYD's bar of the view's bottom row, above BYD's bar, which is all there
     * is at the bottom now (44 px on the emulator, 14 to 42 on the Seal). So a turned screen takes the bottom's alone.
     */
    static int shownBand(int windowBand, int bottomBand, int appBand, boolean turned) {
        return turned ? Math.max(0, bottomBand) : shownBand(windowBand, bottomBand, appBand);
    }

    /**
     * lv2-reversefit: how much taller than BYD's bar the shown band may stay before it is fitted to it: a size that
     * already fits (the bar's small size over a 90 px BYD bar is 92 px) is left as it is, with no resize.
     */
    static final int FIT_SLACK_PX = 4;

    /**
     * lv2-reversefit: the band our bar has over BYD's screen. Shown ({@link #MODE_SHOWN}), where the launcher draws a
     * compact bar ({@code compact}, BarSpec.compactBand) and BYD's navigation bar's height is known ({@code bydBarPx}),
     * it is that height: the camera view's window gets the whole panel, and its picture is laid out for BYD's bar at
     * the panel's bottom edge, whatever the inset, so a band taller than BYD's bar (our medium and large sizes, BYD's
     * bar parked under them) covers the picture's bottom rows. The launcher fits its bar into the shorter band as over
     * a phone projection app (BarFit). BYD's bar parked above that height stays where it is (its writes wait), only
     * its translucent top showing. The cover ({@link #MODE_COVER}, while the launcher can't draw ours) and every other
     * case keep {@link #shownBand}, which covers BYD's bar whole.
     */
    static int overBand(int mode, int windowBand, int bydBand, int appBand, int bydBarPx, boolean compact) {
        int band = shownBand(windowBand, bydBand, appBand);
        if (fits(mode, band, bydBarPx, compact)) return bydBarPx;
        return band;
    }

    /** Shown, a compact bar, BYD's bar's height known and ours taller than it by more than {@link #FIT_SLACK_PX}. */
    private static boolean fits(int mode, int band, int bydBarPx, boolean compact) {
        return mode == MODE_SHOWN && compact && bydBarPx > 0 && band - bydBarPx > FIT_SLACK_PX;
    }

    // ── lv2-reverseseam: our band meets BYD's camera view, nothing of BYD's bar between ───────────────────────

    /**
     * lv2-reverseseam: the band over BYD's screen (shown, or the cover) that covers BYD's bar whole, for a launcher
     * that fits its bar into any band ({@link BarContract#VERSION_BAR_FIT}; {@link #viewBand} takes it to where the
     * camera view ends). BYD's bar stays parked at the top of the band in force when the view came (its writes wait),
     * over the view's picture, which is laid out for BYD's bar at the panel's bottom edge. lv2-reversefit's band, cut
     * to BYD's bar's height, left the top {@code bydBand - bydBarPx} px of BYD's own bar showing above ours: a grey
     * strip over the picture's bottom rows (the owner's photo, 2026-12-16; 14 px at medium over the Seal's 90 px bar,
     * 29 at large). So ours covers BYD's bar whole again ({@code shownBand}, {@link #shownBand}), which hides none of
     * the view that BYD's bar doesn't, and reaches higher where the window manager says (display px, -1 for not read):
     * the top of BYD's bar's own frame ({@code bydTop}: taller than its inset on some head units) or the bottom of the
     * view's visible frame ({@code viewBottom}: a gap under the view). Our band's bottom edge is {@code bottom}. A
     * read below the band's top is not taken, nor a gap more than half of BYD's bar ({@code bydBarPx}) above it, nor
     * BYD's bar's frame more than its whole height: no frame nor gap is that tall. Nothing written to display 0.
     *
     * <p>lv2-cambar: BYD's bar's own frame, shown, may lie up to a whole bar above our band: laid out above our band
     * still in force, BYD's bar hidden by our policy when the view came up yet shown over it (the owner's photo,
     * 2026-12-19: BYD's bar over the view's bottom above an empty band). Ours then covers it whole, as it covers a parked
     * one. A bar our policy hides is never read ({@link #bydBarTop}: no surface shown), so none is reached for.
     */
    static int meetBand(int shownBand, int bottom, int bydTop, int viewBottom, int bydBarPx) {
        int band = Math.max(0, shownBand);
        int top = bottom - band;
        int bar = Math.max(0, bydBarPx);
        int reach = Math.min(reached(bydTop, top, bar), reached(viewBottom, top, bar / 2));
        return band + (top - reach);
    }

    /** Where a read edge {@code y} takes the band's top: up to it, when it lies above it by {@code most} px at most. */
    private static int reached(int y, int top, int most) {
        return y >= 0 && y < top && top - y <= Math.max(0, most) ? y : top;
    }

    /**
     * lv2-reverseband: the band over BYD's screen (shown, or the cover) for a launcher that lays its bar out to fill
     * whatever band it gets ({@link BarContract#VERSION_BAR_FIT}): from where the camera view's picture ends (the
     * bottom of its window's visible frame, {@code viewBottom}, display px, -1 unread) to the band's bottom edge
     * {@code bottom}, our bar laid out at that height as it is at home. lv2-reverseseam kept {@link #meetBand}'s band
     * but drew the bar at BYD's bar's height along its bottom, under a strip of our bare ground (BarState.fitPx): the
     * band the owner saw over the reverse view, white by day and black at night, though the view ended right at our
     * band's top (the Seal: BYD's bar and the view's bottom both at y=976). Now:
     * <ul>
     *   <li>the view ends at our band's top, or a little above it (a gap): {@link #meetBand}'s band, up to it;</li>
     *   <li>it reaches into our band: cut to its bottom, but never below the top of BYD's bar's own frame
     *       ({@code bydTop}, when read), which shows over the view anyway, so none of BYD's bar shows above ours; and
     *       never shorter than BYD's bar ({@code bydBarPx}) nor {@link #LEAST_SHARE} of the band;</li>
     *   <li>unread: {@link #meetBand}'s band (BYD's bar whole).</li>
     * </ul>
     * Nothing written to display 0.
     */
    static int viewBand(int shownBand, int bottom, int bydTop, int viewBottom, int bydBarPx) {
        int band = meetBand(shownBand, bottom, bydTop, viewBottom, bydBarPx);
        int top = bottom - band;
        if (band <= 0 || viewBottom <= top || viewBottom >= bottom) return band;
        int cut = viewBottom;
        if (bydTop >= 0 && bydTop < cut) cut = Math.max(bydTop, top);
        int least = Math.max(Math.max(0, bydBarPx), (int) Math.ceil(band * LEAST_SHARE));
        return Math.max(bottom - cut, Math.min(band, least));
    }

    /**
     * lv2-reverseband: the least share of its band a view reaching into it may leave our bar: the launcher fits its bar
     * into a band down to this share (BarFit.MIN); below it the band would be the auto-hide edge strip.
     */
    static final float LEAST_SHARE = 0.6f;

    /**
     * lv2-reverseseam: the top of BYD's own navigation bar's frame on display 0, from {@code dumpsys window
     * NavigationBar}: the first window titled so on display 0 with a surface the policy shows; -1 when there is none
     * (unread, hidden by our policy, gone).
     */
    static int bydBarTop(@Nullable String navigationDump) {
        if (navigationDump == null) return -1;
        for (TopDumps.Block b : TopDumps.blocks(navigationDump)) {
            if (!b.title.startsWith(NAVIGATION_BAR) || !b.onDisplay(0) || !b.shown()) continue;
            android.graphics.Rect f = b.frame();
            if (f != null && !TopDumps.empty(f)) return f.top;
        }
        return -1;
    }

    /**
     * lv2-reverseseam: the bottom of BYD's screen's own window on display 0 ({@code pkg}'s activity, from
     * {@code dumpsys window pkg}): its visible frame (Android 10's Frames lines), else its frame; -1 when there is none
     * shown.
     */
    static int viewBottom(@Nullable String viewDump, @Nullable String pkg) {
        if (viewDump == null || pkg == null) return -1;
        for (TopDumps.Block b : TopDumps.blocks(viewDump)) {
            if (!b.title.startsWith(pkg + "/") || !b.onDisplay(0) || !b.shown()) continue;
            android.graphics.Rect f = b.visibleFrame();
            if (f == null) f = b.frame();
            if (f != null && !TopDumps.empty(f)) return f.bottom;
        }
        return -1;
    }

    /** BYD's navigation bar window's title on Android 10, "NavigationBar" then the display ("NavigationBar0"). */
    static final String NAVIGATION_BAR = "NavigationBar";

    /**
     * lv2-reverse: where BYD's own bar shows in our band while BYD's screen holds the bar. BYD's writes wait then, so a
     * navigation bar parked under our band (or covered by it in cover mode) stays shown there: over the camera view's
     * bottom row, which lays out under the navigation bar (the view's theme has translucent bars). The band window
     * stays put over it and paints plain under the launcher's surface, while BYD's bar shows there or slides out
     * ({@link #NAV_OUT_MS}), and not once the view hides the navigation bar itself (full screen: its picture reaches
     * the bottom then). lv2-reverseshown: under our bar shown over it the paint is never seen (the bar's band is
     * opaque), only where the launcher draws nothing (its first frame to come, a new surface), and it is the whole
     * picture as the fallback cover. After the hold it stays up to {@link #AFTER_MS} longer, under our bar sliding back
     * in, or while BYD's bar slides out after the write the hold kept waiting, so BYD's bar never shows through. Pure:
     * the host feeds it BYD's bar, the visibility and the hold's end.
     */
    static final class Cover {
        /**
         * How long the cover may stay after the hold, our bar sliding back in over it (its slide takes 240 ms; the cover
         * is out of sight under our opaque band, so a slow launcher gets time to draw).
         */
        static final long AFTER_MS = 1_500L;
        /**
         * How long BYD's navigation bar may take to slide out once hidden, by the window in front or by our policy
         * (Android 10's animation: 300 ms on the emulator, over 350 ms while the camera view is still opening): the
         * cover stays over it meanwhile.
         */
        static final long NAV_OUT_MS = 600L;
        /** android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION. */
        static final int HIDE_NAVIGATION = 0x2;

        /** When the cover after the last hold ends (uptime ms), or -1 for none. */
        private long until = -1L;
        /** The window in front hides the navigation bar, since when (uptime ms); -1 while it shows it. */
        private long navHiddenSince = -1L;
        /** BYD's bar is shown inside our band (as last fed), and when it last left it (uptime ms, -1 for never). */
        private boolean bydInBand;
        private long bydLeftAt = -1L;

        /** BYD's bar as it is now: shown inside our band, or not (hidden by our policy, restored, no band). */
        void byd(boolean inBand, long now) {
            if (bydInBand && !inBand) bydLeftAt = now;
            bydInBand = inBand;
        }

        /** The system UI visibility as it changes: the window in front shows or hides the navigation bar. */
        void visibility(int sysUi, long now) {
            boolean hidden = (sysUi & HIDE_NAVIGATION) != 0;
            if (!hidden) {
                navHiddenSince = -1L;
            } else if (navHiddenSince < 0) {
                navHiddenSince = now;
            }
        }

        /** The hold just ended at {@code now}: the cover may stay a moment longer. */
        void holdEnded(long now) {
            until = now + AFTER_MS;
        }

        /** Nothing to linger for (the bar down, a new hold). */
        void cancel() {
            until = -1L;
        }

        /** When the cover after the hold ends, or -1. */
        long until() {
            return until;
        }

        /**
         * BYD's bar shows in our band now: there (or sliding out of it), and not hidden by the window in front.
         * lv2-reverseshown: during a hold this is what keeps our bar shown over BYD's screen ({@link #mode}).
         */
        boolean bydShows(long now) {
            boolean there = bydInBand || (bydLeftAt >= 0 && now - bydLeftAt < NAV_OUT_MS);
            boolean shown = navHiddenSince < 0 || now - navHiddenSince < NAV_OUT_MS;
            return there && shown;
        }

        /**
         * Whether the band window paints plain now: while BYD's bar shows in our band in the hold (lv2-reverseshown:
         * under our bar shown over it, or as the cover where the launcher can't draw ours), or within {@link #AFTER_MS}
         * after it (ours sliding back in, or still away over a full-screen app while BYD's bar slides out).
         */
        boolean wanted(boolean held, long now) {
            if (!bydShows(now)) return false;
            if (held) return true;
            return until >= 0 && now < until;
        }

        /** The next time {@link #wanted} may change by itself (a timer due), or -1 for none after {@code now}. */
        long nextChange(long now) {
            long next = -1L;
            long[] due = {until, navHiddenSince >= 0 ? navHiddenSince + NAV_OUT_MS : -1L,
                    !bydInBand && bydLeftAt >= 0 ? bydLeftAt + NAV_OUT_MS : -1L};
            for (long t : due) if (t > now && (next < 0 || t < next)) next = t;
            return next;
        }
    }

    /**
     * Whether the bar is held away, from the reasons as they come: held at once when one holds, let go
     * {@link #SETTLE_MS} after the last one ends, and kept without a gap when one comes back before that.
     */
    static final class Hold {
        private boolean held;
        private int reasons;
        /** When the last reason ended while held (uptime), or -1 while one holds or nothing is held. */
        private long clearedAt = -1L;
        private long since;

        /** Takes the reasons that hold at {@code now} (uptime ms); true when {@link #held} changed. */
        boolean update(int reasonsNow, long now) {
            reasons = reasonsNow;
            if (reasonsNow != 0) {
                clearedAt = -1L;
                if (held) return false;
                held = true;
                since = now;
                return true;
            }
            if (!held) return false;
            if (clearedAt < 0) clearedAt = now;
            if (now - clearedAt < SETTLE_MS) return false;
            held = false;
            clearedAt = -1L;
            return true;
        }

        boolean held() {
            return held;
        }

        /** The reasons last taken (0 while a held bar settles). */
        int reasons() {
            return reasons;
        }

        /** When the hold began (uptime ms); meaningful while held. */
        long since() {
            return since;
        }

        /** When a hold whose reasons have all ended lets go (uptime ms), or -1 while a reason holds or none is held. */
        long releaseAt() {
            return held && clearedAt >= 0 ? clearedAt + SETTLE_MS : -1L;
        }
    }
}
