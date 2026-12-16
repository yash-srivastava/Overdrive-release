package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.monitor.GearMonitor;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * After each R exit: one line at +10/+30/+60 s while BYD's camera view is still up, one when it closes (with the delay),
 * one when it was never seen; looks only in the minute after R, and the counts are OverDrive's actions since R.
 */
public class BydCameraViewTimelineTest {
    private static final String AVC = "com.byd.avc";
    private static final String LAUNCHER = "com.overdrive.launcher";
    private static final String MAPS = "com.google.android.apps.maps";
    private static final long T0 = 5_000_000L;
    private static final long WALL0 = 1_765_000_000_000L;

    private final List<String> lines = new ArrayList<>();
    private final List<long[]> logReads = new ArrayList<>();
    private double speed = 42.0;
    private final int[] counts = new int[BydCameraViewActions.COUNT];
    private BydCameraViewTimeline timeline;

    @Before
    public void setUp() {
        timeline = new BydCameraViewTimeline(new BydCameraViewTimeline.Out() {
            @Override
            public void line(String text) {
                lines.add(text);
            }

            @Override
            public double speedKmh() {
                return speed;
            }

            @Override
            public String bydLog(long sinceWallMs, long exitWallMs) {
                logReads.add(new long[]{sinceWallMs, exitWallMs});
                return "view created (-0.3 s), no AUTO_EXIT_PANO";
            }
        });
    }

    private BydCameraViewTimeline.Look look(String top, String panoStart) {
        BydCameraViewTimeline.Look l = new BydCameraViewTimeline.Look();
        l.topPkg = top;
        l.panoStart = panoStart;
        System.arraycopy(counts, 0, l.counts, 0, counts.length);
        return l;
    }

    private void gear(int g, long at, String top) {
        timeline.gear(g, T0 + at, WALL0 + at, look(top, top == null ? null : AVC.equals(top) ? "1" : "0"));
    }

    /** Looks on the timeline's own schedule up to {@code until} (ms after T0), with {@code top} on top. */
    private int lookUntil(long until, String top) {
        int looks = 0;
        for (long at = timeline.nextLookAt(); at >= 0 && at <= T0 + until; at = timeline.nextLookAt()) {
            timeline.look(at, WALL0 + (at - T0), look(top, AVC.equals(top) ? "1" : "0"));
            looks++;
        }
        return looks;
    }

    // ── It closes by itself ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void aViewThatClosesBySevenSecondsGetsOneLineWithTheDelayAndTheLooksStop() {
        gear(GearMonitor.GEAR_R, 0L, AVC);
        assertEquals("nothing is looked at during R", -1L, timeline.nextLookAt());
        counts[BydCameraViewActions.BAR_WRITES]++;
        gear(GearMonitor.GEAR_D, 4_000L, AVC);
        assertEquals("a look a second after R ends", T0 + 5_000L, timeline.nextLookAt());

        int looks = lookUntil(11_000L, AVC); // still up at +1 ... +7 s
        assertEquals(7, looks);
        timeline.look(T0 + 11_300L, WALL0 + 11_300L, look(LAUNCHER, "0"));

        assertEquals(1, lines.size());
        assertEquals("BYD camera view closed 7.3 s after R -> D at 42 km/h (top com.overdrive.launcher,"
                + " sys.byd.pano_start=0; BYD log since R: view created (-0.3 s), no AUTO_EXIT_PANO)"
                + " — since R: BYD-bar writes 1, AVC launches 0, view keys 0, camera opens 0", lines.get(0));
        assertEquals(-1L, timeline.nextLookAt());
        // BYD's log is read from 2 s before R was heard, its times relative to the R exit.
        assertEquals(WALL0 - BydCameraViewTimeline.LOG_LEAD_MS, logReads.get(0)[0]);
        assertEquals(WALL0 + 4_000L, logReads.get(0)[1]);
    }

    @Test
    public void inPTheViewMayBeGoneBeforeTheGearIsHeard() {
        gear(GearMonitor.GEAR_R, 0L, AVC);
        gear(GearMonitor.GEAR_P, 9_000L, LAUNCHER);
        assertEquals(1, lines.size());
        assertTrue(lines.get(0), lines.get(0).startsWith("BYD camera view closed 0.0 s after R -> P at 42 km/h"));
        assertEquals(-1L, timeline.nextLookAt());
    }

    // ── It stays up ──────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void aStuckViewIsLoggedAtTenThirtyAndSixtySecondsThenNothingIsLookedAt() {
        gear(GearMonitor.GEAR_R, 0L, AVC);
        counts[BydCameraViewActions.BAR_WRITES] += 2;
        counts[BydCameraViewActions.CAMERA_OPENS]++;
        gear(GearMonitor.GEAR_D, 0L, AVC);

        lookUntil(120_000L, AVC);

        assertEquals(3, lines.size());
        assertEquals("BYD camera view still up 10 s after R -> D at 42 km/h (top com.byd.avc, sys.byd.pano_start=1;"
                + " BYD log since R: view created (-0.3 s), no AUTO_EXIT_PANO) — since R: BYD-bar writes 2,"
                + " AVC launches 0, view keys 0, camera opens 1", lines.get(0));
        assertTrue(lines.get(1), lines.get(1).startsWith("BYD camera view still up 30 s after R -> D at 42 km/h"));
        assertTrue(lines.get(2), lines.get(2).startsWith("BYD camera view still up 60 s after R -> D at 42 km/h"));
        assertEquals("no looks after the minute", -1L, timeline.nextLookAt());
    }

    @Test
    public void theLinesCountOnlyWhatHappenedSinceR() {
        counts[BydCameraViewActions.AVC_LAUNCHES] = 5;
        counts[BydCameraViewActions.VIEW_KEYS] = 7;
        gear(GearMonitor.GEAR_R, 0L, AVC);
        counts[BydCameraViewActions.VIEW_KEYS]++;
        gear(GearMonitor.GEAR_D, 1_000L, AVC);
        lookUntil(11_000L, AVC);
        assertEquals(1, lines.size());
        assertTrue(lines.get(0), lines.get(0).endsWith(
                "— since R: BYD-bar writes 0, AVC launches 0, view keys 1, camera opens 0"));
    }

    @Test
    public void aLateLookLogsOnceWithTheTimeItReallyIs() {
        gear(GearMonitor.GEAR_R, 0L, AVC);
        gear(GearMonitor.GEAR_D, 0L, AVC);
        timeline.look(T0 + 35_000L, WALL0 + 35_000L, look(AVC, "1"));
        assertEquals(1, lines.size());
        assertTrue(lines.get(0), lines.get(0).startsWith("BYD camera view still up 35 s after R -> D"));
        assertEquals(T0 + 36_000L, timeline.nextLookAt());
    }

    @Test
    public void theGearNowIsNamedWhenItChangedSinceR() {
        gear(GearMonitor.GEAR_R, 0L, AVC);
        gear(GearMonitor.GEAR_D, 0L, AVC);
        lookUntil(20_000L, AVC);
        speed = 0.0;
        gear(GearMonitor.GEAR_P, 20_500L, AVC);
        lookUntil(31_000L, AVC);
        assertEquals(2, lines.size());
        assertTrue(lines.get(1), lines.get(1).startsWith("BYD camera view still up 30 s after R -> D (now P) at 0 km/h"));
    }

    @Test
    public void pastTheMinuteTheNextGearChangeSeesItGone() {
        gear(GearMonitor.GEAR_R, 0L, AVC);
        gear(GearMonitor.GEAR_D, 0L, AVC);
        lookUntil(120_000L, AVC);
        assertEquals(3, lines.size());
        gear(GearMonitor.GEAR_P, 300_000L, LAUNCHER);
        assertEquals(4, lines.size());
        assertTrue(lines.get(3), lines.get(3).startsWith(
                "BYD camera view closed by 300 s after R -> D (seen at the change to P) at 42 km/h"));
        gear(GearMonitor.GEAR_D, 400_000L, LAUNCHER);
        assertEquals("once per R exit", 4, lines.size());
    }

    // ── Never seen, unknown, and a new R ─────────────────────────────────────────────────────────────────────────

    @Test
    public void aViewNeverSeenSinceRIsSaidOnceAtTenSeconds() {
        gear(GearMonitor.GEAR_R, 0L, MAPS);
        gear(GearMonitor.GEAR_D, 3_000L, MAPS);
        lookUntil(70_000L, MAPS);
        assertEquals(1, lines.size());
        assertTrue(lines.get(0), lines.get(0).startsWith(
                "BYD camera view not seen since R (R -> D 10 s ago) at 42 km/h (top com.google.android.apps.maps"));
        assertEquals(-1L, timeline.nextLookAt());
    }

    @Test
    public void anUnreadableLookIsNeitherUpNorClosed() {
        gear(GearMonitor.GEAR_R, 0L, AVC);
        gear(GearMonitor.GEAR_D, 0L, AVC);
        timeline.look(T0 + 1_000L, WALL0 + 1_000L, look(null, null));
        assertEquals(0, lines.size());
        assertEquals(T0 + 2_000L, timeline.nextLookAt());
        // Unreadable tasks: BYD's own property stands in.
        assertEquals(BydCameraViewTimeline.UP, BydCameraViewTimeline.viewOf(look(null, "1")));
        assertEquals(BydCameraViewTimeline.DOWN, BydCameraViewTimeline.viewOf(look(null, "0")));
        assertEquals(BydCameraViewTimeline.UNKNOWN, BydCameraViewTimeline.viewOf(look(null, "")));
        // The task on top decides when it can be read.
        assertEquals(BydCameraViewTimeline.DOWN, BydCameraViewTimeline.viewOf(look(MAPS, "1")));
    }

    @Test
    public void aNewRCancelsTheLastOnesLooks() {
        gear(GearMonitor.GEAR_R, 0L, AVC);
        gear(GearMonitor.GEAR_D, 0L, AVC);
        lookUntil(3_000L, AVC);
        gear(GearMonitor.GEAR_R, 3_500L, AVC);
        assertEquals(-1L, timeline.nextLookAt());
        assertEquals(0, lines.size());
        timeline.look(T0 + 12_000L, WALL0 + 12_000L, look(AVC, "1"));
        assertEquals("nothing is said about R itself", 0, lines.size());
    }

    @Test
    public void nothingIsLookedAtWithoutAnRAndRepeatsAreIgnored() {
        gear(GearMonitor.GEAR_P, 0L, AVC);
        gear(GearMonitor.GEAR_D, 1_000L, AVC);
        gear(GearMonitor.GEAR_D, 2_000L, AVC);
        assertEquals(-1L, timeline.nextLookAt());
        gear(GearMonitor.GEAR_R, 3_000L, AVC);
        gear(GearMonitor.GEAR_R, 4_000L, AVC);
        assertEquals(-1L, timeline.nextLookAt());
        assertEquals(0, lines.size());
    }

    @Test
    public void anUnknownSpeedIsSaidSo() {
        speed = Double.NaN;
        gear(GearMonitor.GEAR_R, 0L, AVC);
        gear(GearMonitor.GEAR_D, 0L, AVC);
        lookUntil(10_000L, AVC);
        assertTrue(lines.get(0), lines.get(0).startsWith(
                "BYD camera view still up 10 s after R -> D at an unknown speed"));
    }
}
