package com.overdrive.app.server;

import static com.overdrive.app.server.ServiceVisitTestSupport.body;
import static com.overdrive.app.server.ServiceVisitTestSupport.read;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.overdrive.app.automation.ServiceModeAutomationGate;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.launcher.AppLauncher;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A hidden Service Mode visit ("Hide OverDrive") on a fake head unit: what it records before it changes anything,
 * what it changes, how it retries until every change is undone, and that a visit without it issues exactly the
 * commands it always did.
 */
public class ServiceModeHiddenTest {
    private static final String GLOBAL = "show_hidden_icon_apps_enabled";
    private static final String APP = "com.example.app";
    private static final List<String> ALL_BUT_DASHCAM = Arrays.asList(
            "automations", "keymap", "proximity", "roadsense", "rear_view", "widgets", "seat_positions",
            "vehicle_assistance", "deterrence", "remote_communication",
            "voice_assistant", "navigation", "updates", "hotspot_autostart");

    private FakePlatform fake;
    private static final long DAY = 24L * 60 * 60 * 1000;
    private final List<String> recorded = new CopyOnWriteArrayList<>();

    @Before
    public void setUp() throws Exception {
        ServiceVisitTestSupport.pinEnglish();
        ServiceVisitTestSupport.resetShared();
        fake = new FakePlatform();
        ServiceModeManager.platformForTest(fake);
        ServiceVisitAlerts.sinkForTest(new ServiceVisitAlerts.Sink() {
            @Override public void started(long endsAtEpochMs) { recorded.add("started:" + endsAtEpochMs); }
            @Override public void ended(String reason) { recorded.add("ended:" + reason); }
            @Override public void expired() { recorded.add("expired"); }
            @Override public void restoreFailed(String error) { recorded.add("restoreFailed:" + error); }
        });
    }

    @After
    public void tearDown() throws Exception {
        ServiceModeManager.platformForTest(null);
        ServiceVisitAlerts.resetForTest();
        ServiceVisitTestSupport.resetShared();
        LocaleManager.invalidateCaches();
    }

    // ---- Start ----

    @Test
    public void hiddenStartSnapshotsBeforeAnyChange() throws Exception {
        JSONObject result = startHidden(new JSONArray(), null);
        assertTrue(result.toString(), result.optBoolean("success"));

        int persisted = -1;
        for (int i = 0; i < fake.calls.size(); i++) {
            if (fake.calls.get(i).equals("write:serviceMode") && fake.writes.get(i).has("snapshot")) {
                persisted = i;
                break;
            }
        }
        int hide = fake.calls.indexOf("entry:hide");
        int global = fake.calls.indexOf("putGlobal:" + GLOBAL + "=0");
        assertTrue(fake.calls.toString(), persisted >= 0);
        assertTrue(fake.calls.toString(), hide > persisted);
        assertTrue(fake.calls.toString(), global > persisted);
        // The snapshot was read before anything was written, and the gates were on before the entry went.
        assertTrue(fake.calls.indexOf("entryState") < persisted);
        assertTrue(fake.calls.indexOf("getGlobal:" + GLOBAL) < persisted);
        assertTrue("the gates come before the entry is hidden", fake.gatedAtHide);
        // The entry goes before the global, and both before any app.
        assertTrue(hide < global);
    }

    @Test
    public void hiddenImpliesAllSelectableFeatures() throws Exception {
        JSONObject result = startHidden(new JSONArray(), null);
        assertTrue(result.toString(), result.optBoolean("success"));

        JSONObject status = ServiceModeManager.getStatus();
        assertEquals(ALL_BUT_DASHCAM, strings(status.getJSONArray("disabledFeatures")));
        assertTrue(ServiceModeFeatureGate.isPaused("keymap"));
        for (String feature : ALL_BUT_DASHCAM) assertTrue(feature, ServiceModeFeatureGate.isPaused(feature));
        assertTrue(ServiceModeAutomationGate.isPaused());
        assertEquals(Boolean.TRUE, fake.automationsPaused);
        assertTrue(ServiceVisit.isHidden());
    }

    @Test
    public void hiddenListsTheDashcamOnlyWhenItIsNotKept() throws Exception {
        startHidden(new JSONArray(), null);
        assertFalse("kept by default", ServiceModeFeatureGate.isPaused("dashcam"));
        ServiceModeManager.endServiceMode("phone");
        startHidden(new JSONArray(), new JSONObject().put("dashcam", false));
        assertTrue(ServiceModeFeatureGate.isPaused("dashcam"));
        assertTrue(strings(ServiceModeManager.getStatus().getJSONArray("disabledFeatures")).contains("dashcam"));
    }

    @Test
    public void hiddenPersistsAllSelectableFeatures() throws Exception {
        // The app process (Glass widgets, the key filter) reads the SAVED list, not the daemon's gate.
        ServiceModeManager.startServiceMode(tomorrow(), new JSONArray(), new JSONArray().put("keymap"),
                new JSONObject().put("hidden", true));
        for (int i = 0; i < fake.calls.size(); i++) {
            if (fake.calls.get(i).equals("write:serviceMode")) {
                assertEquals(ALL_BUT_DASHCAM, strings(fake.writes.get(i).getJSONArray("disabledFeatures")));
            }
        }
        assertEquals(ALL_BUT_DASHCAM, strings(saved().getJSONArray("disabledFeatures")));
        // The owner's own pick stays in the preset for a visit without Hide OverDrive.
        assertEquals(Collections.singletonList("keymap"),
                strings(ServiceModeManager.getPreset().getJSONArray("disabledFeatures")));

        ServiceModeManager.endServiceMode();
        assertEquals(0, saved().getJSONArray("disabledFeatures").length());
    }

    @Test
    public void persistBeforeEntryPush() throws Exception {
        // The app re-reads the saved state every 2 s: each push must agree with what is already saved.
        startHidden(new JSONArray(), new JSONObject().put("cabin_audio", true));
        JSONObject atHide = fake.savedAtEntry("hide");
        assertTrue(atHide.getBoolean("enabled"));
        assertTrue(atHide.getBoolean("hidden"));
        assertFalse(atHide.getBoolean("ending"));
        assertTrue(atHide.getJSONObject("keep").getBoolean("cabin_audio"));
        assertEquals(ALL_BUT_DASHCAM, strings(atHide.getJSONArray("disabledFeatures")));
        assertTrue(atHide.getLong("endsAtEpochMs") > fake.now);

        ServiceModeManager.endServiceMode("phone");
        assertTrue(fake.savedAtEntry("show").getBoolean("ending"));

        // By its end date: the tick saves the end before the app is told.
        fake.reset();
        JSONObject started = startHidden(new JSONArray(), null);
        assertFalse(fake.savedAtEntry("hide").getBoolean("ending"));
        fake.now = started.getLong("endsAtEpochMs") + 1L;
        fake.elapsed += 3L * 24 * 60 * 60 * 1000;
        ServiceModeManager.tickForTest();
        assertTrue(fake.savedAtEntry("show").getBoolean("ending"));
        assertFalse(saved().getBoolean("enabled"));

        // A start that finds an expired hidden visit saves its end before it restores it.
        fake.reset();
        fake.now = System.currentTimeMillis();
        fake.entry = 2;
        fake.global = "0";
        fake.sections.put("serviceMode", new JSONObject()
                .put("enabled", true)
                .put("ending", false)
                .put("hidden", true)
                .put("startedAtEpochMs", fake.now - 3_000L)
                .put("endsAtEpochMs", fake.now - 1_000L)
                .put("bootCount", -1L)
                .put("hiddenPackages", new JSONArray())
                .put("disabledFeatures", new JSONArray(ALL_BUT_DASHCAM))
                .put("originalStates", new JSONArray())
                .put("snapshot", new JSONObject().put("entryState", 0).put("showHiddenIconApps", JSONObject.NULL))
                .put("entryHidden", true)
                .put("lastError", ""));
        alerts().clear();
        JSONObject result = startHidden(new JSONArray(), null);
        assertTrue(result.toString(), result.optBoolean("success"));
        JSONObject atShow = fake.savedAtEntry("show");
        assertTrue(atShow.getBoolean("ending"));
        assertEquals("expired", atShow.getString("endReason"));
        assertEquals("expired", alerts().get(0));
        assertTrue(alerts().get(1).startsWith("started:"));
        assertTrue(ServiceVisit.isHidden());
    }

    @Test
    public void hiddenStartSetsGlobalZero() throws Exception {
        fake.global = "1";
        startHidden(new JSONArray(), null);

        assertTrue(fake.calls.contains("putGlobal:" + GLOBAL + "=0"));
        assertEquals("0", fake.global);
        JSONObject snapshot = ServiceModeManager.getStatus().getJSONObject("snapshot");
        assertEquals("1", snapshot.getString("showHiddenIconApps"));
        assertEquals("1", saved().getJSONObject("snapshot").getString("showHiddenIconApps"));
    }

    @Test
    public void unreadableGlobalRefusesTheStartBeforeAnyChange() throws Exception {
        fake.globalReadable = false;
        JSONObject result = startHidden(new JSONArray(), null);

        assertFalse(result.optBoolean("success"));
        assertTrue("the snapshot was attempted", fake.calls.contains("getGlobal:" + GLOBAL));
        assertEquals(Messages.get("service_mode.snapshot_failed", "settings: no answer"), result.optString("error"));
        assertFalse(result.optString("error").startsWith("service_mode."));
        assertTrue(fake.shells.isEmpty());
        assertFalse(fake.calls.contains("entry:hide"));
        assertFalse(fake.sections.containsKey("serviceMode"));
        assertFalse(ServiceVisit.isHidden());
    }

    @Test
    public void unknownKeepOptionRejectedBeforeAnyChange() throws Exception {
        try {
            ServiceModeManager.startServiceMode(tomorrow(), new JSONArray(), new JSONArray(),
                    new JSONObject().put("hidden", true).put("keep", new JSONObject().put("x", true)));
            fail("an unknown keep option must be refused");
        } catch (IllegalArgumentException expected) {
            assertFalse(expected.getMessage().startsWith("service_mode."));
        }
        try {
            ServiceModeManager.startServiceMode(tomorrow(), new JSONArray(), new JSONArray(),
                    new JSONObject().put("hidden", "yes"));
            fail("hidden must be a boolean");
        } catch (IllegalArgumentException expected) {
            // refused
        }
        assertTrue(fake.shells.isEmpty());
        assertFalse(fake.sections.containsKey("serviceMode"));
    }

    // ---- Entry ----

    @Test
    public void entryHideVerified() throws Exception {
        startHidden(new JSONArray(), null);
        assertEquals(2, fake.entry);
        assertTrue(ServiceModeManager.getStatus().getBoolean("entryHidden"));
        assertEquals("", ServiceModeManager.getStatus().getString("lastError"));
    }

    @Test
    public void entryHideFailureIsReportedAndRetried() throws Exception {
        fake.entryFailures = 1;
        JSONObject result = startHidden(new JSONArray(), null);

        assertFalse(result.optBoolean("success"));
        JSONObject status = ServiceModeManager.getStatus();
        assertFalse(status.getBoolean("entryHidden"));
        assertTrue(status.getString("lastError"), status.getString("lastError").length() > 0);
        assertFalse(status.getString("lastError").startsWith("service_mode."));
        assertTrue(status.getBoolean("active"));

        ServiceModeManager.tickForTest();
        assertEquals(2, count(fake.calls, "entry:hide"));
        status = ServiceModeManager.getStatus();
        assertTrue(status.getBoolean("entryHidden"));
        assertEquals("", status.getString("lastError"));
    }

    @Test
    public void tickReassertsHideSteps() throws Exception {
        startHidden(new JSONArray(), null);
        int hides = count(fake.calls, "entry:hide");
        int puts = count(fake.calls, "putGlobal:" + GLOBAL + "=0");

        // Verified: a tick changes nothing.
        ServiceModeManager.tickForTest();
        assertEquals(hides, count(fake.calls, "entry:hide"));
        assertEquals(puts, count(fake.calls, "putGlobal:" + GLOBAL + "=0"));

        // Something turned both back: the setting is put back at the next tick, the entry once it is checked again
        // (at most a minute after it was last found off).
        fake.entry = 0;
        fake.global = null;
        fake.elapsed += ServiceModeManager.ENTRY_VERIFY_MS;
        ServiceModeManager.tickForTest();
        assertEquals(hides + 1, count(fake.calls, "entry:hide"));
        assertEquals(puts + 1, count(fake.calls, "putGlobal:" + GLOBAL + "=0"));
        assertEquals(2, fake.entry);
        assertEquals("0", fake.global);
    }

    @Test
    public void entryIsVerifiedAboutOnceAMinute() throws Exception {
        // Each check is a content call (an app_process) under the manager's lock: once found off it is asked again
        // after a minute, and at the very next tick after any hide or failure.
        startHidden(new JSONArray(), null);
        fake.calls.clear();
        tickAfter(15_000L);
        assertEquals("right after its hide, checked again", 1, count(fake.calls, "entryState"));
        tickAfter(15_000L);
        tickAfter(15_000L);
        tickAfter(15_000L);
        assertEquals("found off 45 s ago: not asked", 1, count(fake.calls, "entryState"));
        tickAfter(15_000L);
        assertEquals("a minute on", 2, count(fake.calls, "entryState"));
        assertTrue(ServiceModeManager.getStatus().getBoolean("entryHidden"));

        // Turned back on meanwhile: that check finds it, it is hidden again, and checked again at the next tick.
        fake.entry = 0;
        tickAfter(ServiceModeManager.ENTRY_VERIFY_MS);
        assertEquals(3, count(fake.calls, "entryState"));
        assertEquals(1, count(fake.calls, "entry:hide"));
        tickAfter(15_000L);
        assertEquals(4, count(fake.calls, "entryState"));
        assertEquals(1, count(fake.calls, "entry:hide"));

        // A hide that fails is asked again at the next tick.
        fake.entry = 0;
        fake.entryFailures = 1;
        tickAfter(ServiceModeManager.ENTRY_VERIFY_MS);
        assertEquals(2, count(fake.calls, "entry:hide"));
        assertFalse(ServiceModeManager.getStatus().getString("lastError").isEmpty());
        tickAfter(15_000L);
        assertEquals(3, count(fake.calls, "entry:hide"));
        assertEquals(2, fake.entry);
        assertEquals("", ServiceModeManager.getStatus().getString("lastError"));
        // End always asks: the entry is put back whatever was last verified.
        fake.calls.clear();
        ServiceModeManager.endServiceMode("phone");
        assertTrue(fake.calls.contains("entryState"));
        assertEquals(0, fake.entry);
    }

    private void tickAfter(long ms) {
        fake.elapsed += ms;
        ServiceModeManager.tickForTest();
    }

    @Test
    public void taskRemovalFailureIsRetried() throws Exception {
        // The app turned its entry off, but a task of it stayed in Recents.
        fake.taskFailures = 1;
        startHidden(new JSONArray(), null);

        JSONObject status = ServiceModeManager.getStatus();
        assertTrue("the icon counts as hidden", status.getBoolean("entryHidden"));
        assertTrue(status.getString("lastError"), status.getString("lastError").contains(FakePlatform.TASK_ERROR));
        assertEquals(1, count(fake.calls, "entry:hide"));

        // The entry already reads off, yet the next tick asks again (hide is idempotent); now every task goes.
        ServiceModeManager.tickForTest();
        assertEquals(2, count(fake.calls, "entry:hide"));
        status = ServiceModeManager.getStatus();
        assertTrue(status.getBoolean("entryHidden"));
        assertEquals("", status.getString("lastError"));

        // Done: it stops asking.
        ServiceModeManager.tickForTest();
        assertEquals(2, count(fake.calls, "entry:hide"));
    }

    // ---- End ----

    @Test
    public void restoresUnsetGlobalByDeleting() throws Exception {
        fake.global = null;
        startHidden(new JSONArray(), null);
        assertEquals("0", fake.global);

        JSONObject result = ServiceModeManager.endServiceMode();
        assertTrue(result.toString(), result.optBoolean("success"));
        assertTrue(fake.calls.contains("deleteGlobal:" + GLOBAL));
        assertFalse(fake.calls.contains("putGlobal:" + GLOBAL + "=1"));
        assertEquals(null, fake.global);
    }

    @Test
    public void restoresPreviousGlobalValue() throws Exception {
        fake.global = "1";
        startHidden(new JSONArray(), null);

        ServiceModeManager.endServiceMode("phone");
        assertTrue(fake.calls.contains("putGlobal:" + GLOBAL + "=1"));
        assertFalse(fake.calls.contains("deleteGlobal:" + GLOBAL));
        assertEquals("1", fake.global);
    }

    @Test
    public void endRetriesEntryShowUntilVerified() throws Exception {
        startHidden(new JSONArray(), null);
        fake.showFailures = 2;

        JSONObject result = ServiceModeManager.endServiceMode();
        assertFalse(result.optBoolean("success"));
        assertTrue(saved().getBoolean("ending"));
        assertTrue(saved().getBoolean("enabled"));
        assertTrue(ServiceModeManager.getStatus().getBoolean("restoring"));
        assertFalse("the gates are off while it restores", ServiceVisit.isHidden());

        ServiceModeManager.tickForTest();
        assertTrue(saved().getBoolean("ending"));
        assertEquals(2, fake.entry);

        ServiceModeManager.tickForTest();
        assertFalse(saved().getBoolean("enabled"));
        assertEquals(3, count(fake.calls, "entry:show:0"));
        assertEquals(0, fake.entry);
        assertEquals("", ServiceModeManager.getStatus().getString("lastError"));
    }

    @Test
    public void endSendsShowWhenStateUnknown() throws Exception {
        startHidden(new JSONArray(), null);
        // The app can't say what state its entry is in: End asks it to show anyway, and takes its answer.
        fake.entryUnknown = true;

        JSONObject result = ServiceModeManager.endServiceMode();

        assertTrue(result.toString(), result.optBoolean("success"));
        assertEquals(1, count(fake.calls, "entry:show:0"));
        assertEquals(0, fake.entry);
        assertFalse(saved().getBoolean("enabled"));
    }

    @Test
    public void statusTellsWhatIsStillHiddenWhileItRestores() throws Exception {
        fake.addApp(APP, 0);
        startHidden(new JSONArray().put(APP), null);
        fake.showFailures = 1;
        fake.failingCommand = "pm default-state";

        ServiceModeManager.endServiceMode();
        JSONObject status = ServiceModeManager.getStatus();
        assertTrue(status.getBoolean("restoring"));
        assertTrue("the icon is still off", status.getBoolean("entryHidden"));

        ServiceModeManager.tickForTest();
        status = ServiceModeManager.getStatus();
        assertTrue(status.getBoolean("restoring"));
        assertFalse("the icon is back while the app still retries", status.getBoolean("entryHidden"));
        assertEquals(0, fake.entry);
        assertTrue(status.getString("lastError").contains(APP));

        fake.failingCommand = null;
        ServiceModeManager.tickForTest();
        assertFalse(saved().getBoolean("enabled"));
        assertEquals(0, (int) fake.apps.get(APP));
    }

    @Test
    public void endRestoresPreviousEntryState() throws Exception {
        fake.entry = 1;
        startHidden(new JSONArray(), null);
        assertEquals(1, saved().getJSONObject("snapshot").getInt("entryState"));

        ServiceModeManager.endServiceMode();
        assertTrue(fake.calls.contains("entry:show:1"));
        assertEquals(1, fake.entry);
    }

    @Test
    public void endOrderIsGatesThenEntryThenGlobalThenApps() throws Exception {
        fake.addApp(APP, 0);
        startHidden(new JSONArray().put(APP), null);
        fake.calls.clear();
        fake.shells.clear();

        ServiceModeManager.endServiceMode();
        int show = fake.calls.indexOf("entry:show:0");
        int global = fake.calls.indexOf("deleteGlobal:" + GLOBAL);
        int app = fake.calls.indexOf("shell:pm default-state  '" + APP + "'");
        assertTrue(fake.calls.toString(), show >= 0 && global > show && app > global);
        assertTrue(fake.gatesOffAtShow);
    }

    @Test
    public void endReasonRecorded() throws Exception {
        startHidden(new JSONArray(), null);
        fake.showFailures = 1;

        ServiceModeManager.endServiceMode("telegram");
        assertEquals("telegram", saved().getString("endReason"));
        assertTrue(alerts().toString(), alerts().get(alerts().size() - 1).startsWith("restoreFailed:"));

        ServiceModeManager.tickForTest();
        assertFalse(saved().getBoolean("enabled"));
        assertEquals("ended:telegram", alerts().get(alerts().size() - 1));

        try {
            ServiceModeManager.endServiceMode("bogus");
            fail("an unknown end reason must be refused");
        } catch (IllegalArgumentException expected) {
            // refused
        }
    }

    @Test
    public void expiryEndsTheVisitWithOneExpiredAlert() throws Exception {
        JSONObject result = startHidden(new JSONArray(), null);
        long endsAt = result.getLong("endsAtEpochMs");
        assertEquals("started:" + endsAt, alerts().get(0));

        fake.now = endsAt + 1L;
        fake.elapsed += 3L * 24 * 60 * 60 * 1000;
        ServiceModeManager.tickForTest();

        assertFalse(saved().getBoolean("enabled"));
        assertEquals(Arrays.asList("started:" + endsAt, "expired"), alerts());
        assertEquals(0, fake.entry);
        assertEquals(null, fake.global);
        assertFalse(ServiceVisit.isHidden());
    }

    // ---- Rescue guard ----

    @Test
    public void hiddenNeverWritesPublicRescueCopy() throws Exception {
        fake.addApp(APP, 0);
        startHidden(new JSONArray().put(APP), null);
        ServiceModeManager.tickForTest();
        ServiceModeManager.endServiceMode();

        assertFalse(fake.shells.isEmpty());
        for (String command : fake.shells) {
            assertFalse(command, command.contains("/sdcard/Download"));
        }
    }

    @Test
    public void rescueScriptRestoresGlobal() throws Exception {
        fake.global = null;
        startHidden(new JSONArray(), null);
        String guard = guardCommand();
        assertTrue(guard, guard.contains("settings delete global " + GLOBAL));
        assertTrue(guard.contains(ScratchRoot.path("overdrive-service-mode-rescue.sh")));
        ServiceModeManager.endServiceMode();

        fake.reset();
        fake.global = "1";
        startHidden(new JSONArray(), null);
        guard = guardCommand();
        assertTrue(guard, guard.contains("settings put global " + GLOBAL + " "));
        assertFalse(guard.contains("settings delete global"));
    }

    @Test
    public void rescueRestoresLauncherIcon() throws Exception {
        String icon = "content call --uri content://com.overdrive.launcher.bundle --method setIconEntry --arg on";
        fake.addApp(APP, 0);
        startHidden(new JSONArray().put(APP), null);
        String guard = guardCommand();
        assertTrue(guard, guard.contains(icon));
        // A launcher that is absent, or shows its icon already, fails nothing: the rescue's result stays the apps'.
        assertFalse(guard, guard.contains(icon + " || code=1"));
        assertTrue(guard, guard.indexOf(icon) < guard.indexOf("exit $code"));
        // HOME is left to the head unit's own home.
        assertFalse(guard, guard.contains("setHomeEntry"));
        ServiceModeManager.endServiceMode();

        // A visit without Hide OverDrive writes today's script.
        fake.reset();
        fake.addApp(APP, 0);
        assertTrue(ServiceModeManager.startServiceMode(
                tomorrow(), new JSONArray().put(APP), new JSONArray().put("keymap")).optBoolean("success"));
        guard = guardCommand();
        assertFalse(guard, guard.contains("setIconEntry"));
        assertEquals(todaysGuardCommand(
                new JSONArray().put(new JSONObject().put("package", APP).put("state", 0)), -1), guard);
    }

    @Test
    public void rescueBringsOverDrivesOwnEntryBack() throws Exception {
        // OverDrive still installed but its daemon down: run by hand, the rescue asks the app to show its own entry
        // again, in the visit's user. Uninstalled, the call just fails: it never fails the rescue.
        String show = "content call --uri content://com.overdrive.app.rails --method serviceVisit --arg show"
                + " >/dev/null 2>&1";
        fake.addApp(APP, 0);
        startHidden(new JSONArray().put(APP), null);
        String guard = guardCommand();
        assertTrue(guard, guard.contains(show));
        assertFalse(guard, guard.contains(show + " || code=1"));
        assertTrue(guard, guard.indexOf(show) < guard.indexOf("exit $code"));
        ServiceModeManager.endServiceMode();

        fake.reset();
        fake.user = 10;
        fake.addApp(APP, 0);
        startHidden(new JSONArray().put(APP), null);
        assertTrue(guardCommand().contains("content call --user 10 --uri content://com.overdrive.app.rails --method"
                + " serviceVisit --arg show >/dev/null 2>&1"));
        ServiceModeManager.endServiceMode();

        // A visit without Hide OverDrive never touched the entry.
        fake.reset();
        fake.addApp(APP, 0);
        assertTrue(ServiceModeManager.startServiceMode(
                tomorrow(), new JSONArray().put(APP), new JSONArray().put("keymap")).optBoolean("success"));
        assertFalse(guardCommand().contains("serviceVisit"));
    }

    // ---- A visit without Hide OverDrive ----

    @Test
    public void partialVisitUnchanged() throws Exception {
        for (JSONObject options : Arrays.asList(null, new JSONObject().put("hidden", false))) {
            fake.reset();
            fake.addApp(APP, 0);
            JSONObject result = options == null
                    ? ServiceModeManager.startServiceMode(
                            tomorrow(), new JSONArray().put(APP), new JSONArray().put("keymap"))
                    : ServiceModeManager.startServiceMode(
                            tomorrow(), new JSONArray().put(APP), new JSONArray().put("keymap"), options);
            assertTrue(result.toString(), result.optBoolean("success"));
            assertFalse(ServiceVisit.isHidden());
            assertTrue(ServiceModeFeatureGate.isPaused("keymap"));
            assertFalse(ServiceModeFeatureGate.isPaused("automations"));
            ServiceModeManager.tickForTest();
            assertTrue(ServiceModeManager.endServiceMode().optBoolean("success"));

            JSONArray originals = new JSONArray().put(new JSONObject().put("package", APP).put("state", 0));
            assertEquals(Arrays.asList(
                    todaysGuardCommand(originals, -1),
                    "pm disable-user  '" + APP + "'",
                    "pm default-state  '" + APP + "'",
                    "rm -f " + quote(ScratchRoot.path("overdrive-service-mode-active"))
                            + " " + quote("/sdcard/Download/OverDrive-ServiceMode-restore.sh")
                            + " " + quote(ScratchRoot.path("overdrive-service-mode-guard.sh"))
                            + " " + quote(ScratchRoot.path("overdrive-service-mode-rescue.sh"))),
                    fake.shells);
            for (int i = 0; i < fake.calls.size(); i++) {
                String call = fake.calls.get(i);
                assertFalse(call, call.startsWith("entry") || call.contains("Global"));
                if (call.equals("write:serviceMode")) {
                    for (String field : Arrays.asList("hidden", "keep", "snapshot", "entryHidden")) {
                        assertFalse(field, fake.writes.get(i).has(field));
                    }
                }
            }
            assertTrue(alerts().toString(), alerts().isEmpty());
        }
    }

    // ---- Another user ----

    @Test
    public void endReenablesTheAppsInTheTargetUser() throws Exception {
        // A head unit whose system user runs headless: the visit acts in the driver's user (10), and every read of an
        // app's state is that user's too. Core's own user's copy says enabled throughout and is never read or changed.
        for (boolean hidden : new boolean[] {false, true}) {
            fake.reset();
            fake.user = 10;
            fake.addApp(APP, 0);
            fake.coresApps.put(APP, 0);
            JSONObject started = hidden
                    ? startHidden(new JSONArray().put(APP), null)
                    : ServiceModeManager.startServiceMode(tomorrow(), new JSONArray().put(APP),
                            new JSONArray().put("keymap"));
            assertTrue(started.toString(), started.optBoolean("success"));
            assertEquals(10, saved().getInt("targetUser"));
            assertEquals("disabled in the driver's user", 3, (int) fake.apps.get(APP));

            ServiceModeManager.tickForTest();
            ServiceModeManager.tickForTest();
            assertEquals("read back as disabled there: not disabled again at every tick", 1,
                    count(fake.shells, "pm disable-user --user 10 " + quote(APP)));

            JSONObject ended = ServiceModeManager.endServiceMode();
            assertTrue(ended.toString(), ended.optBoolean("success"));
            assertEquals("End re-enables it in the driver's user", 0, (int) fake.apps.get(APP));
            assertTrue(fake.shells.toString(), fake.shells.contains("pm default-state --user 10 " + quote(APP)));
            assertEquals(0, (int) fake.coresApps.get(APP));
            for (String command : fake.shells) {
                if (command.startsWith("pm ")) assertTrue(command, command.contains(" --user 10 "));
            }
            assertFalse(saved().getBoolean("enabled"));
        }
    }

    @Test
    public void shellReadAppsAreCheckedAboutOnceAMinute() throws Exception {
        // Another user below Android 11: each read of an app is a dumpsys under the manager's lock. Found disabled, it
        // is read again after a minute; at once after any change; End always reads.
        fake.user = 10;
        fake.cheapReads = false;
        fake.addApp(APP, 0);
        assertTrue(ServiceModeManager.startServiceMode(tomorrow(), new JSONArray().put(APP),
                new JSONArray().put("keymap")).optBoolean("success"));
        assertEquals(3, (int) fake.apps.get(APP));
        fake.appReads = 0;
        tickAfter(15_000L);
        assertEquals("right after the disable, checked", 1, fake.appReads);
        tickAfter(15_000L);
        tickAfter(15_000L);
        tickAfter(15_000L);
        assertEquals("found disabled 45 s ago: not read", 1, fake.appReads);
        tickAfter(15_000L);
        assertEquals("a minute on", 2, fake.appReads);
        // Turned back on meanwhile: that read finds it, it is disabled again, and checked at the next tick.
        fake.apps.put(APP, 0);
        tickAfter(ServiceModeManager.APP_VERIFY_MS);
        assertEquals(3, (int) fake.apps.get(APP));
        assertEquals(2, count(fake.shells, "pm disable-user --user 10 " + quote(APP)));
        int before = fake.appReads;
        tickAfter(15_000L);
        assertEquals(before + 1, fake.appReads);
        // End reads whatever was verified, and puts it back.
        before = fake.appReads;
        assertTrue(ServiceModeManager.endServiceMode().optBoolean("success"));
        assertTrue(fake.appReads > before);
        assertEquals(0, (int) fake.apps.get(APP));

        // Read in process (the head unit's own user, or Android 11 on): every tick, as before.
        fake.reset();
        fake.addApp(APP, 0);
        assertTrue(ServiceModeManager.startServiceMode(tomorrow(), new JSONArray().put(APP),
                new JSONArray().put("keymap")).optBoolean("success"));
        fake.appReads = 0;
        for (int i = 0; i < 4; i++) tickAfter(15_000L);
        assertEquals(4, fake.appReads);
        ServiceModeManager.endServiceMode();
    }

    // ---- Restart mid-visit ----

    @Test
    public void startRestoresHiddenGateBeforeAnyRequest() throws Exception {
        fake.sections.put("serviceMode", savedHiddenVisit(fake.now + 2L * DAY));

        ServiceModeManager.start();
        assertTrue(ServiceVisit.isHidden());
        assertFalse(ServiceVisit.keeps(ServiceVisit.KEEP_DASHCAM));
        assertTrue(ServiceModeFeatureGate.isPaused("keymap"));
        // Only the saved state was read: nothing was changed to get there.
        assertTrue(fake.shells.isEmpty());
        assertFalse(fake.calls.contains("entry:hide"));
    }

    @Test
    public void startRetriesAfterReadError() throws Exception {
        // A hidden visit saved before the restart, while the first reads of it fail.
        fake.sections.put("serviceMode", savedHiddenVisit(fake.now + 2L * DAY));
        fake.readFailures = 2;

        ServiceModeManager.start();
        assertFalse("nothing was read yet", ServiceVisit.isHidden());
        assertEquals(2_000L, ServiceModeManager.pendingReadRetryMsForTest());

        assertTrue(ServiceModeManager.runReadRetryForTest());
        assertFalse(ServiceVisit.isHidden());
        assertEquals(2_000L, ServiceModeManager.pendingReadRetryMsForTest());

        assertTrue(ServiceModeManager.runReadRetryForTest());
        assertTrue("read at last: the gates are on", ServiceVisit.isHidden());
        assertTrue(ServiceModeFeatureGate.isPaused("keymap"));
        assertEquals(-1L, ServiceModeManager.pendingReadRetryMsForTest());
        assertFalse(ServiceModeManager.runReadRetryForTest());
    }

    @Test
    public void readRetrySlowsDownAfterAMinute() throws Exception {
        fake.readFailures = 1_000;
        ServiceModeManager.start();
        for (int i = 0; i < 30; i++) {
            assertEquals("retry " + i, 2_000L, ServiceModeManager.pendingReadRetryMsForTest());
            assertTrue(ServiceModeManager.runReadRetryForTest());
        }
        // Then at the worker's own interval, until it reads.
        assertEquals(15_000L, ServiceModeManager.pendingReadRetryMsForTest());
        fake.readFailures = 0;
        assertTrue(ServiceModeManager.runReadRetryForTest());
        assertEquals(-1L, ServiceModeManager.pendingReadRetryMsForTest());
    }

    // ---- Alerts ----

    @Test
    public void alertsNeverRunOnCallerThread() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        // Counted down once the alert thread holds the first alert: the visit's own threads never wait for it.
        CountDownLatch firstHeld = new CountDownLatch(1);
        List<String> seen = new CopyOnWriteArrayList<>();
        Set<String> threads = Collections.synchronizedSet(new HashSet<>());
        ServiceVisitAlerts.sinkForTest(new ServiceVisitAlerts.Sink() {
            private void hold(String alert) {
                threads.add(Thread.currentThread().getName());
                seen.add(alert);
                firstHeld.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                }
            }
            @Override public void started(long endsAtEpochMs) { hold("started"); }
            @Override public void ended(String reason) { hold("ended:" + reason); }
            @Override public void expired() { hold("expired"); }
            @Override public void restoreFailed(String error) { hold("restoreFailed"); }
        });

        long begin = System.nanoTime();
        startHidden(new JSONArray(), null);
        fake.showFailures = 1;
        ServiceModeManager.endServiceMode("phone");
        ServiceModeManager.tickForTest();
        long tookMs = (System.nanoTime() - begin) / 1_000_000L;

        // Start, a failed End and its retry all finished while the sink was stuck on the first alert. The alert thread
        // may reach the sink only now: wait (bounded) until it holds that first alert, then nothing else has arrived.
        assertFalse(saved().getBoolean("enabled"));
        assertTrue("the first alert reached the sink", firstHeld.await(10, TimeUnit.SECONDS));
        assertEquals(Collections.singletonList("started"), seen);
        assertTrue("the visit waited " + tookMs + " ms for its alerts", tookMs < 5_000L);

        release.countDown();
        ServiceVisitAlerts.drainForTest();
        assertEquals(Arrays.asList("started", "restoreFailed", "ended:phone"), seen);
        assertEquals(Collections.singleton("ServiceVisitAlerts"), threads);
    }

    // ---- The app-info icons setting ----

    @Test
    public void globalSkippedBelowAndroid10() throws Exception {
        // Android 9 adds no "App info" icons (LauncherApps does so from Android 10): there is nothing to suppress,
        // so the setting is never read, written, restored or put in the rescue script.
        fake.sdk = 28;
        fake.global = "1";
        fake.addApp(APP, 0);
        JSONObject result = startHidden(new JSONArray().put(APP), null);
        assertTrue(result.toString(), result.optBoolean("success"));
        JSONObject snapshot = saved().getJSONObject("snapshot");
        assertFalse(snapshot.getBoolean("globalApplies"));
        assertFalse(snapshot.has("showHiddenIconApps"));
        assertTrue(ServiceModeManager.getStatus().getBoolean("entryHidden"));
        String guard = guardCommand();
        assertFalse(guard, guard.contains("settings "));

        ServiceModeManager.tickForTest();
        assertTrue(ServiceModeManager.endServiceMode().optBoolean("success"));
        assertFalse(saved().getBoolean("enabled"));
        assertEquals(0, fake.entry);
        for (String call : fake.calls) {
            assertFalse(call, call.contains("Global"));
        }
        assertEquals("1", fake.global);
    }

    @Test
    public void globalUsedFromAndroid10() throws Exception {
        fake.sdk = 29;
        fake.global = null;
        JSONObject result = startHidden(new JSONArray(), null);
        assertTrue(result.toString(), result.optBoolean("success"));
        JSONObject snapshot = saved().getJSONObject("snapshot");
        assertTrue(snapshot.getBoolean("globalApplies"));
        assertTrue(snapshot.has("showHiddenIconApps") && snapshot.isNull("showHiddenIconApps"));
        assertTrue(fake.calls.contains("putGlobal:" + GLOBAL + "=0"));
        assertTrue(guardCommand().contains("settings delete global " + GLOBAL));

        assertTrue(ServiceModeManager.endServiceMode().optBoolean("success"));
        assertTrue(fake.calls.contains("deleteGlobal:" + GLOBAL));
        assertEquals(null, fake.global);
        assertFalse(saved().getBoolean("enabled"));
    }

    @Test
    public void globalReadUsesDaemonSafePath() throws Exception {
        // A UID-2000 daemon's own resolver can't reach SettingsProvider: the head unit reads through its external
        // access as the shell (BarSystem.globalGet), which answers null only for an unset value and throws when the
        // provider can't be reached. Writes stay on the settings command.
        String platform = read("app/src/main/java/com/overdrive/app/server/ServiceModePlatform.java");
        String device = platform.substring(platform.indexOf("final class Device implements ServiceModePlatform {"));
        assertTrue(device.contains("static final GlobalReader HEAD_UNIT_GLOBALS = BarSystem::globalGet;"));
        assertTrue(body(device, "private Device() {", "        ").contains("HEAD_UNIT_GLOBALS"));
        assertFalse(platform.contains("Settings.Global.getString("));
        String getGlobal = body(device, "public String getGlobal(String name)", "        ");
        assertTrue(getGlobal, getGlobal.contains("globals.get(name)"));
        assertFalse(getGlobal, getGlobal.contains("shell"));
        String bar = read("app/src/main/java/com/overdrive/app/rails/bar/BarSystem.java");
        String globalGet = body(bar, "public static String globalGet(String name) throws Exception {", "    ");
        assertTrue(globalGet, globalGet.contains("settingsCall(\"GET_global\", name, null)"));
        assertTrue(bar.contains("throw new IllegalStateException(\"SettingsProvider unavailable\");"));
    }

    @Test
    public void unreadableGlobalThrowsNotUnset() throws Exception {
        // The head unit's own reader, where SettingsProvider can't be reached (off a head unit): it throws, it never
        // answers "unset".
        try {
            String value = ServiceModePlatform.Device.HEAD_UNIT_GLOBALS.get(GLOBAL);
            fail("an unreachable SettingsProvider must throw, not read as " + value);
        } catch (Exception expected) {
            // unreadable
        }

        Map<String, String> provider = new HashMap<>();
        provider.put(GLOBAL, "1");
        List<String> written = new ArrayList<>();
        boolean[] reachable = {false};
        fake.globals = new ServiceModePlatform.Device(command -> {
            written.add(command);
            String[] words = command.split(" ");
            if (command.startsWith("settings put global ")) provider.put(words[3], unquote(words[4]));
            if (command.startsWith("settings delete global ")) provider.remove(words[3]);
            return new ServiceModePlatform.Shell(true, "");
        }, name -> {
            if (!reachable[0]) throw new IllegalStateException("SettingsProvider unavailable");
            return provider.get(name);
        });

        // Unreadable before the visit: the start is refused and nothing is recorded, so no End can put back "unset".
        JSONObject refused = startHidden(new JSONArray(), null);
        assertFalse(refused.optBoolean("success"));
        assertEquals(Messages.get("service_mode.snapshot_failed", "SettingsProvider unavailable"),
                refused.optString("error"));
        assertFalse(fake.sections.containsKey("serviceMode"));
        assertTrue(written.toString(), written.isEmpty());
        assertEquals("1", provider.get(GLOBAL));

        // Unreadable during End: the old value is written back, but only a read verifies it; until then it retries,
        // and the value that was set is never deleted.
        reachable[0] = true;
        assertTrue(startHidden(new JSONArray(), null).optBoolean("success"));
        assertEquals("1", saved().getJSONObject("snapshot").getString("showHiddenIconApps"));
        assertEquals("0", provider.get(GLOBAL));
        reachable[0] = false;
        assertFalse(ServiceModeManager.endServiceMode().optBoolean("success"));
        assertTrue(saved().getBoolean("ending"));
        reachable[0] = true;
        ServiceModeManager.tickForTest();
        assertFalse(saved().getBoolean("enabled"));
        assertEquals("1", provider.get(GLOBAL));
        for (String command : written) {
            assertFalse(command, command.startsWith("settings delete global"));
        }
    }

    @Test
    public void endReadBackSurvivesNoisyWrite() throws Exception {
        // The settings command prints a linker warning (its stderr is merged) and still works: only its exit code
        // counts, and the value is read back from the settings provider, never from that output.
        Map<String, String> provider = new HashMap<>();
        provider.put(GLOBAL, "1");
        String warning = "WARNING: linker: libandroid_runtime.so: unused DT entry";
        fake.globals = new ServiceModePlatform.Device(command -> {
            String[] words = command.split(" ");
            if (command.startsWith("settings put global ")) provider.put(words[3], unquote(words[4]));
            if (command.startsWith("settings delete global ")) provider.remove(words[3]);
            if (command.startsWith("settings get global ")) {
                return new ServiceModePlatform.Shell(true, warning + "\n" + provider.get(words[3]));
            }
            return new ServiceModePlatform.Shell(true, warning);
        }, provider::get);

        JSONObject result = startHidden(new JSONArray(), null);
        assertTrue(result.toString(), result.optBoolean("success"));
        assertEquals("0", provider.get(GLOBAL));
        assertEquals("1", saved().getJSONObject("snapshot").getString("showHiddenIconApps"));

        JSONObject end = ServiceModeManager.endServiceMode();
        assertTrue(end.toString(), end.optBoolean("success"));
        assertEquals("1", provider.get(GLOBAL));
    }

    // ---- Status ----

    @Test
    public void statusReportsHiddenVisit() throws Exception {
        assertFalse(ServiceModeManager.isHiddenVisit());
        startHidden(new JSONArray(), new JSONObject().put("alerts", false));

        JSONObject status = ServiceModeManager.getStatus();
        assertTrue(status.getBoolean("hidden"));
        assertTrue(status.getBoolean("entryHidden"));
        assertFalse(status.getBoolean("alertsKept"));
        JSONObject keep = status.getJSONObject("keep");
        assertTrue(keep.getBoolean("dashcam"));
        assertFalse(keep.getBoolean("cabin_audio"));
        assertFalse(keep.getBoolean("alerts"));
        JSONObject snapshot = status.getJSONObject("snapshot");
        assertEquals(0, snapshot.getInt("entryState"));
        assertTrue(snapshot.has("showHiddenIconApps") && snapshot.isNull("showHiddenIconApps"));
        assertTrue(ServiceModeManager.isHiddenVisit());
        assertTrue("alerts off: none sent", alerts().isEmpty());

        ServiceModeManager.endServiceMode();
        status = ServiceModeManager.getStatus();
        assertFalse(status.getBoolean("hidden"));
        assertFalse(status.getBoolean("entryHidden"));
        assertFalse(ServiceModeManager.isHiddenVisit());
        assertTrue(alerts().isEmpty());
    }

    // ---- Preset ----

    @Test
    public void presetSurvivesEnd() throws Exception {
        fake.addApp(APP, 0);
        startHidden(new JSONArray().put(APP), new JSONObject().put("cabin_audio", true));
        JSONObject preset = fake.sections.get("serviceModePreset");
        assertNotNull(preset);

        ServiceModeManager.endServiceMode();
        assertFalse(saved().getBoolean("enabled"));
        preset = ServiceModeManager.getPreset();
        assertTrue(preset.getBoolean("hidden"));
        assertTrue(preset.getJSONObject("keep").getBoolean("cabin_audio"));
        assertEquals(Collections.singletonList(APP), strings(preset.getJSONArray("hiddenPackages")));
        assertEquals(1, preset.getInt("days"));
        assertEquals(Arrays.asList(87, 87, 87, 88, 88, 88), ints(preset.getJSONArray("exitKeys")));
        assertNotNull(fake.sections.get("serviceModePreset"));
    }

    @Test
    public void savePresetValidatesAndKeepsTheRest() throws Exception {
        JSONObject defaults = ServiceModeManager.getPreset();
        assertFalse(defaults.getBoolean("hidden"));
        assertEquals(Arrays.asList(87, 87, 87, 88, 88, 88), ints(defaults.getJSONArray("exitKeys")));

        JSONObject saved = ServiceModeManager.savePreset(new JSONObject()
                .put("exitKeys", new JSONArray().put(24).put(25).put(24)));
        assertEquals(Arrays.asList(24, 25, 24), ints(saved.getJSONArray("exitKeys")));
        assertFalse(saved.getBoolean("hidden"));
        // A start keeps the combo the owner chose.
        startHidden(new JSONArray(), null);
        assertEquals(Arrays.asList(24, 25, 24), ints(ServiceModeManager.getPreset().getJSONArray("exitKeys")));

        for (JSONObject bad : Arrays.asList(
                new JSONObject().put("bogus", 1),
                new JSONObject().put("exitKeys", new JSONArray()),
                new JSONObject().put("exitKeys", new JSONArray().put("x")),
                new JSONObject().put("days", 0),
                new JSONObject().put("keep", new JSONObject().put("alerts", "no")),
                new JSONObject().put("disabledFeatures", new JSONArray().put("nope")))) {
            try {
                ServiceModeManager.savePreset(bad);
                fail("refused: " + bad);
            } catch (IllegalArgumentException expected) {
                // refused
            }
        }
    }

    @Test
    public void partialStartKeepsPresetKeep() throws Exception {
        fake.addApp(APP, 0);
        ServiceModeManager.savePreset(new JSONObject()
                .put("keep", new JSONObject().put("cabin_audio", true).put("alerts", false)));

        ServiceModeManager.startServiceMode(tomorrow(), new JSONArray().put(APP), new JSONArray());
        JSONObject keep = ServiceModeManager.getPreset().getJSONObject("keep");
        assertTrue(keep.getBoolean("cabin_audio"));
        assertFalse(keep.getBoolean("alerts"));
        ServiceModeManager.endServiceMode();

        // A hidden start without keep options runs on the defaults, and the saved choice still stays.
        startHidden(new JSONArray(), null);
        assertFalse(ServiceModeManager.getStatus().getJSONObject("keep").getBoolean("cabin_audio"));
        keep = ServiceModeManager.getPreset().getJSONObject("keep");
        assertTrue(keep.getBoolean("cabin_audio"));
        assertFalse(keep.getBoolean("alerts"));
        assertTrue(ServiceModeManager.getPreset().getBoolean("hidden"));
        ServiceModeManager.endServiceMode();

        // A start that carries keep options saves them.
        startHidden(new JSONArray(), new JSONObject().put("dashcam", false));
        keep = ServiceModeManager.getPreset().getJSONObject("keep");
        assertFalse(keep.getBoolean("dashcam"));
        assertFalse(keep.getBoolean("cabin_audio"));
        assertTrue(keep.getBoolean("alerts"));
    }

    @Test
    public void savePresetDuringVisitAcceptsVisitApps() throws Exception {
        fake.addApp(APP, 0);
        fake.addApp("com.example.other", 0);
        startHidden(new JSONArray().put(APP), null);
        assertFalse("a hidden app is not launchable now", fake.isLaunchable(APP));

        JSONObject preset = ServiceModeManager.savePreset(new JSONObject()
                .put("hiddenPackages", new JSONArray().put(APP).put("com.example.other")));
        assertEquals(Arrays.asList(APP, "com.example.other"), strings(preset.getJSONArray("hiddenPackages")));
        ServiceModeManager.endServiceMode();

        // An app already in the preset stays acceptable while something else keeps it disabled.
        fake.addApp("com.example.parked", 3);
        fake.sections.put("serviceModePreset", new JSONObject()
                .put("hiddenPackages", new JSONArray().put("com.example.parked")));
        preset = ServiceModeManager.savePreset(new JSONObject()
                .put("hiddenPackages", new JSONArray().put("com.example.parked")));
        assertEquals(Collections.singletonList("com.example.parked"), strings(preset.getJSONArray("hiddenPackages")));

        // An app nobody chose must still be launchable.
        fake.sections.remove("serviceModePreset");
        try {
            ServiceModeManager.savePreset(new JSONObject()
                    .put("hiddenPackages", new JSONArray().put("com.example.unknown")));
            fail("refused: an app that is neither launchable nor chosen");
        } catch (IllegalArgumentException expected) {
            // refused
        }
        // OverDrive's own never pass, not even as a stale entry of the saved preset.
        for (String refused : Arrays.asList("com.overdrive.launcher", "com.overdrive.app")) {
            fake.sections.put("serviceModePreset", new JSONObject()
                    .put("hiddenPackages", new JSONArray().put(refused)));
            try {
                ServiceModeManager.savePreset(new JSONObject().put("hiddenPackages", new JSONArray().put(refused)));
                fail("refused: " + refused);
            } catch (IllegalArgumentException expected) {
                // refused
            }
        }
    }

    @Test
    public void presetSectionRejectedByGenericWriter() throws Exception {
        assertTrue(ServiceModeManager.ownsSection("serviceMode"));
        assertTrue(ServiceModeManager.ownsSection("serviceModePreset"));
        assertFalse(ServiceModeManager.ownsSection("keymap"));

        for (String section : Arrays.asList("serviceMode", "serviceModePreset")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            QualitySettingsApiHandler.handle("POST", "/api/settings/unified", new JSONObject()
                    .put("section", section).put("data", new JSONObject().put("hidden", true)).toString(), out);
            String response = new String(out.toByteArray(), StandardCharsets.UTF_8);
            assertTrue(section + ": " + response, response.startsWith("HTTP/1.1 403"));
        }
        // The app-forwarded section and value writers refuse it too.
        String ipc = read("app/src/main/java/com/overdrive/app/server/SurveillanceIpcServer.java");
        String updateSection = ipc.substring(ipc.indexOf("case \"UPDATE_SECTION\": {"));
        String updateValues = ipc.substring(ipc.indexOf("case \"UPDATE_VALUES\": {"));
        assertTrue(updateSection.indexOf("ServiceModeManager.ownsSection(s)")
                < updateSection.indexOf("UnifiedConfigManager"));
        assertTrue(updateValues.indexOf("ServiceModeManager.ownsSection(s)")
                < updateValues.indexOf("UnifiedConfigManager"));
        assertTrue(updateSection.indexOf("ServiceModeManager.ownsSection(s)") >= 0);
        assertTrue(updateValues.indexOf("ServiceModeManager.ownsSection(s)") >= 0);
    }

    @Test
    public void presetExcludedFromBackup() throws Exception {
        String backup = read("app/src/main/java/com/overdrive/app/config/ConfigBackupService.kt");
        int from = backup.indexOf("private val EXCLUDED_SECTIONS = listOf(");
        assertTrue(from >= 0);
        String excluded = backup.substring(from, backup.indexOf(")", from));
        assertTrue(excluded.contains("\"serviceMode\","));
        assertTrue(excluded.contains("\"serviceModePreset\""));
        // The export drops every excluded section; the import neither reads nor overwrites one.
        String build = backup.substring(backup.indexOf("fun buildBundle("));
        assertTrue(build.contains("for (sec in EXCLUDED_SECTIONS) unified.remove(sec)"));
        assertTrue(backup.contains("if (EXCLUDED_SECTIONS.contains(k)"));
    }

    // ---- The picker ----

    @Test
    public void launcherPackageNotEligible() throws Exception {
        // Refused by name before any package lookup, so it holds whatever PackageManager says about it; the picker
        // list filters through the same check.
        String launcher = read("app/src/main/java/com/overdrive/app/launcher/AppLauncher.java");
        String check = launcher.substring(launcher.indexOf("public static boolean isUserLaunchableApp(String pkg) {"));
        int byName = check.indexOf("OverDriveApps.LAUNCHER.equals(pkg)");
        assertTrue(byName > 0);
        assertTrue(byName < check.indexOf("ShellUser.context("));
        String list = launcher.substring(launcher.indexOf("public static JSONArray listUserLaunchableApps() {"));
        assertTrue(list.indexOf("!isUserLaunchableApp(pkg)") < list.indexOf("byPackage.put(pkg"));

        ServiceModeManager.platformForTest(null);
        assertFalse(AppLauncher.isUserLaunchableApp("com.overdrive.launcher"));
        assertFalse(AppLauncher.isUserLaunchableApp("com.overdrive.app"));
        Set<String> staleList = new HashSet<>(Collections.singletonList("com.overdrive.launcher"));
        try {
            ServiceModeManager.normalizePackages(new JSONArray().put("com.overdrive.launcher"), staleList);
            fail("the OverDrive Launcher must never be picked");
        } catch (IllegalArgumentException expected) {
            assertEquals(Messages.get("service_mode.app_not_eligible", "com.overdrive.launcher"),
                    expected.getMessage());
        }
    }

    // ---- Helpers ----

    /** The alerts told so far, once the alert thread has delivered them. */
    private List<String> alerts() {
        ServiceVisitAlerts.drainForTest();
        return recorded;
    }

    /** A hidden visit saved before a restart, ending at [endsAt] in this boot. */
    private JSONObject savedHiddenVisit(long endsAt) throws Exception {
        return new JSONObject()
                .put("enabled", true)
                .put("ending", false)
                .put("hidden", true)
                .put("keep", new JSONObject().put("dashcam", false))
                .put("startedAtEpochMs", fake.now)
                .put("endsAtEpochMs", endsAt)
                .put("startedAtElapsedMs", fake.elapsed)
                .put("endsAtElapsedMs", fake.elapsed + (endsAt - fake.now))
                .put("bootCount", fake.bootCount)
                .put("hiddenPackages", new JSONArray())
                .put("disabledFeatures", new JSONArray(ALL_BUT_DASHCAM))
                .put("originalStates", new JSONArray())
                .put("snapshot", new JSONObject().put("entryState", 0).put("showHiddenIconApps", JSONObject.NULL))
                .put("entryHidden", true)
                .put("lastError", "");
    }

    private static String unquote(String quoted) {
        return quoted.startsWith("'") && quoted.endsWith("'") ? quoted.substring(1, quoted.length() - 1) : quoted;
    }

    private JSONObject startHidden(JSONArray packages, JSONObject keep) throws Exception {
        JSONObject options = new JSONObject().put("hidden", true);
        if (keep != null) options.put("keep", keep);
        return ServiceModeManager.startServiceMode(tomorrow(), packages, new JSONArray(), options);
    }

    private String tomorrow() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        format.setTimeZone(TimeZone.getDefault());
        return format.format(new Date(fake.now + 24L * 60 * 60 * 1000));
    }

    private JSONObject saved() {
        JSONObject state = fake.sections.get("serviceMode");
        assertNotNull("no Service Mode state was saved", state);
        return state;
    }

    private String guardCommand() {
        for (String command : fake.shells) {
            if (command.contains("overdrive-service-mode-guard.sh") && command.startsWith("umask 077;")) {
                return command;
            }
        }
        throw new AssertionError("no guard command in " + fake.shells);
    }

    private static int count(List<String> calls, String call) {
        int n = 0;
        for (String c : calls) if (c.equals(call)) n++;
        return n;
    }

    private static List<String> strings(JSONArray array) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) out.add(array.optString(i));
        return out;
    }

    private static List<Integer> ints(JSONArray array) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) out.add(array.optInt(i));
        return out;
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /**
     * The guard command a visit without Hide OverDrive wrote before hidden visits existed, frozen here: such a visit
     * must keep issuing exactly this.
     */
    private static String todaysGuardCommand(JSONArray originals, int user) throws Exception {
        String rescueScript = "/sdcard/Download/OverDrive-ServiceMode-restore.sh";
        String privateRescue = ScratchRoot.path("overdrive-service-mode-rescue.sh");
        String guardScript = ScratchRoot.path("overdrive-service-mode-guard.sh");
        String marker = ScratchRoot.path("overdrive-service-mode-active");
        String lock = ScratchRoot.path("overdrive-service-mode-guard.lock");
        String flag = user >= 0 ? "--user " + user : "";
        String aliveTest = "[ -n \"$1\" ] && kill -0 \"$1\" 2>/dev/null"
                + " && tr '\\000' ' ' < \"/proc/$1/cmdline\" 2>/dev/null"
                + " | grep -q 'overdrive-service-mode-guard[.]sh'";
        StringBuilder recovery = new StringBuilder("#!/system/bin/sh\ncode=0\n");
        for (int i = 0; i < originals.length(); i++) {
            JSONObject saved = originals.getJSONObject(i);
            String pkg = saved.getString("package");
            int state = saved.getInt("state");
            recovery.append("pm " + (state == 0 ? "default-state" : "enable") + " " + flag + " " + quote(pkg))
                    .append(" || code=1\n")
                    .append("pm list packages " + flag + " -d 2>/dev/null | grep -qx ")
                    .append(quote("package:" + pkg)).append(" && code=1\n");
        }
        recovery.append("exit $code\n");
        String guardian = "#!/system/bin/sh\n"
                + "umask 077\n"
                + "lock=" + quote(lock) + "\n"
                + "guard_alive() { " + aliveTest + "; }\n"
                + "if ! mkdir \"$lock\" 2>/dev/null; then\n"
                + "  n=0\n"
                + "  while [ \"$n\" -lt 3 ]; do\n"
                + "    pid=$(cat \"$lock/pid\" 2>/dev/null)\n"
                + "    guard_alive \"$pid\" && exit 0\n"
                + "    sleep 1\n"
                + "    n=$((n + 1))\n"
                + "  done\n"
                + "  rm -f \"$lock/pid\"\n"
                + "  rmdir \"$lock\" 2>/dev/null || exit 0\n"
                + "  mkdir \"$lock\" 2>/dev/null || exit 0\n"
                + "fi\n"
                + "echo $$ > \"$lock/pid\" || exit 1\n"
                + "trap 'rm -f \"$lock/pid\"; rmdir \"$lock\" 2>/dev/null' EXIT\n"
                + "while [ -e " + quote(marker) + " ]; do\n"
                + "  if ! pm path " + flag + " com.overdrive.app | grep -q '^package:'; then\n"
                + "    if sh " + quote(privateRescue) + "; then\n"
                + "      rm -f " + quote(marker) + "\n"
                + "      exit 0\n"
                + "    fi\n"
                + "  fi\n"
                + "  sleep 30\n"
                + "done\n";
        return "umask 077; mkdir -p /sdcard/Download && "
                + "printf %s " + quote(recovery.toString()) + " > "
                + quote(rescueScript + ".new") + " && "
                + "mv -f " + quote(rescueScript + ".new") + " "
                + quote(rescueScript) + " && "
                + "printf %s " + quote(recovery.toString()) + " > "
                + quote(privateRescue + ".new") + " && "
                + "mv -f " + quote(privateRescue + ".new") + " "
                + quote(privateRescue) + " && "
                + "printf %s " + quote(guardian) + " > "
                + quote(guardScript + ".new") + " && "
                + "mv -f " + quote(guardScript + ".new") + " "
                + quote(guardScript) + " && "
                + "touch " + quote(marker) + " && "
                + "if guard_alive() { " + aliveTest + "; }; "
                + "guard_alive \"$(cat " + quote(lock + "/pid") + " 2>/dev/null)\"; then :; else "
                + "(nohup sh " + quote(guardScript)
                + " </dev/null >/dev/null 2>&1 & ); fi";
    }

    /** A head unit in memory: OverDrive's entry, the global setting, apps, the saved config and two clocks. */
    private static final class FakePlatform implements ServiceModePlatform {
        final List<String> calls = new ArrayList<>();
        /** The value written at the same index of {@link #calls} (null for every other call). */
        final List<JSONObject> writes = new ArrayList<>();
        final List<String> shells = new ArrayList<>();
        final Map<String, JSONObject> sections = new HashMap<>();
        final Map<String, JSONObject> savedAtEntry = new HashMap<>();
        /** The apps in the user a visit acts in ({@link #user}). */
        final Map<String, Integer> apps = new HashMap<>();
        /** The same apps in core's own user (0), when {@link #user} is another one: never read or changed by a visit. */
        final Map<String, Integer> coresApps = new HashMap<>();
        /** The user a visit acts in (ShellUser.targetUserId): -1 when unknown, the commands then name none. */
        int user = -1;
        /** An app's state is read in process (cheap); false: through the shell (another user below Android 11). */
        boolean cheapReads = true;
        /** Reads of an app's state. */
        int appReads;
        long now = System.currentTimeMillis();
        long elapsed = 5_000_000L;
        final long bootCount = 7L;
        String global;
        boolean globalReadable = true;
        int entry = 0;
        int entryFailures;
        int showFailures;
        /** Hides that turn the entry off but leave a task in Recents, reporting {@link #TASK_ERROR}. */
        int taskFailures;
        static final String TASK_ERROR = "tasks: IllegalArgumentException: task gone";
        /** The app can't say what state its entry is in (the state question gets no answer). */
        boolean entryUnknown;
        /** Shell commands starting with this fail. */
        String failingCommand;
        /** Reads of the serviceMode section that fail before one succeeds. */
        int readFailures;
        /** When set, the global setting goes through it (a Device with test primitives). */
        ServiceModePlatform globals;
        /** The head unit's Android API level. */
        int sdk = 30;
        /** The launcher bundle's word on HOME ({state, stockHome}); null: no answer. */
        JSONObject launcherHome;
        boolean gatedAtHide;
        boolean gatesOffAtShow;
        Boolean automationsPaused;

        void addApp(String pkg, int state) {
            apps.put(pkg, state);
        }

        void reset() {
            calls.clear();
            writes.clear();
            shells.clear();
            savedAtEntry.clear();
            sections.remove("serviceMode");
            apps.clear();
            coresApps.clear();
            user = -1;
            cheapReads = true;
            appReads = 0;
            global = null;
            entry = 0;
            entryFailures = 0;
            showFailures = 0;
            taskFailures = 0;
            entryUnknown = false;
            failingCommand = null;
        }

        private void log(String call) {
            calls.add(call);
            writes.add(null);
        }

        @Override
        public Shell shell(String command) {
            log("shell:" + command);
            shells.add(command);
            if (failingCommand != null && command.startsWith(failingCommand)) return new Shell(false, "Error");
            // pm acts in the user it names: the visit's, or core's own.
            java.util.regex.Matcher named = java.util.regex.Pattern.compile(" --user (\\d+) ").matcher(command);
            int target = named.find() ? Integer.parseInt(named.group(1)) : -1;
            Map<String, Integer> users = target == user ? apps : coresApps;
            for (Map.Entry<String, Integer> app : users.entrySet()) {
                String quoted = quote(app.getKey());
                if (command.startsWith("pm disable-user ") && command.endsWith(quoted)) app.setValue(3);
                if (command.startsWith("pm default-state ") && command.endsWith(quoted)) app.setValue(0);
                if (command.startsWith("pm enable ") && command.endsWith(quoted)) app.setValue(1);
            }
            return new Shell(true, "");
        }

        @Override
        public String getGlobal(String name) throws Exception {
            log("getGlobal:" + name);
            if (globals != null) return globals.getGlobal(name);
            if (!globalReadable) throw new IllegalStateException("settings: no answer");
            return global;
        }

        @Override
        public boolean putGlobal(String name, String value) {
            log("putGlobal:" + name + "=" + value);
            if (globals != null) return globals.putGlobal(name, value);
            global = value;
            return true;
        }

        @Override
        public boolean deleteGlobal(String name) {
            log("deleteGlobal:" + name);
            if (globals != null) return globals.deleteGlobal(name);
            global = null;
            return true;
        }

        @Override
        public int entryState(int user) {
            log("entryState");
            return entryUnknown ? -1 : entry;
        }

        /** The saved Service Mode state when the app was last told [action]: what its next config read sees. */
        JSONObject savedAtEntry(String action) {
            JSONObject saved = savedAtEntry.get(action);
            assertNotNull("the app was never told " + action, saved);
            return saved;
        }

        @Override
        public Entry entry(int user, String action, int state) {
            JSONObject saved = sections.get("serviceMode");
            try {
                savedAtEntry.put(action, saved == null ? new JSONObject() : new JSONObject(saved.toString()));
            } catch (Exception impossible) {
                throw new AssertionError(impossible);
            }
            if ("hide".equals(action)) {
                log("entry:hide");
                gatedAtHide = ServiceVisit.isHidden();
                if (entryFailures > 0) {
                    entryFailures--;
                    return new Entry(false, entry, "the app did not answer");
                }
                entry = 2;
                if (taskFailures > 0) {
                    taskFailures--;
                    return new Entry(true, entry, TASK_ERROR);
                }
            } else {
                log("entry:show:" + state);
                gatesOffAtShow = !ServiceVisit.isHidden();
                if (showFailures > 0) {
                    showFailures--;
                    return new Entry(false, entry, "the app did not answer");
                }
                entry = state;
            }
            return new Entry(true, entry, "");
        }

        @Override public long now() { return now; }
        @Override public long elapsedRealtime() { return elapsed; }
        @Override public long bootCount() { return bootCount; }
        @Override public int sdkInt() { return sdk; }
        @Override public void requireContext(int user) { }

        @Override public int targetUser() { return user; }

        @Override public boolean packageReadsCheap(int user) { return cheapReads; }

        @Override
        public int packageState(String pkg, int user) {
            appReads++;
            Integer state = (user == this.user ? apps : coresApps).get(pkg);
            if (state == null) throw new IllegalArgumentException("Unknown package: " + pkg);
            return state;
        }

        @Override public boolean packageInstalled(String pkg, int user) {
            return (user == this.user ? apps : coresApps).containsKey(pkg);
        }

        @Override
        public JSONArray launchableApps() {
            JSONArray list = new JSONArray();
            for (String pkg : apps.keySet()) {
                if (!isLaunchable(pkg)) continue;
                try {
                    list.put(new JSONObject().put("package", pkg).put("label", pkg));
                } catch (Exception impossible) {
                    throw new AssertionError(impossible);
                }
            }
            return list;
        }

        /** As PackageManager: a disabled app has no launcher entry to offer. */
        @Override
        public boolean isLaunchable(String pkg) {
            Integer state = apps.get(pkg);
            return state != null && (state == 0 || state == 1);
        }
        @Override public boolean exists(String path) { return true; }

        @Override
        public JSONObject readSection(String name) throws org.json.JSONException {
            if ("serviceMode".equals(name) && readFailures > 0) {
                readFailures--;
                throw new org.json.JSONException("config busy");
            }
            JSONObject section = sections.get(name);
            return section == null ? null : new JSONObject(section.toString());
        }

        @Override
        public boolean writeSection(String name, JSONObject value) {
            try {
                JSONObject copy = new JSONObject(value.toString());
                calls.add("write:" + name);
                writes.add(copy);
                sections.put(name, copy);
                return true;
            } catch (Exception impossible) {
                throw new AssertionError(impossible);
            }
        }

        @Override public void featurePauseChanged(String feature) { log("featurePauseChanged:" + feature); }
        @Override public void setAutomationsPaused(boolean paused) { automationsPaused = paused; }
        @Override public JSONObject launcherHome() { return launcherHome; }
        @Override public Boolean clusterStock() { return null; }
    }
}
