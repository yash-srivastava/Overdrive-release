package com.overdrive.app.rails.bundle;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.rails.bundle.HomeDrivingYield.Rules;
import com.overdrive.app.rails.bundle.HomeDrivingYield.Rules.Action;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/**
 * #2193: the launcher as the home gives way to the head unit's home while the car's block screen covers it, and comes
 * back in P; nothing happens for anything else the car blocks, or when the launcher is not the home.
 */
public class HomeDrivingYieldTest {
    private static final String LAUNCHER = "com.overdrive.launcher";
    private static final String STOCK = "com.byd.launcher/com.byd.launcher.Launcher";

    @Test
    public void recognisesOnlyTheCarServiceBlockScreen() {
        assertTrue(Rules.isBlockingScreen("com.android.systemui",
                "com.android.systemui.car.activity.ActivityBlockingActivity"));
        assertFalse(Rules.isBlockingScreen("com.android.systemui", "com.android.systemui.recents.RecentsActivity"));
        assertFalse(Rules.isBlockingScreen("com.byd.launcher", "com.android.systemui.car.activity.ActivityBlockingActivity"));
        assertFalse(Rules.isBlockingScreen(null, null));
    }

    @Test
    public void readsTheBlockedPackageFromTheBlockScreensExtrasOrTheTaskBehind() {
        // As CarPackageManagerService logs it on the BYD100F (#1002 evidence).
        assertEquals("com.overdrive.app", Rules.blockedPackage("com.overdrive.app/.ui.MainActivity", null, LAUNCHER));
        assertEquals(LAUNCHER, Rules.blockedPackage(null, "com.overdrive.launcher%2Fcom.overdrive.launcher.LauncherActivity",
                null));
        assertEquals(LAUNCHER, Rules.blockedPackage(null, null, LAUNCHER));
        assertEquals(LAUNCHER, Rules.blockedPackage("garbage", null, LAUNCHER));
        assertNull(Rules.blockedPackage(null, null, null));
    }

    @Test
    public void picksTheFirstSystemHomeAndNeverTheLauncher() {
        assertEquals(STOCK, Rules.chooseStockHome(Arrays.asList("com.overdrive.launcher/.LauncherActivity",
                "com.example.home/.Home", STOCK), "com.byd.launcher"::equals));
        assertNull("no system home: yielding would only be blocked too",
                Rules.chooseStockHome(Collections.singletonList("com.example.home/.Home"), p -> false));
    }

    @Test
    public void yieldsOnlyWhenTheBlockScreenCoversTheLauncherAsTheHome() {
        Rules r = new Rules();
        assertEquals("the main app blocked", Action.NONE, r.onBlocked("com.overdrive.app", true, STOCK, 0));
        assertEquals("some other app blocked", Action.NONE, r.onBlocked("com.example.video", true, STOCK, 0));
        assertEquals("the launcher, not the home (Exit goes to the car's home)", Action.NONE,
                r.onBlocked(LAUNCHER, false, STOCK, 0));
        assertEquals("no home the car allows", Action.NONE, r.onBlocked(LAUNCHER, true, null, 0));
        assertFalse(r.yielded());
        assertEquals(Action.YIELD, r.onBlocked(LAUNCHER, true, STOCK, 0));
        assertTrue(r.yielded());
    }

    @Test
    public void aYieldThatKeepsNotTakingStopsInsteadOfSpinning() {
        Rules r = new Rules();
        assertEquals(Action.YIELD, r.onBlocked(LAUNCHER, true, STOCK, 0));
        assertEquals(Action.YIELD, r.onBlocked(LAUNCHER, true, STOCK, 1_500));
        assertEquals(Action.YIELD, r.onBlocked(LAUNCHER, true, STOCK, 3_000));
        assertEquals(Action.GIVE_UP, r.onBlocked(LAUNCHER, true, STOCK, 4_500));
        assertEquals("said once", Action.NONE, r.onBlocked(LAUNCHER, true, STOCK, 6_000));
        // Home pressed again later in the drive: the window has passed, so it gives way again.
        assertEquals(Action.YIELD, r.onBlocked(LAUNCHER, true, STOCK, 30_000));
    }

    @Test
    public void comesBackInPOnlyWhenTheCarsHomeItBroughtIsStillOnScreen() {
        Rules r = new Rules();
        r.onBlocked(LAUNCHER, true, STOCK, 0);
        assertFalse("P did not hold", r.onParked(false, true, "com.byd.launcher"));
        assertTrue("still yielded after a P that did not hold", r.yielded());
        assertTrue(r.onParked(true, true, "com.byd.launcher"));
        assertFalse("once", r.onParked(true, true, "com.byd.launcher"));
    }

    @Test
    public void leavesAnAppTheOwnerOpenedOrAHomeTheyChoseSince() {
        Rules r = new Rules();
        r.onBlocked(LAUNCHER, true, STOCK, 0);
        assertFalse("maps in front", r.onParked(true, true, "com.example.maps"));
        assertFalse("episode over", r.yielded());

        r.onBlocked(LAUNCHER, true, STOCK, 100_000);
        assertFalse("the launcher is no longer the home", r.onParked(true, false, "com.byd.launcher"));
    }

    @Test
    public void neverPressesHomeInPWithoutHavingYielded() {
        Rules r = new Rules();
        assertFalse(r.onParked(true, true, "com.byd.launcher"));
        r.onBlocked("com.overdrive.app", true, STOCK, 0);
        assertFalse(r.onParked(true, true, "com.byd.launcher"));
    }

    @Test
    public void appsAreBlockedOnlyOutOfPOnAHeadUnitWithTheBlockScreen() {
        int p = 1;
        int d = 4;
        assertTrue(Rules.blocksApps(Boolean.TRUE, d, p));
        assertFalse("in P", Rules.blocksApps(Boolean.TRUE, p, p));
        assertFalse("gear not known yet", Rules.blocksApps(Boolean.TRUE, -1, p));
        assertFalse("no block screen (DiLink 3)", Rules.blocksApps(Boolean.FALSE, d, p));
        assertFalse("not looked at yet", Rules.blocksApps(null, d, p));
    }
}
