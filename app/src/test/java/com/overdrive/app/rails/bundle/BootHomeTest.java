package com.overdrive.app.rails.bundle;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * lv2-boothome: after the head unit restarts, OverDrive Launcher is the home again when the owner chose it, and nothing
 * the owner chose since is undone.
 */
public class BootHomeTest {
    private static final String BYD_HOME = "com.android.launcher3";

    /** The usual case after a restart: BYD's own home (a system app) has HOME, the launcher is on and wanted. */
    private static BootHome.Look bydHasHome() {
        BootHome.Look l = new BootHome.Look();
        l.sinceStartMs = 400;
        l.wanted = true;
        l.ours = false;
        l.launcherOn = true;
        l.signerOk = true;
        l.aliasOn = true;
        l.homePackage = BYD_HOME;
        l.homeSystem = true;
        l.pickerInFront = false;
        l.restores = 0;
        return l;
    }

    @Test
    public void armsOnlyOnTheFirstStartOfANewBootWithTheLauncherWantedAndNotTaken() {
        assertTrue(BootHome.arm(true, 40_000, Boolean.TRUE, 0));
        assertFalse("a daemon restart in the same boot", BootHome.arm(false, 40_000, Boolean.TRUE, 0));
        assertFalse("never made the home", BootHome.arm(true, 40_000, null, 0));
        assertFalse("given back in OverDrive", BootHome.arm(true, 40_000, Boolean.FALSE, 0));
        assertFalse("seen taken before the restart: the notice was the owner's to answer",
                BootHome.arm(true, 40_000, Boolean.TRUE, 1_700_000_000_000L));
        assertFalse("core started long after the boot: the owner was using the head unit already",
                BootHome.arm(true, BootHome.RECENT_BOOT_MS + 1, Boolean.TRUE, 0));
    }

    @Test
    public void putsTheLauncherBackWhenBydsHomeOrNobodyHasIt() {
        assertEquals(BootHome.Step.RESTORE, BootHome.step(bydHasHome()));
        BootHome.Look nobody = bydHasHome();
        nobody.homePackage = null;
        nobody.homeSystem = false;
        assertEquals("Android would ask: the launcher's role was cleared", BootHome.Step.RESTORE, BootHome.step(nobody));
    }

    @Test
    public void leavesWhatTheOwnerChose() {
        BootHome.Look other = bydHasHome();
        other.homePackage = "com.example.home";
        other.homeSystem = false;
        assertEquals("another home the owner installed", BootHome.Step.LEAVE, BootHome.step(other));

        BootHome.Look picking = bydHasHome();
        picking.pickerInFront = true;
        assertEquals("Android's home picker on screen", BootHome.Step.LEAVE, BootHome.step(picking));

        BootHome.Look switchedOff = bydHasHome();
        switchedOff.aliasOn = false;
        assertEquals("the launcher's own Use as home is off", BootHome.Step.NOT_WANTED, BootHome.step(switchedOff));

        BootHome.Look notWanted = bydHasHome();
        notWanted.wanted = false;
        assertEquals(BootHome.Step.LEAVE, BootHome.step(notWanted));
    }

    @Test
    public void leavesALauncherThatIsOffOrNotOurs() {
        BootHome.Look off = bydHasHome();
        off.launcherOn = false;
        assertEquals(BootHome.Step.LEAVE, BootHome.step(off));
        BootHome.Look foreign = bydHasHome();
        foreign.signerOk = false;
        assertEquals(BootHome.Step.LEAVE, BootHome.step(foreign));
    }

    @Test
    public void triesAFewTimesInTheWindowThenGivesUp() {
        BootHome.Look l = bydHasHome();
        l.restores = BootHome.MAX_RESTORES - 1;
        assertEquals(BootHome.Step.RESTORE, BootHome.step(l));
        l.restores = BootHome.MAX_RESTORES;
        assertEquals("BYD's software keeps taking it: the notice offers it back", BootHome.Step.GIVE_UP, BootHome.step(l));
        BootHome.Look late = bydHasHome();
        late.sinceStartMs = BootHome.WINDOW_MS + 1;
        assertEquals("after the window the HOME watch's notice, as always", BootHome.Step.DONE, BootHome.step(late));
    }

    @Test
    public void oursIsWatchedUntilTheWindowEnds() {
        BootHome.Look l = bydHasHome();
        l.ours = true;
        l.homePackage = "com.overdrive.launcher";
        l.homeSystem = false;
        assertEquals(BootHome.Step.OURS, BootHome.step(l));
        l.sinceStartMs = BootHome.WINDOW_MS + 1;
        assertEquals(BootHome.Step.DONE, BootHome.step(l));
    }

    @Test
    public void theBarWaitsWhileTheRestoreRunsAndAfterItFails() {
        assertTrue(BootHome.holds(BootHome.LOOKING, true, false));
        assertTrue(BootHome.holds(BootHome.RESTORING, true, false));
        assertTrue("failed: never over BYD's home while ours is wanted", BootHome.holds(BootHome.FAILED, true, false));
        assertFalse("back as the home", BootHome.holds(BootHome.FAILED, true, true));
        assertFalse("the owner keeps the other home", BootHome.holds(BootHome.FAILED, false, false));
        assertFalse("the launcher is the home: the bar is up", BootHome.holds(BootHome.WATCHING, true, true));
        assertFalse(BootHome.holds(BootHome.NONE, true, false));
    }

    @Test
    public void homeIsPressedOnlyOverAHome() {
        Set<String> homes = new HashSet<>(Arrays.asList(BYD_HOME + "/com.android.launcher3.Launcher",
                "com.overdrive.launcher/com.overdrive.launcher.HomeAlias",
                "com.overdrive.launcher/com.overdrive.launcher.LauncherActivity",
                "com.android.settings/com.android.settings.FallbackHome"));
        assertTrue(BootHome.homeInFront(BYD_HOME, "com.android.launcher3.Launcher", homes));
        assertTrue("Android's chooser", BootHome.homeInFront("android", "com.android.internal.app.ResolverActivity", homes));
        assertFalse("BYD's own app opened from its home stays",
                BootHome.homeInFront(BYD_HOME, "com.android.launcher3.AllAppsActivity", homes));
        assertFalse("Settings the owner opened stays",
                BootHome.homeInFront("com.android.settings", "com.android.settings.Settings", homes));
        assertFalse("an app the owner opened stays", BootHome.homeInFront("com.example.navigation", "x.Main", homes));
        assertFalse(BootHome.homeInFront("com.overdrive.launcher", "com.overdrive.launcher.LauncherActivity", homes));
        assertFalse(BootHome.homeInFront(null, null, homes));
    }

    @Test
    public void pickers() {
        assertTrue(BootHome.picker("com.android.settings", false));
        assertTrue(BootHome.picker("com.android.permissioncontroller", false));
        assertFalse("Settings' boot-time home is no picker", BootHome.picker("com.android.settings", true));
        assertFalse(BootHome.picker(BYD_HOME, true));
        assertFalse(BootHome.picker(null, false));
    }

    @Test
    public void waitsOutAndroidsBootTimeHome() {
        BootHome.Look l = bydHasHome();
        l.homePackage = "com.android.settings";
        l.homeBootFallback = true;
        assertEquals("the head unit is still locked: nothing to restore yet", BootHome.Step.WAIT, BootHome.step(l));
    }

    // ── #home-key: the window without a restart, and our bar's Home ──────────────────────────────────────────────

    @Test
    public void opensAgainWhenTheCarWakesOrHomeIsPressedWithTheLauncherWanted() {
        assertTrue("the car woke, HOME not seen taken", BootHome.armAgain(Boolean.TRUE, 0, false));
        assertTrue("seen taken by BYD's own home while nobody was choosing (log DB2W8UKH: at ACC on)",
                BootHome.armAgain(Boolean.TRUE, 1_700_000_000_000L, true));
        assertFalse("taken by a home the owner picked, or another app", BootHome.armAgain(Boolean.TRUE, 1_700_000_000_000L, false));
        assertFalse("given back in OverDrive", BootHome.armAgain(Boolean.FALSE, 0, true));
        assertFalse("never made the home", BootHome.armAgain(null, 0, true));
    }

    @Test
    public void onlyBydsOwnGrabOrACrashIsUndoneWithoutTheOwner() {
        assertTrue("BYD's launcher brought back its best home", BootHome.takenRestorable(BYD_HOME, true, false));
        assertTrue("nobody: a crash cleared the launcher's default", BootHome.takenRestorable(null, false, false));
        assertFalse("picked in Android's home settings", BootHome.takenRestorable(BYD_HOME, true, true));
        assertFalse("another home the owner installed", BootHome.takenRestorable("com.example.home", false, false));
    }

    @Test
    public void barHomeOpensTheLauncherWhenAnotherHomeHasHome() {
        // The report: a car start, Media Center from the media widget, Home on our bar: BYD's home came up.
        assertTrue(BootHome.barHomeOpensLauncher(true, false, true, true, true, false));
        assertFalse("the launcher is the home: Android's HOME is right", BootHome.barHomeOpensLauncher(true, true, true, true, true, false));
        assertFalse("not wanted as the home: the owner's home", BootHome.barHomeOpensLauncher(false, false, true, true, true, false));
        assertFalse("the launcher is off", BootHome.barHomeOpensLauncher(true, false, false, true, true, false));
        assertFalse("not signed like OverDrive", BootHome.barHomeOpensLauncher(true, false, true, false, true, false));
        assertFalse("its own Use as home is off", BootHome.barHomeOpensLauncher(true, false, true, true, false, false));
        assertFalse("out of P where the car blocks apps (#2193): the head unit's home", BootHome.barHomeOpensLauncher(true, false, true, true, true, true));
    }

    @Test
    public void onlyARestartsWindowHoldsTheBar() {
        assertTrue(BootHome.holds(BootHome.LOOKING, true, false, true));
        assertFalse("the car woke with our bar up: it stays", BootHome.holds(BootHome.LOOKING, true, false, false));
        assertFalse(BootHome.holds(BootHome.RESTORING, true, false, false));
        assertFalse(BootHome.holds(BootHome.FAILED, true, false, false));
    }
}
