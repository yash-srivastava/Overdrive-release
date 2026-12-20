package com.overdrive.app.rails.bundle;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.pm.PackageManager;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * A hidden Service Mode visit and OverDrive Launcher: HOME goes to BYD's home and the launcher's entries go off for the
 * visit, with homeWanted kept, and everything comes back as it was after it, from a file that outlives a daemon
 * restart. The decisions run here against a fake head unit; the bundle's own HOME re-asserts, which need Android, are
 * checked in its source: each asks about the visit before its first effect.
 */
public class LauncherVisitSuspendTest {
    private static final String LAUNCHER_HOME = LauncherVisit.HOME_ALIAS;
    private static final String BYD_HOME = "com.byd.launcher/com.byd.launcher.Launcher";
    private static final String BYD = "com.byd.launcher";
    private static final int DEFAULT = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
    private static final int ENABLED = PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    private static final int DISABLED = PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
    private static final String BUNDLE = "app/src/main/java/com/overdrive/app/rails/bundle/LauncherBundle.java";
    private static final String YIELD = "app/src/main/java/com/overdrive/app/rails/bundle/HomeDrivingYield.java";
    private static final String BAR_HOST = "app/src/main/java/com/overdrive/app/rails/bar/BarHost.java";
    private static final String BAR_TOP = "app/src/main/java/com/overdrive/app/rails/bar/BarTop.java";
    private static final String RECEIVER = "app/src/main/java/com/overdrive/app/rails/bundle/HomeActionReceiver.kt";
    private static final String RECOVERY = "app/src/main/java/com/overdrive/app/rails/bundle/HomeRecoveryActivity.kt";

    /** A head unit with the launcher as the home, on screen, wanted as the home; BYD's home installed. */
    static final class Car implements LauncherVisit.Env {
        final File file;
        boolean installed = true;
        boolean ours = true;
        boolean on = true;
        Boolean homeWanted = Boolean.TRUE;
        String home = LAUNCHER_HOME;
        String stock = BYD_HOME;
        /** The launcher's HOME alias: on (the owner made it the home). */
        int homeEntry = ENABLED;
        /** Its drawer icon: never touched, so DEFAULT, which is on as the manifest ships it. */
        int icon = DEFAULT;
        /** The launcher knows setIconEntry (an older one answers null). */
        boolean iconMethod = true;
        boolean providerAnswers = true;
        /** The icon's method answers (false: it fails while the HOME entry's still answers). */
        boolean iconAnswers = true;
        boolean launcherInFront = true;
        boolean homeInFront;
        boolean driving;
        Boolean hiddenInConfig = Boolean.FALSE;
        /** Android refuses this many tries at making the launcher the home. */
        int homeRefusals;
        /** The bars' hold: its reason, null when released. */
        String bars;
        /** Every change made to the head unit, in order. */
        final List<String> changes = new ArrayList<>();
        final List<String> journal = new ArrayList<>();
        /** The snapshot was on file before the first change. */
        Boolean fileBeforeFirstChange;
        /** The monotonic clock, ms. */
        long clock = 1_000_000L;
        /** Reads of the launcher's entries (each a content call on the head unit). */
        int entryReads;

        Car(File file) {
            this.file = file;
        }

        @Override public long elapsedMs() { return clock; }

        private void change(String what) {
            if (fileBeforeFirstChange == null) fileBeforeFirstChange = file.isFile();
            changes.add(what);
        }

        @Override public boolean installed() { return installed; }
        @Override public boolean ours() { return ours; }
        @Override public boolean on() { return installed && on; }
        @Override public Boolean homeWanted() { return homeWanted; }
        @Override public String home() { return home; }
        @Override public String stockHome() { return stock; }
        // Through the launcher's provider: a launcher that is off (or not installed) has none to answer.
        @Override public int homeEntryState() { entryReads++; return on() ? homeEntry : -1; }
        @Override public int iconEntryState() { entryReads++; return on() ? icon : -1; }
        @Override public boolean launcherInFront() { return launcherInFront; }
        @Override public boolean homeInFront() { return homeInFront; }
        @Override public boolean driving() { return driving; }
        @Override public Boolean hiddenInConfig() { return hiddenInConfig; }

        @Override
        public String setHome(String component) throws Exception {
            change("setHome " + component);
            if (homeRefusals > 0 && component.startsWith("com.overdrive.launcher/")) {
                homeRefusals--;
                throw new IllegalStateException("role: refused; set-home-activity: exit 255");
            }
            home = component;
            return "role";
        }

        @Override
        public boolean awaitHome(boolean launcher) {
            return launcher == (home != null && home.startsWith("com.overdrive.launcher/"));
        }

        @Override
        public ShellCmd.Result entry(String method, String arg) {
            change(method + " " + arg);
            if (!providerAnswers || !iconAnswers && LauncherVisit.SET_ICON_ENTRY.equals(method)) {
                return new ShellCmd.Result(1, "Error while accessing provider", false);
            }
            boolean wantOn = "on".equals(arg);
            if (LauncherVisit.SET_HOME_ENTRY.equals(method)) {
                homeEntry = wantOn ? ENABLED : DISABLED;
                return new ShellCmd.Result(0, "Result: Bundle[{on=" + wantOn + "}]\n", false);
            }
            if (LauncherVisit.SET_ICON_ENTRY.equals(method) && iconMethod) {
                // As the launcher does it: on goes back to DEFAULT, so a visit leaves no setting behind.
                icon = wantOn ? DEFAULT : DISABLED;
                return new ShellCmd.Result(0, "Result: Bundle[{on=" + wantOn + "}]\n", false);
            }
            return new ShellCmd.Result(0, "Result: null\n", false);
        }

        @Override
        public ShellCmd.Result pressHome() {
            change("pressHome");
            launcherInFront = home != null && home.startsWith("com.overdrive.launcher/");
            homeInFront = !launcherInFront;
            return new ShellCmd.Result(0, "Starting: Intent { act=android.intent.action.MAIN }\n", false);
        }

        @Override
        public void homeAtPark(String stockHome) {
            change("homeAtPark " + stockHome);
        }

        @Override
        public void holdBars(String reason) {
            bars = reason;
        }

        @Override
        public void clearNotice() {
            change("clearNotice");
        }

        @Override
        public void journal(String event, String detail) {
            journal.add(event + ": " + detail);
        }
    }

    /**
     * A head unit whose system user runs headless: core runs in user 0, the driver in user 13, and the launcher's
     * entries and HOME that count are the driver's. Every change goes to the driver's user, as the bundle makes them.
     * {@link #readsInCoresUser}: the entries read in core's own user instead (an in-process read there), where the
     * launcher was never touched.
     */
    static final class TwoUsers implements LauncherVisit.Env {
        // User 0, core's own: BYD's home has HOME, the launcher's entries are as shipped.
        String coresHome = BYD_HOME;
        int coresHomeEntry = DEFAULT;
        int coresIcon = DEFAULT;
        // User 13, the driver's: the launcher is the home, its HOME entry on, its icon untouched.
        String home = LAUNCHER_HOME;
        int homeEntry = ENABLED;
        int icon = DEFAULT;
        boolean readsInCoresUser;
        /** The launcher is on in the driver's user (core turns it off for that user only; user 0's copy stays on). */
        boolean driversOn = true;
        String bars;
        final List<String> changes = new ArrayList<>();

        @Override public boolean installed() { return true; }
        @Override public boolean ours() { return true; }
        /** As the bundle reads it now: in the driver's user. */
        @Override public boolean on() { return driversOn; }
        @Override public Boolean homeWanted() { return Boolean.TRUE; }
        /** The driver's HOME role holder. */
        @Override public String home() { return home; }
        @Override public String stockHome() { return BYD_HOME; }
        @Override public int homeEntryState() {
            if (readsInCoresUser) return coresHomeEntry;
            return driversOn ? answer(homeEntry, false) : -1;
        }
        @Override public int iconEntryState() {
            if (readsInCoresUser) return coresIcon;
            return driversOn ? answer(icon, true) : -1;
        }
        @Override public long elapsedMs() { return 1_000_000L; }
        @Override public boolean launcherInFront() { return false; }
        @Override public boolean homeInFront() { return true; }
        @Override public boolean driving() { return false; }
        @Override public Boolean hiddenInConfig() { return Boolean.FALSE; }
        @Override public boolean awaitHome(boolean launcher) { return launcher == LauncherVisit.isLauncher(home); }
        @Override public void homeAtPark(String stockHome) { changes.add("homeAtPark"); }
        @Override public void holdBars(String reason) { bars = reason; }
        @Override public void clearNotice() { }
        @Override public void journal(String event, String detail) { }

        /** The launcher's provider in the driver's user: on or off, read back there. */
        private static int answer(int state, boolean shipsOn) {
            return LauncherVisit.entryOn(state, shipsOn) ? ENABLED : DISABLED;
        }

        @Override
        public String setHome(String component) {
            changes.add("setHome " + component);
            home = component;
            return "role";
        }

        @Override
        public ShellCmd.Result entry(String method, String arg) {
            changes.add(method + " " + arg);
            // A launcher that is off in the driver's user has no provider there to answer.
            if (!driversOn) return new ShellCmd.Result(1, "Error while accessing provider", false);
            boolean wantOn = "on".equals(arg);
            if (LauncherVisit.SET_HOME_ENTRY.equals(method)) homeEntry = wantOn ? ENABLED : DISABLED;
            else icon = wantOn ? DEFAULT : DISABLED;
            return new ShellCmd.Result(0, "Result: Bundle[{on=" + wantOn + "}]\n", false);
        }

        @Override
        public ShellCmd.Result pressHome() {
            changes.add("pressHome");
            return new ShellCmd.Result(0, "", false);
        }
    }

    private Path dir;
    private File file;
    private Car car;

    @Before
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("launcher-visit");
        file = new File(dir.toFile(), LauncherVisit.FILE_NAME);
        car = new Car(file);
    }

    @After
    public void tearDown() {
        File[] left = dir.toFile().listFiles();
        if (left != null) for (File f : left) //noinspection ResultOfMethodCallIgnored
            f.delete();
        //noinspection ResultOfMethodCallIgnored
        dir.toFile().delete();
    }

    private LauncherVisit visit() {
        return new LauncherVisit(file, car);
    }

    private JSONObject saved() throws Exception {
        return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void suspendKeepsHomeWanted() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertTrue(saved().getBoolean("homeWanted"));
        // With the HOME entry off, the bundle's HOME watch would take it as the owner's "Use as home" off and clear
        // homeWanted: it holds still while the visit mutes it, before that branch.
        assertTrue(v.mutes());
        String watch = body(read(BUNDLE), "private boolean watchHomeNow(Context ctx) {");
        assertOrdered(watch, "if (visit.active()) {", "visit.tick();", "if (visit.mutes()) {", "return false;",
                "setHomeWanted(false, \"the launcher's own Use as home is off\");");
        assertFalse("the visit's side of the bundle never writes it either",
                body(read(BUNDLE), "private final class VisitEnv implements LauncherVisit.Env {")
                        .contains("setHomeWanted("));
        v.onVisit(false, false);
        assertEquals(LAUNCHER_HOME, car.home);
    }

    @Test
    public void suspendHandsHomeToStock() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertEquals(BYD_HOME, car.home);
        assertEquals(Arrays.asList("clearNotice", "setHome " + BYD_HOME, "setHomeEntry off", "setIconEntry off",
                "pressHome"), car.changes);
        assertTrue("what was there is on file before anything changes", car.fileBeforeFirstChange);
        assertFalse("BYD's home brought forward over the launcher", car.launcherInFront);
        assertEquals(DISABLED, car.homeEntry);
        assertEquals(DISABLED, car.icon);
        JSONObject s = saved();
        assertEquals(LAUNCHER_HOME, s.getString("home"));
        assertTrue(s.getBoolean("homeEntryOn"));
        assertTrue(s.getBoolean("iconOn"));
        assertFalse(s.getBoolean("ended"));
        // The same word again (Service Mode's ticks, a second dispatch): nothing more to do.
        car.changes.clear();
        v.onVisit(true, false);
        v.tick();
        assertEquals(Collections.emptyList(), car.changes);
    }

    @Test
    public void resumeRestoresAliasesAndHome() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        car.changes.clear();
        v.onVisit(false, false);
        assertEquals(Arrays.asList("setHomeEntry on", "setIconEntry on", "setHome " + LAUNCHER_HOME, "pressHome"),
                car.changes);
        assertEquals(LAUNCHER_HOME, car.home);
        assertTrue("the launcher in front again (in P)", car.launcherInFront);
        assertEquals(ENABLED, car.homeEntry);
        assertEquals(DEFAULT, car.icon);
        assertFalse("the file goes once all is back", file.exists());
        assertNull("the bars come back last", car.bars);
        assertFalse(v.mutes());
        assertFalse(v.active());
    }

    @Test
    public void resumeOutOfParkDefersHomeUntilPark() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        car.changes.clear();
        car.driving = true;
        v.onVisit(false, false);
        assertEquals("HOME is the launcher's again (nothing on screen moves)", LAUNCHER_HOME, car.home);
        assertFalse("out of P Home is never pressed: the car's block screen would cover the launcher",
                car.changes.contains("pressHome"));
        assertEquals("homeAtPark " + BYD_HOME, car.changes.get(car.changes.size() - 1));
        assertFalse(file.exists());
        // HomeDrivingYield takes it from there: in P, with BYD's home still in front, Home is pressed once.
        HomeDrivingYield.Rules rules = new HomeDrivingYield.Rules();
        rules.handedBack(HomeDrivingYield.Rules.packageOf(BYD_HOME));
        assertFalse("a P that didn't hold", rules.onParked(false, true, BYD));
        assertTrue(rules.onParked(true, true, BYD));
        assertFalse("once", rules.onParked(true, true, BYD));
        rules.handedBack(BYD);
        assertFalse("an app opened meanwhile stays in front", rules.onParked(true, true, "com.example.maps"));
        // The bundle hands it over on the yield's own worker, which reads the gear edges.
        String atPark = body(read(YIELD),
                "static void homeAtPark(@Nullable Context core, @Nullable String stockHome) {");
        assertTrue(atPark.contains("rules.handedBack("));
        assertTrue(atPark.contains("schedule("));
    }

    @Test
    public void notInstalledNoop() throws Exception {
        car.installed = false;
        car.home = BYD_HOME;
        car.launcherInFront = false;
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertEquals("nothing of the launcher to hand over", Collections.emptyList(), car.changes);
        assertFalse("nothing recorded", file.exists());
        assertEquals(BYD_HOME, car.home);
        assertEquals("core's bars are held all the same (no launcher draws them: harmless)",
                LauncherVisit.BAR_REASON, car.bars);
        v.onVisit(false, false);
        assertEquals(Collections.emptyList(), car.changes);
        assertNull(car.bars);
        assertFalse(v.active());

        // A launcher not signed like OverDrive is never core's to touch.
        car.installed = true;
        car.ours = false;
        LauncherVisit foreign = visit();
        foreign.onVisit(true, false);
        foreign.onVisit(false, false);
        assertEquals(Collections.emptyList(), car.changes);
        assertFalse(file.exists());
    }

    @Test
    public void oldLauncherWithoutIconMethodTolerated() throws Exception {
        car.iconMethod = false;
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertEquals("HOME goes all the same", BYD_HOME, car.home);
        assertEquals(DISABLED, car.homeEntry);
        assertEquals("its icon stays: it can't be turned off", DEFAULT, car.icon);
        assertFalse(saved().getBoolean("iconMethod"));
        car.changes.clear();
        v.tick();
        assertFalse("not asked again every round", car.changes.contains("setIconEntry off"));
        v.onVisit(false, false);
        assertEquals(Arrays.asList("setHomeEntry on", "setHome " + LAUNCHER_HOME), car.changes.subList(0, 2));
        assertFalse(car.changes.contains("setIconEntry on"));
        assertFalse(file.exists());
        assertNull(car.bars);
    }

    @Test
    public void untouchedIconIsRestoredOn() throws Exception {
        assertEquals(DEFAULT, car.icon);
        assertTrue("an untouched icon (DEFAULT) is on, as the manifest ships it", LauncherVisit.entryOn(DEFAULT, true));
        assertFalse("the HOME entry ships off", LauncherVisit.entryOn(DEFAULT, false));
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertTrue("recorded on, not as 'not ENABLED'", saved().getBoolean("iconOn"));
        assertEquals(DISABLED, car.icon);
        v.onVisit(false, false);
        assertTrue(car.changes.contains("setIconEntry on"));
        assertEquals("back to DEFAULT: no setting left behind", DEFAULT, car.icon);
        assertTrue(LauncherVisit.entryOn(car.icon, true));
    }

    @Test
    public void barHeldWhileHidden() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertEquals(LauncherVisit.BAR_REASON, car.bars);
        // The entries can't come back yet (the launcher's provider doesn't answer): core's bar opens the launcher
        // through its icon, so the bars stay held, and the next round tries again.
        car.providerAnswers = false;
        v.onVisit(false, false);
        assertEquals(LauncherVisit.BAR_REASON, car.bars);
        assertTrue(v.mutes());
        assertTrue(file.exists());
        car.providerAnswers = true;
        v.tick();
        assertNull(car.bars);
        assertEquals(DEFAULT, car.icon);
        assertFalse(file.exists());

        // The bundle holds both of core's bars under one name; the bar host holds the top band too.
        String env = body(read(BUNDLE), "private final class VisitEnv implements LauncherVisit.Env {");
        assertTrue(env.contains("holdBars(reason);"));
        String hold = body(read(BUNDLE), "private static void holdBars(@Nullable String reason) {");
        assertTrue(hold.contains("BarHost.setHold(VISIT_HOLD, reason);"));
        assertTrue(hold.contains("BarHost.setTopHold(VISIT_HOLD, reason);"));
        assertTrue(read(BUNDLE).contains("static final String VISIT_HOLD = \"service_visit\";"));
        String host = read(BAR_HOST);
        assertOrdered(body(host, "public static void setTopHold(@NonNull String name, @Nullable String reason) {"),
                "TOP_HOLDS.remove(name)", "TOP_HOLDS.put(name, reason)", "h.state.post(h::topHoldChanged);");
        assertTrue(body(host, "private void topHoldChanged() {").contains("barTop.setHeld(!TOP_HOLDS.isEmpty());"));
        assertOrdered(body(host, "private void init() {"), "barTop = new BarTop(topPlatform);",
                "barTop.setHeld(!TOP_HOLDS.isEmpty());");
        assertTrue(body(read(BAR_TOP), "private boolean on() {").contains("(enabled || debugCover) && !held"));
    }

    @Test
    public void reassertMutedWhileSuspended() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertTrue(v.mutes());
        assertTrue("the bundle's requests wait too", v.refuses());
        String src = read(BUNDLE);
        // The restore windows (ACC on, a Home press on the bar, P after the yield) and the boot-time look.
        assertOrdered(body(src, "private void armWindow(String when, long firstLookMs) {"),
                "if (visit.mutes()) {", "return;", "setBootPhase(BootHome.LOOKING, null);");
        assertOrdered(body(src, "private void bootLook() {"), "if (visit.mutes()) {", "return;",
                "restoreAtBoot(ctx, who);");
        assertTrue(body(src, "private LauncherBundle(Supplier<Context> contexts) {")
                .contains("bootArmed = !visit.mutes() && BootHome.arm("));
        // The "home taken" watch and its notices.
        assertOrdered(body(src, "private boolean watchHomeNow(Context ctx) {"), "if (visit.mutes()) {",
                "return false;", "journal.write(\"home-taken\"", "notice(want, takenAt > 0 ? takenBy : null);");
        assertOrdered(body(src, "private void notice(int which, String pkg) {"), "visit.mutes()",
                "RailsHost.callApp(");
        // Our bar's Home press, and the bundle's requests (which would move HOME or the entries under the visit).
        assertOrdered(body(src, "public static String homeKeyTarget() {"), "visit.mutes()",
                "BootHome.barHomeOpensLauncher(");
        assertOrdered(body(src, "private void act(int action, IBundleListener listener) {"), "visit.refuses()",
                "return;", "switch (action) {");

        // What the visit keeps, it keeps: HOME given back to the launcher meanwhile goes to BYD's home again.
        car.home = LAUNCHER_HOME;
        car.homeEntry = ENABLED;
        car.changes.clear();
        v.tick();
        assertEquals(BYD_HOME, car.home);
        assertEquals(DISABLED, car.homeEntry);
        v.onVisit(false, false);
        assertFalse(v.mutes());
        assertFalse(v.refuses());
    }

    @Test
    public void stateFileSurvivesRestart() throws Exception {
        LauncherVisit first = visit();
        first.onVisit(true, false);
        assertTrue(file.exists());
        // Core restarts mid-visit (a reboot, an update of the daemon): a new instance, no holds yet.
        car.bars = null;
        car.changes.clear();
        LauncherVisit second = visit();
        assertTrue("hidden from the start, before Service Mode says anything", second.mutes());
        assertEquals(LauncherVisit.BAR_REASON, car.bars);
        // Service Mode's first word still says hidden: what is on file is how it was before the visit, kept.
        second.onVisit(true, true);
        JSONObject s = saved();
        assertTrue(s.getBoolean("homeEntryOn"));
        assertTrue(s.getBoolean("iconOn"));
        assertEquals(LAUNCHER_HOME, s.getString("home"));
        assertEquals(Collections.emptyList(), car.changes);
        second.onVisit(false, false);
        assertEquals(Arrays.asList("setHomeEntry on", "setIconEntry on", "setHome " + LAUNCHER_HOME),
                car.changes.subList(0, 3));
        assertEquals(LAUNCHER_HOME, car.home);
        assertFalse(file.exists());
        assertNull(car.bars);
    }

    @Test
    public void restartMidVisitWaitsForServiceModeBeforePuttingBack() throws Exception {
        visit().onVisit(true, false);
        car.changes.clear();
        LauncherVisit restarted = visit();
        // The participant's first call came before Service Mode had read its state: "not hidden" then is no end.
        car.hiddenInConfig = Boolean.TRUE;
        restarted.onVisit(false, true);
        assertTrue(restarted.mutes());
        assertTrue(restarted.unconfirmed());
        car.hiddenInConfig = null;
        restarted.recheck();
        assertTrue("an unreadable state is no end either", restarted.mutes());
        assertEquals(Collections.emptyList(), car.changes);
        car.hiddenInConfig = Boolean.FALSE;
        restarted.recheck();
        assertFalse(restarted.unconfirmed());
        assertEquals(LAUNCHER_HOME, car.home);
        assertEquals(DEFAULT, car.icon);
        assertFalse(file.exists());

        // An end while core was down: the first call and the saved state agree, so it is put back at once.
        car.hiddenInConfig = Boolean.FALSE;
        visit().onVisit(true, false);
        LauncherVisit after = visit();
        after.onVisit(false, true);
        assertFalse(after.mutes());
        assertFalse(file.exists());
        // The bundle re-checks such an end on its own thread until Service Mode's state says.
        String src = read(BUNDLE);
        assertOrdered(body(src, "private void afterVisitStep(boolean mutedBefore) {"), "visit.unconfirmed()",
                "handler.postDelayed(visitRecheckTask, VISIT_RECHECK_MS);");
    }

    @Test
    public void launcherOffAtTheEndGetsItsEntriesBackWhenOn() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        car.changes.clear();
        car.on = false; // turned off meanwhile: its provider can't answer
        v.onVisit(false, false);
        assertFalse("nothing to watch for with the launcher off", v.mutes());
        assertNull("no bar without the launcher", car.bars);
        assertTrue(file.exists());
        assertEquals(Collections.emptyList(), car.changes);
        // On again, but its provider doesn't answer yet: the bars are held again while the icon is off.
        car.on = true;
        car.providerAnswers = false;
        v.tick();
        assertEquals(LauncherVisit.BAR_REASON, car.bars);
        assertTrue(v.mutes());
        car.changes.clear();
        car.providerAnswers = true;
        v.tick();
        assertEquals(Arrays.asList("setHomeEntry on", "setIconEntry on"), car.changes);
        assertEquals("HOME was the owner's to give again once the launcher was off", BYD_HOME, car.home);
        assertNull(car.bars);
        assertFalse(file.exists());
        assertFalse(v.active());
    }

    @Test
    public void homeNotOursBeforeTheVisitStaysAsItWas() throws Exception {
        // BYD's home had taken HOME before the visit (its notice offered the launcher back): left to the owner.
        car.home = BYD_HOME;
        car.launcherInFront = false;
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertFalse(car.changes.contains("setHome " + BYD_HOME));
        v.onVisit(false, false);
        assertFalse(car.changes.contains("setHome " + LAUNCHER_HOME));
        assertEquals(BYD_HOME, car.home);
        assertEquals(ENABLED, car.homeEntry);
    }

    @Test
    public void noOtherHomeKeepsTheLauncherTheHome() throws Exception {
        car.stock = null;
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertEquals("never left without a home", LAUNCHER_HOME, car.home);
        assertEquals(ENABLED, car.homeEntry);
        assertEquals(DISABLED, car.icon);
        v.onVisit(false, false);
        assertEquals(DEFAULT, car.icon);
        assertFalse(file.exists());
    }

    @Test
    public void visitHomeStatusFollowsTheVisit() throws Exception {
        LauncherVisit v = visit();
        assertEquals(LauncherVisit.HOME_NONE, v.homeCode(Boolean.FALSE));
        // HOME handed to BYD's home for the visit.
        v.onVisit(true, false);
        assertEquals(LauncherVisit.HOME_HANDED, v.homeCode(Boolean.TRUE));
        // HOME still reads as the launcher's (Android hasn't confirmed the move): handing it over, retried.
        assertEquals(LauncherVisit.HOME_HANDING, v.homeCode(Boolean.FALSE));
        assertEquals("who has HOME can't be told", LauncherVisit.HOME_NONE, v.homeCode(null));
        // The end, with the launcher's provider not answering yet: restoring until it does.
        car.providerAnswers = false;
        v.onVisit(false, false);
        assertEquals(LauncherVisit.HOME_RESTORING, v.homeCode(Boolean.TRUE));
        car.providerAnswers = true;
        v.tick();
        assertFalse(v.active());
        assertEquals("all back", LauncherVisit.HOME_NONE, v.homeCode(Boolean.FALSE));

        // No other home on this car: the launcher stays the home for the visit, and says so.
        car.stock = null;
        LauncherVisit kept = visit();
        kept.onVisit(true, false);
        assertEquals(LAUNCHER_HOME, car.home);
        assertEquals(LauncherVisit.HOME_KEPT, kept.homeCode(Boolean.FALSE));
        kept.onVisit(false, false);
        assertEquals(LauncherVisit.HOME_NONE, kept.homeCode(Boolean.FALSE));

        // The launcher turned off before the end: its entries wait for it to be on again.
        car.stock = BYD_HOME;
        LauncherVisit off = visit();
        off.onVisit(true, false);
        car.on = false;
        off.onVisit(false, false);
        assertEquals(LauncherVisit.HOME_DEFERRED, off.homeCode(Boolean.TRUE));

        // The rule itself, and the codes LauncherBundle.visitHomeStatus hands Service Mode's status.
        assertEquals(LauncherVisit.HOME_KEPT, LauncherVisit.homeCode(LauncherVisit.SUSPENDED, true, Boolean.TRUE));
        assertEquals(LauncherVisit.HOME_NONE, LauncherVisit.homeCode(LauncherVisit.NONE, true, Boolean.FALSE));
        assertEquals(LauncherVisit.HOME_RESTORING,
                LauncherVisit.homeCode(LauncherVisit.RESTORING, false, Boolean.FALSE));
        assertEquals(LauncherVisit.HOME_DEFERRED, LauncherVisit.homeCode(LauncherVisit.DEFERRED, false, null));
        assertEquals(Arrays.asList("none", "handing", "handed", "kept", "restoring", "deferred"), Arrays.asList(
                LauncherBundle.VisitHome.NONE, LauncherBundle.VisitHome.HANDING, LauncherBundle.VisitHome.HANDED,
                LauncherBundle.VisitHome.KEPT, LauncherBundle.VisitHome.RESTORING, LauncherBundle.VisitHome.DEFERRED));
        // Who has HOME in the visit's user, as the visit moves it there.
        String accessor = body(read(BUNDLE), "public static VisitHome visitHomeStatus() {");
        assertOrdered(accessor, "HomeRole.current(ctx, userId())",
                "stockHome = !LauncherVisit.isLauncher(home);", "b.visit.homeCode(stockHome)");
    }

    @Test
    public void endPutsTheIconBackInTheDriversUser() throws Exception {
        // The entries read in core's own user (user 0), where the launcher's icon is on throughout, while the visit
        // turns it off in the driver's (user 13): End must still turn it on there, or it stays off for good.
        TwoUsers head = new TwoUsers();
        head.readsInCoresUser = true;
        LauncherVisit v = new LauncherVisit(file, head);
        v.onVisit(true, false);
        assertEquals("the visit hides it in the driver's user", DISABLED, head.icon);
        v.onVisit(false, false);
        assertEquals("and End puts it back there", DEFAULT, head.icon);
        assertTrue(head.changes.contains("setIconEntry on"));
        assertEquals(DEFAULT, head.coresIcon);
        assertFalse(file.exists());
        assertNull(head.bars);
    }

    @Test
    public void startHandsHomeToStockInTheDriversUser() throws Exception {
        // The driver's HOME is the launcher, core's own user's BYD's. HOME, the entries and the reads are the
        // driver's: the visit hands HOME to BYD's home there, and End gives it back there.
        TwoUsers head = new TwoUsers();
        LauncherVisit v = new LauncherVisit(file, head);
        v.onVisit(true, false);
        assertEquals(BYD_HOME, head.home);
        assertEquals(DISABLED, head.homeEntry);
        assertEquals(DISABLED, head.icon);
        assertEquals(LauncherVisit.HOME_HANDED, v.homeCode(Boolean.TRUE));
        v.onVisit(false, false);
        assertEquals(LAUNCHER_HOME, head.home);
        assertEquals(ENABLED, head.homeEntry);
        assertEquals(DEFAULT, head.icon);
        assertEquals("core's own user is never touched", BYD_HOME, head.coresHome);
        assertEquals(DEFAULT, head.coresHomeEntry);

        // The bundle reads that user: the launcher's own answer through its provider, with the user its changes go
        // to, and that user's HOME role holder; never core's own package manager for the entries or HOME.
        String env = body(read(BUNDLE), "private final class VisitEnv implements LauncherVisit.Env {");
        assertTrue(env.contains("return ctx == null ? null : HomeRole.current(ctx, userId());"));
        assertTrue(env.contains("return entryRead(LauncherVisit.HOME_ENTRY);"));
        assertTrue(env.contains("return entryRead(LauncherVisit.ICON_ENTRY);"));
        String entryRead = body(env, "private int entryRead(String method) {");
        assertOrdered(entryRead, "\"/system/bin/content\", \"call\", \"--user\",", "\"\" + userId()",
                "HOME_ENTRY_URI", "\"--method\", method");
        String entry = body(env, "public ShellCmd.Result entry(@NonNull String method, @NonNull String arg) {");
        assertTrue("reads and changes name the same user", entry.contains("\"--user\", \"\" + userId()"));
        assertFalse(env.contains("getComponentEnabledSetting("));
        assertFalse(env.contains("HomeRole.current(ctx.getPackageManager())"));
        assertTrue(env.contains("HomeRole.stockHomes(visitPackages(ctx), previousHome())"));
        assertTrue(env.contains("launcherOn(visitPackages(ctx))"));
        assertTrue(env.contains("return ctx != null && awaitVisitHome(ctx, launcher);"));
        assertTrue(body(read(BUNDLE), "private static boolean awaitVisitHome(Context ctx, boolean launcher) {")
                .contains("HomeRole.current(ctx, userId())"));
    }

    @Test
    public void entriesAreReadAgainAboutOnceAMinuteWhileTheyHold() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        // Each read is a content call on the head unit: a visit in place reads them again once a minute, not each round.
        car.entryReads = 0;
        car.changes.clear();
        for (int round = 0; round < 5; round++) {
            car.clock += 10_000L;
            v.tick();
        }
        assertEquals(0, car.entryReads);
        car.clock += 10_000L;
        v.tick();
        assertEquals("60 s on, both again", 2, car.entryReads);
        assertEquals(Collections.emptyList(), car.changes);

        // Turned back on meanwhile: the next read finds it, and a failed change is tried again at the next round.
        car.icon = DEFAULT;
        car.providerAnswers = false;
        car.clock += LauncherVisit.ENTRY_RECHECK_MS;
        v.tick();
        assertEquals(Collections.singletonList("setIconEntry off"), car.changes);
        car.providerAnswers = true;
        car.changes.clear();
        car.clock += 1_000L;
        v.tick();
        assertEquals(Collections.singletonList("setIconEntry off"), car.changes);
        assertEquals(DISABLED, car.icon);
        car.changes.clear();
        car.clock += 1_000L;
        v.tick();
        assertEquals("done: once a minute again", Collections.emptyList(), car.changes);

        // HOME back with the launcher (given back meanwhile) is read at once, with its entries.
        car.home = LAUNCHER_HOME;
        car.homeEntry = ENABLED;
        car.entryReads = 0;
        car.clock += 1_000L;
        v.tick();
        assertEquals(BYD_HOME, car.home);
        assertEquals(DISABLED, car.homeEntry);
        assertEquals(2, car.entryReads);
        v.onVisit(false, false);
        assertFalse(file.exists());
    }

    @Test
    public void entryReadsAreTheLaunchersAnswer() throws Exception {
        // `content call … --method homeEntry|iconEntry`: the launcher's on or off, read back in its own user.
        assertEquals(ENABLED, LauncherVisit.entryState(new ShellCmd.Result(0, "Result: Bundle[{on=true}]\n", false)));
        assertEquals(DISABLED,
                LauncherVisit.entryState(new ShellCmd.Result(0, "Result: Bundle[{on=false}]\n", false)));
        // No answer: an older launcher without the read method, a launcher not running, a failed or timed-out call.
        for (ShellCmd.Result none : Arrays.asList(new ShellCmd.Result(0, "Result: null\n", false),
                new ShellCmd.Result(1, "Error while accessing provider", false),
                new ShellCmd.Result(0, "Result: Bundle[{on=true}]", true), null)) {
            assertEquals(-1, LauncherVisit.entryState(none));
        }
        // Which counts as on: turned off for a visit, never left off after one.
        assertTrue(LauncherVisit.entryOn(-1, false));
        assertTrue(LauncherVisit.entryOn(-1, true));
        assertEquals("homeEntry", LauncherVisit.HOME_ENTRY);
        assertEquals("iconEntry", LauncherVisit.ICON_ENTRY);

        // Who has HOME in another user: that user's HOME role holder, named as its HOME activity.
        List<String> homes = Arrays.asList(BYD_HOME, "com.example.home/com.example.home.Main");
        assertEquals(LAUNCHER_HOME, HomeRole.homeOf("com.overdrive.launcher", homes));
        assertEquals(BYD_HOME, HomeRole.homeOf(BYD, homes));
        assertEquals("a holder whose activity isn't listed is named by its package",
                "com.other.home/com.other.home", HomeRole.homeOf("com.other.home", homes));
        String current = body(read("app/src/main/java/com/overdrive/app/rails/bundle/HomeRole.java"),
                "static String current(Context context, int userId) {");
        assertOrdered(current, "if (userId == myUserId() || Build.VERSION.SDK_INT < 29) {",
                "current(context.getPackageManager())", "roleHolders(context, userId)", "homeOf(holders.get(0),");
    }

    @Test
    public void anOffLaunchersHomeEntryStaysOff() throws Exception {
        // The default: core installs the bundled launcher and keeps it off (its HOME entry off too). Off, it has no
        // provider to read its entries through: the snapshot takes what is saved, as for an unreadable file.
        car.on = false;
        car.homeWanted = Boolean.FALSE;
        car.home = BYD_HOME;
        car.homeEntry = DISABLED;
        car.launcherInFront = false;
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertFalse("recorded off, not as an unread (on) entry", saved().getBoolean("homeEntryOn"));
        assertTrue("the icon as it ships", saved().getBoolean("iconOn"));
        assertEquals("nothing of an off launcher is touched (the bundle's own notice goes, as at every start)",
                Collections.singletonList("clearNotice"), car.changes);
        v.onVisit(false, false);
        // Turned on after the visit: nothing of the visit's comes back over it, the HOME entry staying off.
        car.on = true;
        v.tick();
        assertFalse(car.changes.toString(), car.changes.contains("setHomeEntry on"));
        assertEquals(DISABLED, car.homeEntry);
        assertEquals(DEFAULT, car.icon);
        assertFalse(file.exists());

        // An off launcher still wanted as the home (turned off for a moment) keeps its HOME entry on record as on.
        car.on = false;
        car.homeWanted = Boolean.TRUE;
        car.homeEntry = ENABLED;
        LauncherVisit wanted = visit();
        wanted.onVisit(true, false);
        assertTrue(saved().getBoolean("homeEntryOn"));
        wanted.onVisit(false, false);
    }

    @Test
    public void offInTheDriversUserIsLeftAlone() throws Exception {
        // A head unit whose system user runs headless, the launcher kept off for the driver only (core's own user keeps
        // its copy on): the visit has nothing of it to hide, and End nothing to put back; the bars come back.
        TwoUsers head = new TwoUsers();
        head.driversOn = false;
        head.home = BYD_HOME;
        head.homeEntry = DISABLED;
        LauncherVisit v = new LauncherVisit(file, head);
        v.onVisit(true, false);
        assertEquals("no provider call, no HOME move", Collections.emptyList(), head.changes);
        v.onVisit(false, false);
        assertEquals(Collections.emptyList(), head.changes);
        assertNull("the bars are back", head.bars);
        assertFalse("nothing holds still for it", v.mutes());
        assertFalse("the visit changed nothing of it: done at End, nothing deferred", v.active());
        assertFalse(file.exists());
        for (int round = 0; round < 3; round++) v.tick();
        assertEquals("no retries while it stays off", Collections.emptyList(), head.changes);
        assertNull(head.bars);
        assertEquals(LauncherVisit.HOME_NONE, v.homeCode(Boolean.TRUE));

        // The bundle reads on/off in the driver's user: through the shell's dumpsys there when core has no package
        // manager for that user (below Android 11).
        String env = body(read(BUNDLE), "private final class VisitEnv implements LauncherVisit.Env {");
        assertOrdered(body(env, "public boolean installed() {"), "int byShell = launcherByShell(ctx);",
                "if (byShell == LAUNCHER_NOT_INSTALLED) return false;", "visitPackages(ctx).getApplicationInfo(");
        assertOrdered(body(env, "public boolean on() {"), "int byShell = launcherByShell(ctx);",
                "if (byShell >= 0) return byShell == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT",
                "launcherOn(visitPackages(ctx))");
        String shell = body(read(BUNDLE), "private int launcherByShell(Context ctx) {");
        assertOrdered(shell, "if (user == myUserId() || visitsByContext(ctx)) return LAUNCHER_BY_CONTEXT;",
                "\"/system/bin/dumpsys\", \"package\", LAUNCHER", "launcherStateFromDump(");
    }

    @Test
    public void launcherStateIsReadFromTheDriversDumpLine() throws Exception {
        String dump = "Packages:\n  Package [com.overdrive.launcher] (2a1):\n"
                + "    User 0: ceDataInode=131079 installed=true hidden=false suspended=false stopped=false"
                + " notLaunched=false enabled=0 instant=false virtual=false\n"
                + "    User 10: ceDataInode=270770 installed=true hidden=false suspended=false stopped=false"
                + " notLaunched=false enabled=3 instant=false virtual=false\n";
        assertEquals("off for the driver (pm disable-user --user 10)",
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, LauncherBundle.launcherStateFromDump(dump, 10));
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, LauncherBundle.launcherStateFromDump(dump, 0));
        assertEquals(LauncherBundle.LAUNCHER_NOT_INSTALLED, LauncherBundle.launcherStateFromDump(
                dump.replace("ceDataInode=270770 installed=true", "ceDataInode=0 installed=false"), 10));
        assertEquals(LauncherBundle.LAUNCHER_NOT_INSTALLED,
                LauncherBundle.launcherStateFromDump("Unable to find package: com.overdrive.launcher\n", 10));
        assertEquals("can't tell: the reads as before", LauncherBundle.LAUNCHER_UNKNOWN,
                LauncherBundle.launcherStateFromDump("", 10));
        assertEquals(LauncherBundle.LAUNCHER_UNKNOWN, LauncherBundle.launcherStateFromDump(dump, 1));
    }

    @Test
    public void anUnreadableDumpStandsAMinuteToo() throws Exception {
        // A shell read stands a minute, or until a package change, whatever it said.
        long t = 5_000_000L;
        assertFalse("none yet, or a package change since", LauncherBundle.shellReadStands(Long.MIN_VALUE, t));
        assertTrue(LauncherBundle.shellReadStands(t, t));
        assertTrue(LauncherBundle.shellReadStands(t, t + 59_999L));
        assertFalse("a minute on: read again", LauncherBundle.shellReadStands(t, t + 60_000L));
        assertFalse(LauncherBundle.shellReadStands(t, t - 1));
        // One the shell couldn't tell (LAUNCHER_UNKNOWN) too: installed() and on(), which falls back to installed(),
        // then cost one dumpsys a minute between them, not up to three every round.
        String env = body(read(BUNDLE), "private final class VisitEnv implements LauncherVisit.Env {");
        String shell = body(env, "private int launcherByShell(Context ctx) {");
        assertOrdered(shell, "if (shellReadStands(shellStateAtMs, now)) return shellState;", "\"/system/bin/dumpsys\"",
                "shellStateAtMs = now;");
        assertFalse(shell, shell.contains("LAUNCHER_UNKNOWN &&") || shell.contains("!= LAUNCHER_UNKNOWN"));
        assertTrue(body(env, "void forgetPackage() {").contains("shellStateAtMs = Long.MIN_VALUE;"));
    }

    @Test
    public void aLauncherThatStaysTheHomeIsReadOnceAMinute() throws Exception {
        // No other home: the launcher stays the home for the visit, so HOME being the launcher's is no news.
        car.stock = null;
        LauncherVisit v = visit();
        v.onVisit(true, false);
        car.entryReads = 0;
        for (int round = 0; round < 5; round++) {
            car.clock += 10_000L;
            v.tick();
        }
        assertEquals(0, car.entryReads);
        car.clock += 10_000L;
        v.tick();
        assertEquals(2, car.entryReads);
        assertEquals(LAUNCHER_HOME, car.home);
        v.onVisit(false, false);
    }

    @Test
    public void makeDefaultAfterAnOffVisitIsKept() throws Exception {
        // The default: the bundled launcher installed and kept off, not wanted as the home. A visit comes and goes.
        offAndUnwanted();
        LauncherVisit v = visit();
        v.onVisit(true, false);
        v.onVisit(false, false);
        // Then the owner's Make default home (LauncherBundle.makeDefault): the package on, its HOME entry on, HOME the
        // launcher's, homeWanted; the HOME watch's round right after the request ticks the visit first.
        car.on = true;
        car.homeEntry = ENABLED;
        car.home = LAUNCHER_HOME;
        car.homeWanted = Boolean.TRUE;
        car.changes.clear();
        homeWatchRound(v);
        assertEquals("nothing of the visit's comes back over it", Collections.emptyList(), car.changes);
        assertEquals(ENABLED, car.homeEntry);
        assertEquals(LAUNCHER_HOME, car.home);
        assertEquals("still wanted as the home", Boolean.TRUE, car.homeWanted);
        homeWatchRound(v);
        assertEquals(Collections.emptyList(), car.changes);
        assertEquals(Boolean.TRUE, car.homeWanted);

        // Prepare (the launcher then asks Android for the HOME role itself): on, with its HOME entry on, HOME as it was.
        offAndUnwanted();
        LauncherVisit prepared = visit();
        prepared.onVisit(true, false);
        prepared.onVisit(false, false);
        car.on = true;
        car.homeEntry = ENABLED;
        car.changes.clear();
        homeWatchRound(prepared);
        assertEquals(Collections.emptyList(), car.changes);
        assertEquals("still a HOME candidate for the role request", ENABLED, car.homeEntry);

        // The HOME watch ticks the visit before its own reading of a HOME entry off as the owner's choice.
        assertOrdered(body(read(BUNDLE), "private boolean watchHomeNow(Context ctx) {"), "visit.tick();",
                "setHomeWanted(false, \"the launcher's own Use as home is off\");");
    }

    @Test
    public void untouchedLauncherFinishesAtEnd() throws Exception {
        // Off at the start and at the end: the visit changed nothing of it. End has nothing to put back and nothing to
        // wait for: the file goes, the bars come back, and no round asks about it again.
        offAndUnwanted();
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertTrue("on file for the visit all the same", file.exists());
        v.onVisit(false, false);
        assertFalse(v.active());
        assertFalse(v.mutes());
        assertFalse(file.exists());
        assertNull(car.bars);
        assertEquals(LauncherVisit.HOME_NONE, v.homeCode(Boolean.TRUE));
        car.changes.clear();
        for (int round = 0; round < 3; round++) v.tick();
        car.on = true;
        v.tick();
        assertEquals(Collections.emptyList(), car.changes);

        // On, with nothing to hide: HOME BYD's, both entries off already. Nothing changed, nothing put back.
        car.icon = DISABLED;
        car.homeEntry = DISABLED;
        LauncherVisit idle = visit();
        idle.onVisit(true, false);
        car.changes.clear();
        idle.onVisit(false, false);
        assertEquals(Collections.emptyList(), car.changes);
        assertFalse(idle.active());
        assertFalse(file.exists());
        assertNull(car.bars);
        assertEquals(DISABLED, car.icon);
    }

    @Test
    public void anEntryPutBackStaysTheOwners() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        // At the end the icon's call fails: the HOME entry and HOME are back, the icon is tried again each round.
        car.iconAnswers = false;
        v.onVisit(false, false);
        assertEquals(ENABLED, car.homeEntry);
        assertEquals(LAUNCHER_HOME, car.home);
        assertTrue(v.mutes());
        // Meanwhile the owner turns the launcher's own "Use as home" off: its HOME entry is the owner's again.
        car.homeEntry = DISABLED;
        car.iconAnswers = true;
        car.changes.clear();
        v.tick();
        assertEquals(Collections.singletonList("setIconEntry on"), car.changes);
        assertEquals(DISABLED, car.homeEntry);
        assertFalse(v.active());
        assertFalse(file.exists());
    }

    @Test
    public void anOlderFileStillPutsBackWhatWasOn() throws Exception {
        // A visit's file written before what the visit changed was recorded (a car updated mid-visit): what it says
        // was on comes back as before.
        Files.write(file.toPath(), ("{\"atMs\":1,\"home\":\"" + LAUNCHER_HOME + "\",\"homeEntryOn\":true,"
                + "\"iconOn\":true,\"homeWanted\":true,\"iconMethod\":true,\"ended\":false,\"homeOwed\":false,"
                + "\"homeTries\":0}").getBytes(StandardCharsets.UTF_8));
        car.home = BYD_HOME;
        car.homeEntry = DISABLED;
        car.icon = DISABLED;
        car.launcherInFront = false;
        LauncherVisit v = visit();
        assertTrue(v.mutes());
        v.onVisit(false, false);
        assertEquals(ENABLED, car.homeEntry);
        assertEquals(DEFAULT, car.icon);
        assertEquals(LAUNCHER_HOME, car.home);
        assertFalse(file.exists());

        // What it says was off is never turned off: the owner may have turned it on since.
        Files.write(file.toPath(), ("{\"atMs\":1,\"home\":\"" + BYD_HOME + "\",\"homeEntryOn\":false,"
                + "\"iconOn\":true,\"homeWanted\":false,\"ended\":true}").getBytes(StandardCharsets.UTF_8));
        car.homeWanted = Boolean.FALSE;
        car.home = BYD_HOME;
        car.homeEntry = ENABLED;
        car.icon = DISABLED;
        car.changes.clear();
        visit().tick();
        assertFalse(car.changes.toString(), car.changes.contains("setHomeEntry off"));
        assertEquals(ENABLED, car.homeEntry);
        assertEquals(DEFAULT, car.icon);
        assertFalse(file.exists());
    }

    /** The default: the bundled launcher installed and kept off, its HOME entry off, not wanted; BYD's home has HOME. */
    private void offAndUnwanted() {
        car.on = false;
        car.homeWanted = Boolean.FALSE;
        car.home = BYD_HOME;
        car.homeEntry = DISABLED;
        car.icon = DEFAULT;
        car.launcherInFront = false;
    }

    /**
     * A round of the bundle's HOME watch (watchHomeNow): the visit's own round first; once it no longer mutes the
     * watch, the watch's rule that a launcher wanted as the home whose HOME entry is off (so no home any more) had
     * its "Use as home" turned off by the owner: homeWanted goes.
     */
    private void homeWatchRound(LauncherVisit v) {
        if (v.active()) {
            v.tick();
            if (v.mutes()) return;
        }
        if (Boolean.TRUE.equals(car.homeWanted) && car.on() && !LauncherVisit.entryOn(car.homeEntry, false)) {
            car.homeWanted = Boolean.FALSE;
        }
    }

    @Test
    public void homeMovedAfterAKeptRoundReadsTheEntriesNextRound() throws Exception {
        // No other home at the start: the launcher stays the home and keeps its HOME entry. BYD's home turns up (turned
        // on, say) less than a minute after the entries were read: HOME moves at once, without a read, and the HOME
        // entry it kept goes off at the next round, not up to a minute later.
        car.stock = null;
        LauncherVisit v = visit();
        v.onVisit(true, false);
        assertEquals(ENABLED, car.homeEntry);
        car.stock = BYD_HOME;
        car.clock += 10_000L;
        v.tick();
        assertEquals(BYD_HOME, car.home);
        car.clock += 10_000L;
        car.changes.clear();
        v.tick();
        assertEquals(Collections.singletonList("setHomeEntry off"), car.changes);
        assertEquals(DISABLED, car.homeEntry);
        v.onVisit(false, false);
        assertEquals(LAUNCHER_HOME, car.home);
        assertEquals(ENABLED, car.homeEntry);
        assertFalse(file.exists());
    }

    @Test
    public void nothingChangesOutsideAVisit() throws Exception {
        LauncherVisit v = visit();
        assertFalse(v.mutes());
        assertFalse(v.refuses());
        assertFalse(v.active());
        v.onVisit(false, true);
        v.tick();
        assertEquals(Collections.emptyList(), car.changes);
        assertNull(car.bars);
        assertFalse(file.exists());
        assertFalse(v.mutes());
    }

    @Test
    public void savedStateIsHiddenOnlyWhenEnabledHiddenNotEndingAndNotExpired() throws Exception {
        // (ServiceVisit's own rule for other processes; the two sites cross-reference each other.)
        long now = 1_000_000L;
        JSONObject on = new JSONObject().put("enabled", true).put("hidden", true).put("ending", false)
                .put("endsAtEpochMs", now + 1);
        assertEquals(Boolean.TRUE, LauncherVisit.hiddenIn(on, now));
        assertEquals(Boolean.FALSE, LauncherVisit.hiddenIn(new JSONObject(on.toString()).put("ending", true), now));
        assertEquals(Boolean.FALSE, LauncherVisit.hiddenIn(new JSONObject(on.toString()).put("hidden", false), now));
        assertEquals(Boolean.FALSE, LauncherVisit.hiddenIn(new JSONObject(on.toString()).put("enabled", false), now));
        assertEquals("expired", Boolean.FALSE, LauncherVisit.hiddenIn(on, now + 1));
        assertEquals("no Service Mode state", Boolean.FALSE, LauncherVisit.hiddenIn(null, now));
    }

    @Test
    public void bundleRegistersTheParticipantOnItsThread() throws Exception {
        String src = read(BUNDLE);
        assertTrue(src.contains("static final String VISIT_PARTICIPANT = \"launcher\";"));
        assertOrdered(body(src, "public static synchronized void start() {"), "instance = b;",
                "ServiceModeParticipants.register(VISIT_PARTICIPANT, VISIT);");
        assertTrue(body(src, "public static synchronized void stop() {")
                .contains("ServiceModeParticipants.unregister(VISIT_PARTICIPANT);"));
        assertOrdered(body(src, "private static void onServiceVisit(boolean hidden) {"), "visitHidden = hidden;",
                "visitCalls.incrementAndGet();", "b.handler.post(b.visitTask);");
        assertTrue(src.contains("ScratchRoot.file(LauncherVisit.FILE_NAME)"));
        assertEquals("service-visit-launcher.json", LauncherVisit.FILE_NAME);
    }

    @Test
    public void noticeClearRetriedEveryMutedRound() throws Exception {
        // A HOME notice up from before the visit, whose clear the main app didn't take (or that core assumed up after
        // a restart mid-visit), goes at a later round: the muted watch sends the clear each round.
        assertOrdered(body(read(BUNDLE), "private boolean watchHomeNow(Context ctx) {"), "if (visit.mutes()) {",
                "HomeDrivingYield.watch(ctx);", "notice(BundleContract.NOTICE_CLEAR, null);", "return false;");
        // A clear passes the visit's mute, is a no-op once delivered, and is capped like every notice.
        assertOrdered(body(read(BUNDLE), "private void notice(int which, String pkg) {"),
                "if (which != BundleContract.NOTICE_CLEAR && visit.mutes()) return;",
                "if (same && noticeShown == which) return;", "if (noticeTries >= NOTICE_MAX_TRIES) return;",
                "RailsHost.callApp(");
    }

    @Test
    public void homeRecoveryRefusedWhileHidden() throws Exception {
        // The notice's taps reach the app without core: its action and its body both stop at the visit.
        String receiver = body(read(RECEIVER), "override fun onReceive(context: Context, intent: Intent) {");
        assertOrdered(receiver, "if (ServiceVisit.isHiddenInConfig()) {", "HomeNotices.cancel(app)", "return",
                "goAsync()", "client.request(BundleContract.ACTION_MAKE_DEFAULT)");
        String create = body(read(RECOVERY), "override fun onCreate(savedInstanceState: Bundle?) {");
        assertOrdered(create, "super.onCreate(savedInstanceState)", "if (ServiceVisit.isHiddenInConfig()) {",
                "HomeNotices.cancel(applicationContext)", "finish()", "return", "setContentView(");
    }

    @Test
    public void homeBackRetriesUntilVerified() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        car.changes.clear();
        car.homeRefusals = 1;
        v.onVisit(false, false);
        assertEquals("not back yet", BYD_HOME, car.home);
        assertTrue("the end isn't over: the watch still holds still", v.mutes());
        assertEquals("and the bars stay held", LauncherVisit.BAR_REASON, car.bars);
        assertTrue(saved().getBoolean("homeOwed"));
        assertEquals(1, saved().getInt("homeTries"));
        v.tick();
        assertEquals(LAUNCHER_HOME, car.home);
        assertEquals("pressHome", car.changes.get(car.changes.size() - 1));
        assertFalse(file.exists());
        assertNull(car.bars);

        // Bounded: a refusal that lasts is left to the HOME watch's offer after a few rounds, the bars back.
        LauncherVisit w = visit();
        w.onVisit(true, false);
        car.homeRefusals = Integer.MAX_VALUE;
        w.onVisit(false, false);
        for (int round = 1; round < LauncherVisit.MAX_HOME_TRIES; round++) {
            assertTrue("round " + round, w.mutes());
            w.tick();
        }
        assertFalse(w.mutes());
        assertFalse(file.exists());
        assertNull(car.bars);
        assertEquals(BYD_HOME, car.home);
        assertEquals(DEFAULT, car.icon);
    }

    @Test
    public void ownerKeepCurrentHomeDuringRestoreWins() throws Exception {
        LauncherVisit v = visit();
        v.onVisit(true, false);
        car.providerAnswers = false; // the entries can't come back yet, so HOME waits for its entry
        v.onVisit(false, false);
        assertTrue(v.mutes());
        assertTrue(saved().getBoolean("homeOwed"));
        // Meanwhile the owner keeps BYD's home (Keep the current home; requests run again once the visit is over).
        car.homeWanted = Boolean.FALSE;
        car.providerAnswers = true;
        car.changes.clear();
        v.tick();
        assertFalse("the owner's choice stands", car.changes.contains("setHome " + LAUNCHER_HOME));
        assertEquals(BYD_HOME, car.home);
        assertEquals("the entries are put back all the same", ENABLED, car.homeEntry);
        assertEquals(DEFAULT, car.icon);
        assertFalse(file.exists());
        assertFalse(v.mutes());
    }

    @Test
    public void unreadableFileKeepsHomeEntryOffWhenNotWanted() throws Exception {
        // A visit's file left unreadable (a broken write): rebuilt from what is saved.
        Files.write(file.toPath(), "{not json".getBytes(StandardCharsets.UTF_8));
        car.homeWanted = Boolean.FALSE;
        car.home = BYD_HOME;
        car.homeEntry = DISABLED;
        car.icon = DISABLED;
        car.launcherInFront = false;
        LauncherVisit v = visit();
        assertTrue("hidden until Service Mode says otherwise", v.mutes());
        v.onVisit(false, false);
        assertFalse("never made the home: its HOME entry stays off", car.changes.contains("setHomeEntry on"));
        assertEquals(DISABLED, car.homeEntry);
        assertEquals("the icon always comes back", DEFAULT, car.icon);
        assertEquals(BYD_HOME, car.home);
        assertFalse(file.exists());

        // Wanted as the home: its HOME entry and HOME come back.
        Files.write(file.toPath(), "{not json".getBytes(StandardCharsets.UTF_8));
        car.homeWanted = Boolean.TRUE;
        car.icon = DISABLED;
        car.changes.clear();
        LauncherVisit w = visit();
        w.onVisit(false, false);
        assertEquals(ENABLED, car.homeEntry);
        assertEquals(DEFAULT, car.icon);
        assertEquals(LAUNCHER_HOME, car.home);
        assertFalse(file.exists());
    }

    // ── Source helpers (as BarHostHideHoldTest) ──────────────────────────────────────────────────────────────────

    private static String body(String src, String declaration) {
        int from = src.indexOf("    " + declaration);
        assertTrue("not found: " + declaration, from >= 0);
        int end = from + declaration.length();
        int next = src.length();
        for (int i = src.indexOf("\n    ", end); i >= 0; i = src.indexOf("\n    ", i + 1)) {
            if (src.charAt(i + 5) != ' ' && src.startsWith("}", i + 5)) {
                next = i;
                break;
            }
        }
        return src.substring(from, next);
    }

    private static void assertOrdered(String source, String... needles) {
        int cursor = -1;
        for (String needle : needles) {
            int next = source.indexOf(needle, cursor + 1);
            assertTrue("missing or out of order: " + needle, next > cursor);
            cursor = next;
        }
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
