package com.overdrive.app.receiver;

import static com.overdrive.app.config.SourceTextForTest.body;
import static com.overdrive.app.config.SourceTextForTest.count;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.receiver.BootReceiver.BootAction;
import com.overdrive.app.updater.UpdateHold;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * A hidden Service Mode visit at boot and at an update. The visit turns MainActivity off, and no OverDrive screen may
 * appear: BootReceiver never opens MainActivity then and runs its boot and post-update work without it, and every
 * update waits for the visit's end. Android classes keep most of this from running on the JVM, so it is checked in
 * the source, beside the pure boot decision and the update hold itself.
 */
public class BootHiddenTest {
    private static final String RECEIVER = "app/src/main/java/com/overdrive/app/receiver/BootReceiver.kt";
    private static final String HEADLESS = "app/src/main/java/com/overdrive/app/receiver/HeadlessAppInit.kt";
    private static final String SCHEDULER = "app/src/main/java/com/overdrive/app/updater/AutoUpdateScheduler.java";
    private static final String UPDATER = "app/src/main/java/com/overdrive/app/updater/AppUpdater.java";
    private static final String UPDATE_API = "app/src/main/java/com/overdrive/app/server/UpdateApiHandler.java";
    private static final String IPC = "app/src/main/java/com/overdrive/app/server/SurveillanceIpcServer.java";
    private static final String TELEGRAM =
            "app/src/main/java/com/overdrive/app/daemon/telegram/UpdateCommandHandler.java";
    private static final String HELD = "Messages.get(\"service_mode.update_held\")";
    private static final boolean[] BOTH = {false, true};
    private static final long DAY = 24L * 60 * 60 * 1000;

    @Before
    public void setUp() throws Exception {
        visitSeam("resetForTest");
    }

    @After
    public void tearDown() throws Exception {
        visitSeam("resetForTest");
    }

    // ---- Boot ----

    @Test
    public void bootHiddenNeverStartsMainActivity() throws Exception {
        for (boolean quickboot : BOTH) {
            for (boolean di5 : BOTH) {
                assertNotEquals(BootAction.LAUNCH_MAIN, BootReceiver.bootAction(true, quickboot, di5));
            }
        }
        // MainActivity's boot work runs without it; a DiLink 3 quickboot wake still does nothing.
        assertEquals(BootAction.HEADLESS, BootReceiver.bootAction(true, false, false));
        assertEquals(BootAction.HEADLESS, BootReceiver.bootAction(true, false, true));
        assertEquals(BootAction.HEADLESS, BootReceiver.bootAction(true, true, true));
        assertEquals(BootAction.SKIP, BootReceiver.bootAction(true, true, false));

        // The receiver acts on that decision, with the visit as the shared config has it.
        String boot = body(read(RECEIVER), "\"com.htc.intent.action.QUICKBOOT_POWERON\" -> {");
        int decision = boot.indexOf("when (bootAction(hidden, quickboot, di5))");
        assertTrue(boot, decision >= 0);
        int visit = boot.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue(boot, visit >= 0 && visit < decision);
        String headless = body(boot, "BootAction.HEADLESS ->");
        assertTrue(headless, headless.contains("HeadlessAppInit.run(context)"));
        assertTrue(headless, headless.contains("return"));
        assertTrue(body(boot, "BootAction.SKIP ->").contains("return"));
        // MainActivity is opened in one place, after the decision, and for LAUNCH_MAIN alone.
        assertTrue(boot, boot.contains("BootAction.LAUNCH_MAIN -> Unit"));
        assertEquals(boot, 1, count(boot, "startActivity("));
        assertTrue(boot, boot.indexOf("context.startActivity(launchIntent)") > decision);
    }

    @Test
    public void bootNotHiddenUnchanged() throws Exception {
        // Today's launch: MainActivity minimized on every boot but a DiLink 3 quickboot wake.
        for (boolean quickboot : BOTH) {
            for (boolean di5 : BOTH) {
                BootAction today = quickboot && !di5 ? BootAction.SKIP : BootAction.LAUNCH_MAIN;
                assertEquals("quickboot=" + quickboot + " di5=" + di5,
                        today, BootReceiver.bootAction(false, quickboot, di5));
            }
        }

        // The same daemon start first, then the same minimized launch.
        String boot = body(read(RECEIVER), "\"com.htc.intent.action.QUICKBOOT_POWERON\" -> {");
        int daemons = boot.indexOf("startDaemons(context, action)");
        assertTrue(boot, daemons >= 0 && daemons < boot.indexOf("when (bootAction("));
        String launch = boot.substring(boot.indexOf("BootAction.LAUNCH_MAIN -> Unit"));
        assertTrue(launch, launch.contains(
                "val launchIntent = Intent(context, com.overdrive.app.ui.MainActivity::class.java)"));
        assertTrue(launch, launch.contains(
                "launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)"));
        assertTrue(launch, launch.contains("launchIntent.putExtra(\"minimize_on_start\", true)"));
        // The quickboot wake is decided on the broadcast and the platform, as before.
        assertTrue(boot, boot.contains("intent.getBooleanExtra(\"from_quickboot\", false)"));
        assertTrue(boot, boot.contains("DiLink5Platform.isSelected()"));
    }

    // ---- Update ----

    @Test
    public void packageReplacedHiddenRunsHeadlessReset() throws Exception {
        String replaced = body(read(RECEIVER), "Intent.ACTION_MY_PACKAGE_REPLACED -> {");
        int debug = replaced.indexOf("BuildConfig.DEBUG");
        int hidden = replaced.indexOf("if (ServiceVisit.isHiddenInConfig())");
        int relaunch = replaced.indexOf("context.startActivity(launchIntent)");
        // Debug builds stay with the IDE; during a hidden visit the relaunch gives way to the headless path.
        assertTrue(replaced, debug >= 0 && hidden > debug && relaunch > hidden);
        String branch = body(replaced, "if (ServiceVisit.isHiddenInConfig())");
        assertTrue(branch, branch.contains("HeadlessAppInit.afterUpdate(context)"));
        assertTrue(branch, branch.contains("return"));
        assertFalse(branch, branch.contains("startActivity("));

        // MainActivity's post-update work in its order: the boot work, the daemon hard reset, then the daemon start,
        // then the update markers, the failed install's error before the just-updated flag.
        String headless = read(HEADLESS);
        String after = body(headless, "fun afterUpdate(context: Context)");
        int boot = after.indexOf("run(app)");
        int reset = after.indexOf("UpdateLifecycle.hardResetDaemons(app)");
        assertTrue(after, boot >= 0 && reset > boot);
        // The reset answers on the shell's thread; startOnBoot's callers all run on the main thread.
        assertTrue(after, after.contains("main.post(reset)"));
        String start = body(headless, "private fun startAfterReset(app: Context)");
        int daemons = start.indexOf("DaemonStartupManager.startOnBoot(app)");
        int failed = start.indexOf("AppUpdater.consumeFailedUpdateError(app)");
        int updated = start.indexOf("AppUpdater.consumeJustUpdatedVersion(app)");
        assertTrue(start, daemons >= 0 && failed > daemons && updated > failed);
        // As MainActivity does, the daemons start anyway when the reset never answers.
        assertTrue(after, after.contains("main.postDelayed(watchdog, RESET_WATCHDOG_MS)"));
        assertTrue(headless, headless.contains("RESET_WATCHDOG_MS = 30_000L"));
        assertEquals(after, 2, count(after, "startAfterReset(app)"));
        // Nothing of it shows: no activity, no toast.
        assertFalse(headless, headless.contains("startActivity("));
        assertFalse(headless, headless.contains("Toast"));
    }

    @Test
    public void headlessBootDoesMainActivitysWorkWithoutItsScreens() throws Exception {
        String headless = read(HEADLESS);
        String run = body(headless, "fun run(context: Context)");
        for (String step : new String[] {
                "deviceId(app, adb)", "storage(app, adb)", "whitelist(app)", "locationSidecar(app)",
                "ServiceModeAppRecovery.tryRestore(app)"}) {
            assertTrue(step + " in " + run, run.contains(step));
        }
        String deviceId = body(headless, "private fun deviceId(app: Context, adb: AdbShellExecutor)");
        assertTrue(deviceId, deviceId.indexOf("DeviceIdGenerator.init(adb)")
                < deviceId.indexOf("DeviceIdGenerator.generateDeviceId(app)"));
        assertTrue(headless, headless.contains("AdbShellExecutor(app).also { shell = it }"));
        // Storage: the directories with the permission, else the silent app-ops grant; never the dialog or screen.
        String storage = body(headless, "private fun storage(app: Context, adb: AdbShellExecutor)");
        assertTrue(storage, storage.contains("StorageSetup.checkStoragePermission(app)"));
        assertTrue(storage, storage.contains("StorageSetup.setupDirectories()"));
        assertTrue(storage, storage.contains("StorageSetup.tryGrantViaAppOps(app, adb)"));
        assertFalse(storage, storage.contains("requestStoragePermission"));
        // BYD's whitelist off the receiver's thread (it can block for a minute; DiLink 5's bind refuses main).
        String whitelistThread = run.substring(Math.max(0, run.indexOf("if (whitelistStep.claim(now)) {")));
        assertOrdered(whitelistThread, "if (whitelistStep.claim(now)) {", "Thread({", "done = whitelist(app)",
                "\"HeadlessAppInit-whitelist\").start()");
        assertTrue(body(headless, "private fun whitelist(app: Context)").contains("BydDataCacheWhitelist.applyAll(app)"));
        assertTrue(body(headless, "private fun locationSidecar(app: Context)")
                .contains(".startLocationSidecarService("));
    }

    // ---- Update hold ----

    @Test
    public void updateHoldIsTheHiddenVisit() throws Exception {
        long[] now = {10_000_000L};
        JSONObject[] section = {null};
        visitSeam("clockForTest", LongSupplier.class, (LongSupplier) () -> now[0]);
        visitSeam("configSourceForTest", Supplier.class, (Supplier<JSONObject>) () -> section[0]);

        assertFalse("no visit", UpdateHold.isHeld());

        // A visit without Hide OverDrive holds nothing.
        section[0] = new JSONObject().put("enabled", true).put("hidden", false).put("endsAtEpochMs", now[0] + DAY);
        now[0] += 2_001L;
        assertFalse("a visit without Hide OverDrive", UpdateHold.isHeld());

        section[0] = new JSONObject().put("enabled", true).put("hidden", true).put("endsAtEpochMs", now[0] + DAY);
        now[0] += 2_001L;
        assertTrue("a hidden visit", UpdateHold.isHeld());

        section[0].put("ending", true);
        now[0] += 2_001L;
        assertFalse("a hidden visit that is ending", UpdateHold.isHeld());

        String hold = read("app/src/main/java/com/overdrive/app/updater/UpdateHold.java");
        assertTrue(hold, body(hold, "public static boolean isHeld()").contains("ServiceVisit.isHiddenInConfig()"));
    }

    @Test
    public void autoUpdateSkipsWhileHidden() throws Exception {
        String scheduler = read(SCHEDULER);
        String mayInstall = body(scheduler, "private static boolean mayInstall()");
        int held = mayInstall.indexOf("if (UpdateHold.isHeld())");
        assertTrue(mayInstall, held >= 0);
        assertTrue(mayInstall, body(mayInstall, "if (UpdateHold.isHeld())").contains("return false;"));
        // First: no release, network or vehicle check can admit an install during the visit.
        assertTrue(mayInstall, held < mayInstall.indexOf("mayQueryRelease()"));
        // The download asks it again, so a visit that starts mid-download stops the install as well.
        assertTrue(scheduler, scheduler.contains("}, AutoUpdateScheduler::mayInstall);"));
    }

    @Test
    public void updateApiRefusesWhileHidden() throws Exception {
        String install = body(read(UPDATE_API), "private static void handleInstall(String path, OutputStream out)");
        int held = install.indexOf("if (UpdateHold.isHeld())");
        assertTrue(install, held >= 0);
        String refusal = body(install, "if (UpdateHold.isHeld())");
        assertTrue(refusal, refusal.contains("HttpResponse.sendJsonError(out, " + HELD + ");"));
        assertTrue(refusal, refusal.contains("return;"));
        // Before the shared install gate: a held update never takes it.
        assertTrue(install, held < install.indexOf("AppUpdater.tryBeginInstall()"));

        JSONObject en = new JSONObject(read("app/src/main/assets/server-i18n/en.json"));
        assertEquals("End Service Mode before updating OverDrive.",
                en.getJSONObject("service_mode").getString("update_held"));
    }

    @Test
    public void telegramUpdateRefusesWhileHidden() throws Exception {
        // The bot says so before it announces an install that would stop OverDrive's services.
        String bot = body(read(TELEGRAM), "private void handleInstall(long chatId, String tag, CommandContext ctx)");
        int held = bot.indexOf("if (UpdateHold.isHeld())");
        assertTrue(bot, held >= 0);
        String reply = body(bot, "if (UpdateHold.isHeld())");
        assertTrue(reply, reply.contains("ctx.sendMessage(chatId, ctx.tr(\"update.install_rejected\","));
        assertTrue(reply, reply.contains("ctx.technicalDetail(" + HELD + "))"));
        assertTrue(reply, reply.contains("return;"));
        assertTrue(bot, held < bot.indexOf("ctx.tr(\"update.installing\")"));
        assertTrue(bot, held < bot.indexOf("\"INSTALL_UPDATE\""));

        // The camera daemon refuses the install itself too (the bot's view of the visit may lag), for the app as well.
        String ipc = body(read(IPC), "private static void handleInstallUpdate(JSONObject request, JSONObject response)");
        int ipcHeld = ipc.indexOf("if (com.overdrive.app.updater.UpdateHold.isHeld())");
        assertTrue(ipc, ipcHeld >= 0);
        String ipcRefusal = body(ipc, "if (com.overdrive.app.updater.UpdateHold.isHeld())");
        assertTrue(ipcRefusal, ipcRefusal.contains("response.put(\"success\", false);"));
        assertTrue(ipcRefusal, ipcRefusal.contains("response.put(\"error\", " + HELD + ");"));
        assertTrue(ipcRefusal, ipcRefusal.contains("return;"));
        assertTrue(ipc, ipcHeld < ipc.indexOf("AppUpdater.tryBeginInstall()"));
    }

    @Test
    public void installerRefusesWhileHidden() throws Exception {
        String install = body(read(UPDATER),
                "public void downloadAndInstall(InstallCallback callback, AutoInstallGuard guard)");
        String held = "if (UpdateHold.isHeld())";
        // Before anything is downloaded, and again before the camera is touched: a visit that began during the
        // download holds the install as well.
        assertEquals(install, 2, count(install, held));
        int first = install.indexOf(held);
        int second = install.indexOf(held, first + held.length());
        assertTrue(install, first < install.indexOf("if (latestDownloadUrl == null)"));
        int download = install.indexOf("postProgress(callback, \"Downloading update...\");");
        int camera = install.indexOf("boolean cameraPrepareAttempted = prepareDiLink5CameraForInstall();");
        assertTrue(install, download < second && second < camera);
        for (String refusal : new String[] {
                body(install.substring(first, second), held), body(install.substring(second), held)}) {
            assertTrue(refusal, refusal.contains("postInstallError(callback, " + HELD + ");"));
            assertTrue(refusal, refusal.contains("return;"));
            // Refused before any metadata is written or any daemon is stopped: nothing to roll back.
            assertFalse(refusal, refusal.contains("rollbackPreparedUpdateMetadata("));
            assertFalse(refusal, refusal.contains("abortPreparedCameraRestart("));
        }
        // The visit may last days: the downloaded APK goes at once.
        assertTrue(install, body(install.substring(second), held).contains("runShell(\"rm -f \" + APK_PATH, NOOP_SHELL);"));
    }

    // ---- Fix round 1 ----

    @Test
    public void launchFailureFallsBackToHeadless() throws Exception {
        // MainActivity can be off while no hidden visit reads as on: a visit that expired while the head unit was off
        // and is not ended yet, or a first config read that failed. Opening it then fails, and its work runs without it.
        String receiver = read(RECEIVER);
        String notFound = "catch (e: android.content.ActivityNotFoundException)";
        String[][] sites = {
                {"\"com.htc.intent.action.QUICKBOOT_POWERON\" -> {", "HeadlessAppInit.run(context)"},
                {"Intent.ACTION_MY_PACKAGE_REPLACED -> {", "HeadlessAppInit.afterUpdate(context)"}};
        for (String[] site : sites) {
            String branch = body(receiver, site[0]);
            int launch = branch.indexOf("context.startActivity(launchIntent)");
            int fallback = branch.indexOf(notFound);
            int generic = branch.indexOf("catch (e: Exception)");
            // Only when MainActivity can't be opened, and ahead of the catch that only logs.
            assertTrue(branch, launch >= 0 && fallback > launch && generic > fallback);
            String headless = body(branch, notFound);
            assertTrue(headless, headless.contains(site[1]));
            assertFalse(headless, headless.contains("startActivity("));
        }
    }

    @Test
    public void launchFailureFallsBackOnlyWhenMainActivityIsTurnedOff() throws Exception {
        // Only a hidden visit turns MainActivity off (DISABLED, ServiceVisitEntry's hide). MainActivity also can't be
        // opened before the user is unlocked (it is not direct-boot aware): LOCKED_BOOT_COMPLETED with no visit, which
        // must stay as before, the launch failure only logged.
        assertTrue(BootReceiver.launchFailureFallsBack(
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED));
        for (int state : new int[] {
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED, -1}) {
            assertFalse("state " + state, BootReceiver.launchFailureFallsBack(state));
        }

        // Both launch sites ask it, with MainActivity's state as read then, before the headless work; otherwise the
        // failure is only logged, as any other launch failure.
        String receiver = read(RECEIVER);
        String notFound = "catch (e: android.content.ActivityNotFoundException)";
        String[][] sites = {
                {"\"com.htc.intent.action.QUICKBOOT_POWERON\" -> {", "HeadlessAppInit.run(context)"},
                {"Intent.ACTION_MY_PACKAGE_REPLACED -> {", "HeadlessAppInit.afterUpdate(context)"}};
        for (String[] site : sites) {
            String fallback = body(body(receiver, site[0]), notFound);
            int asked = fallback.indexOf("if (mainActivityTurnedOff(context))");
            int headless = fallback.indexOf(site[1]);
            assertTrue(fallback, asked >= 0 && headless > asked);
            int otherwise = fallback.indexOf("} else {", asked);
            assertTrue(fallback, otherwise > headless);
            assertTrue(fallback, fallback.indexOf("Log.w(TAG", otherwise) > otherwise);
        }
        String turnedOff = body(receiver, "private fun mainActivityTurnedOff(context: Context): Boolean");
        assertTrue(turnedOff, turnedOff.contains("getComponentEnabledSetting("));
        assertTrue(turnedOff, turnedOff.contains("com.overdrive.app.ui.MainActivity::class.java"));
        assertTrue(turnedOff, turnedOff.contains("launchFailureFallsBack("));
    }

    @Test
    public void debouncedBootStillRunsHeadlessWhileHidden() throws Exception {
        // A boot broadcast inside the 5 s debounce (a Wi-Fi broadcast started the daemons 2 s before it, as on the
        // emulator): during a hidden visit its headless boot work runs all the same, as the boot branch would run it,
        // and so it does with MainActivity turned off by one. A DiLink 3 quickboot wake does nothing either way.
        for (boolean mainOff : BOTH) {
            for (boolean di5 : BOTH) {
                assertTrue(BootReceiver.debouncedBootRunsHeadless(true, false, di5, mainOff));
            }
            assertTrue("DiLink 5 quickboot", BootReceiver.debouncedBootRunsHeadless(true, true, true, mainOff));
            assertFalse("DiLink 3 quickboot", BootReceiver.debouncedBootRunsHeadless(true, true, false, mainOff));
        }
        assertTrue("MainActivity turned off", BootReceiver.debouncedBootRunsHeadless(false, false, false, true));
        assertTrue(BootReceiver.debouncedBootRunsHeadless(false, true, true, true));
        assertFalse(BootReceiver.debouncedBootRunsHeadless(false, true, false, true));

        // Only the boot broadcasts, inside the debounce branch, before its return; the daemon start stays debounced.
        String receive = body(read(RECEIVER), "override fun onReceive(context: Context, intent: Intent) {");
        int debounce = receive.indexOf("if (now - lastStartTime < MIN_RESTART_INTERVAL) {");
        String branch = receive.substring(debounce, receive.indexOf("}", receive.indexOf("return", debounce)));
        assertOrdered(branch, "Log.d(TAG, \"Debouncing restart (too soon)\")",
                "if (action in BOOT_ACTIONS) runDebouncedBootWork(context, intent)", "return");
        assertFalse(branch, branch.contains("startDaemons("));
        String work = body(read(RECEIVER), "private fun runDebouncedBootWork(context: Context, intent: Intent)");
        assertOrdered(work, "intent.getBooleanExtra(\"from_quickboot\", false)", "ServiceVisit.isHiddenInConfig()",
                "mainActivityTurnedOff(context)", "debouncedBootRunsHeadless(", "HeadlessAppInit.run(context)");
        assertFalse(work, work.contains("startDaemons(") || work.contains("startActivity("));
        // The same broadcasts as the boot branch.
        String boot = body(read(RECEIVER), "\"com.htc.intent.action.QUICKBOOT_POWERON\" -> {");
        assertTrue(boot, receive.contains("Intent.ACTION_BOOT_COMPLETED,\n            \"android.intent.action.LOCKED_BOOT_COMPLETED\","));
        String actions = read(RECEIVER).substring(read(RECEIVER).indexOf("val BOOT_ACTIONS = setOf("));
        actions = actions.substring(0, actions.indexOf(")") + 1);
        for (String action : new String[] {"Intent.ACTION_BOOT_COMPLETED", "\"android.intent.action.LOCKED_BOOT_COMPLETED\"",
                "\"android.intent.action.QUICKBOOT_POWERON\"", "\"com.htc.intent.action.QUICKBOOT_POWERON\""}) {
            assertTrue(action, actions.contains(action));
        }
    }

    @Test
    public void debouncedBootUnchangedWithoutVisit() throws Exception {
        // No hidden visit and MainActivity not turned off: a debounced boot broadcast does what it always did, nothing.
        for (boolean quickboot : BOTH) {
            for (boolean di5 : BOTH) {
                assertFalse(BootReceiver.debouncedBootRunsHeadless(false, quickboot, di5, false));
            }
        }
        // Every other trigger is debounced as before: the helper is asked for the boot broadcasts alone, and it only
        // reads the visit and MainActivity's state (it starts nothing else).
        String work = body(read(RECEIVER), "private fun runDebouncedBootWork(context: Context, intent: Intent)");
        assertEquals(work, 1, count(work, "HeadlessAppInit.run(context)"));
        int decided = work.indexOf("if (!debouncedBootRunsHeadless(");
        assertTrue(work, decided > 0 && decided < work.indexOf("HeadlessAppInit.run(context)"));
        String receive = body(read(RECEIVER), "override fun onReceive(context: Context, intent: Intent) {");
        assertEquals(1, count(receive, "runDebouncedBootWork("));
    }

    @Test
    public void burstRunsBootWorkOnce() throws Exception {
        // One boot: LOCKED_BOOT_COMPLETED, then BOOT_COMPLETED and QUICKBOOT_POWERON a few seconds on, one of them
        // inside the restart debounce (still run during a visit): each step runs once, never twice at once.
        HeadlessAppInit.BootStep step = new HeadlessAppInit.BootStep();
        long boot = 40_000L;
        assertTrue(step.claim(boot));
        assertFalse("never twice at once", step.claim(boot + 2_000L));
        step.finish(true, boot + 3_000L);
        assertFalse("done for this boot", step.claim(boot + 4_000L));
        assertFalse(step.claim(boot + 3_000L + HeadlessAppInit.BootStep.BURST_MS - 1));
        // A run that failed (the grant refused, the daemon not up yet) runs again at the next broadcast.
        HeadlessAppInit.BootStep failed = new HeadlessAppInit.BootStep();
        assertTrue(failed.claim(boot));
        failed.finish(false, boot + 1_000L);
        assertTrue(failed.claim(boot + 2_000L));

        // Each one-shot step goes through its own guard, and is done only once it really succeeded.
        String headless = read(HEADLESS);
        String run = body(headless, "fun run(context: Context)");
        for (String guard : new String[] {"deviceIdStep", "storageStep", "whitelistStep", "sidecarStep"}) {
            assertTrue(guard, headless.contains("private val " + guard + " = BootStep()"));
            assertTrue(guard + " guards its step", run.contains(guard + ".claim(now)"));
            assertTrue(guard + " is done as its step says", headless.contains(guard + ".finish("));
        }
        assertOrdered(run, "done = deviceId(app, adb)", "deviceIdStep.finish(done, now())");
        assertOrdered(run, "done = whitelist(app)", "whitelistStep.finish(done, now())");
        String storage = body(headless, "private fun storage(app: Context, adb: AdbShellExecutor)");
        assertTrue("the directories made, not only asked for",
                storage.contains("storageStep.finish(StorageSetup.setupDirectories(), now())"));
        assertOrdered(storage, "done = StorageSetup.setupDirectories()", "storageStep.finish(done, now())");
        assertTrue(body(headless, "private fun locationSidecar(app: Context)")
                .contains("override fun onLaunched() = sidecarStep.finish(true, now())"));
        // Nothing of it before the user is unlocked: MainActivity can't run then either, and a LOCKED_BOOT_COMPLETED
        // run would use the boot's steps up. The broadcast after the unlock runs them; the recovery runs at every call.
        assertOrdered(run, "if (userUnlocked(app)) {", "deviceIdStep.claim(now)", "sidecarStep.claim(now)", "} else {",
                "ServiceModeAppRecovery.tryRestore(app)");
        assertTrue(body(headless, "private fun userUnlocked(app: Context): Boolean").contains("isUserUnlocked"));
    }

    @Test
    public void quickbootWakeRerunsBootWork() throws Exception {
        // DiLink 5 keeps its boot launch on every boot broadcast to re-apply the background grants. During a visit its
        // quickboot wake's BOOT_COMPLETED reaches a process that survived the last one, and runs the boot work again.
        assertEquals(BootAction.HEADLESS, BootReceiver.bootAction(true, true, true));
        HeadlessAppInit.BootStep step = new HeadlessAppInit.BootStep();
        long boot = 40_000L;
        assertTrue(step.claim(boot));
        step.finish(true, boot + 1_000L);
        long wake = boot + 1_000L + HeadlessAppInit.BootStep.BURST_MS;
        assertTrue("the next wake, after the boot's broadcasts", step.claim(wake));
        step.finish(true, wake + 2_000L);
        assertTrue("and every one after it", step.claim(wake + 10 * 60_000L));
    }

    @Test
    public void holdCheckedBeforeGuard() throws Exception {
        // A visit that began during an automatic download is reported as the hold (not "vehicle became active"),
        // and the APK goes, as for every held install.
        String install = body(read(UPDATER),
                "public void downloadAndInstall(InstallCallback callback, AutoInstallGuard guard)");
        int download = install.indexOf("postProgress(callback, \"Downloading update...\");");
        int held = install.indexOf("if (UpdateHold.isHeld())", download);
        int vehicle = install.indexOf("\"Automatic update deferred: vehicle became active\"", download);
        int camera = install.indexOf("boolean cameraPrepareAttempted = prepareDiLink5CameraForInstall();");
        assertTrue(install, download >= 0 && held > download && vehicle > held && camera > vehicle);
        String refusal = body(install.substring(held), "if (UpdateHold.isHeld())");
        assertTrue(refusal, refusal.contains("runShell(\"rm -f \" + APK_PATH, NOOP_SHELL);"));
        assertTrue(refusal, refusal.contains("postInstallError(callback, " + HELD + ");"));
    }

    @Test
    public void headlessUpdatePlantsTelegramHint() throws Exception {
        // As MainActivity does after a successful update: the installed label (else the shown version) goes into the
        // hint file, so the bot's next tunnel message says OverDrive was updated. Through the launcher kept here.
        String start = body(read(HEADLESS), "private fun startAfterReset(app: Context)");
        int updated = start.indexOf("val updated = AppUpdater.consumeJustUpdatedVersion(app)");
        assertTrue(start, updated >= 0);
        String planted = body(start.substring(updated), "if (updated != null)");
        assertTrue(planted, planted.contains(
                "val shown = if (updated.isNotEmpty()) updated else AppUpdater.getDisplayVersion(app)"));
        assertTrue(planted, planted.contains("val hintFile = UpdateLifecycle.TELEGRAM_POST_UPDATE_HINT_FILE"));
        assertTrue(planted, planted.contains("launcher(app).executeShellCommand("));
        assertTrue(planted, planted.contains("\"echo '$shown' > $hintFile\""));
    }

    // ---- Helpers ----

    private static void assertOrdered(String source, String... needles) {
        int cursor = -1;
        for (String needle : needles) {
            int next = source.indexOf(needle, cursor + 1);
            assertTrue("missing or out of order: " + needle + " in " + source, next > cursor);
            cursor = next;
        }
    }

    private static void visitSeam(String name) throws Exception {
        Method seam = ServiceVisit.class.getDeclaredMethod(name);
        seam.setAccessible(true);
        seam.invoke(null);
    }

    private static void visitSeam(String name, Class<?> type, Object value) throws Exception {
        Method seam = ServiceVisit.class.getDeclaredMethod(name, type);
        seam.setAccessible(true);
        seam.invoke(null, value);
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
