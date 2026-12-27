package com.overdrive.app.server;

import static com.overdrive.app.config.SourceTextForTest.body;
import static com.overdrive.app.config.SourceTextForTest.count;
import static com.overdrive.app.config.SourceTextForTest.withoutComments;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.communication.RemoteCommunicationAvailability;
import com.overdrive.app.communication.RemoteCommunicationForTest;
import com.overdrive.app.communication.RemoteCommunicationSettings;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.policy.OnCarPolicy;
import com.overdrive.app.rails.host.RailsCommandRunnerAccess;
import com.overdrive.app.recording.RecordingModeManager;
import com.overdrive.rails.RailsContract;
import com.overdrive.rails.VehicleCommand;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;

/**
 * A hidden Service Mode visit: OverDrive does nothing to the car by itself (the on-car surfaces, the ignition
 * assist-off passes, the hotspot and BYD auto-start, its own automatic API calls), car-on recording and cabin
 * listening follow the visit's keep options, and the owner's phone commands still work. Also the two partial-visit
 * pauses that had a gap: Key Mapping on the daemon's fire route, and Seat Positions for the car's seat memory.
 * Android-bound code is checked in its source (the named method asks before its first effect); what runs on the
 * JVM is checked for real.
 */
public class ServiceVisitCarActionsTest {
    private static final String SRC = "app/src/main/java/com/overdrive/app/";
    private static final String ON_CAR_POLICY = SRC + "policy/OnCarPolicy.java";
    private static final String KEYMAP_API = SRC + "server/KeymapApiHandler.java";
    private static final String VEHICLE_API = SRC + "server/VehicleControlApiHandler.java";
    private static final String POSITIONS_API = SRC + "server/PositionsApiHandler.java";
    private static final String SERVICE_MODE = SRC + "server/ServiceModeManager.java";
    private static final String ROUTER = SRC + "byd/routing/VehicleCommandRouter.java";
    private static final String D50F = SRC + "byd/assist/D50fDmsOffApplier.java";
    private static final String DI5_ASSIST = SRC + "byd/assist/DiLink5AssistOffApplier.java";
    private static final String PARKED_ASSIST = SRC + "byd/assist/ParkedAssistOff.java";
    private static final String HOTSPOT = SRC + "network/HotspotManager.kt";
    private static final String BOOT_RECEIVER = SRC + "receiver/BootReceiver.kt";
    private static final String REAPPLY = SRC + "services/AutoStartReapply.java";
    private static final String RECORDING = SRC + "recording/RecordingModeManager.java";
    private static final String OEM_API = SRC + "server/OemDashcamApiHandler.java";
    private static final String CABIN_SOCKET = SRC + "server/CabinAudioWebSocket.java";
    private static final String CABIN_SERVICE = SRC + "services/CabinAudioCaptureService.java";
    private static final String CATALOG = SRC + "mqtt/VehicleControlCatalog.java";
    private static final String MQTT_ROUTER = SRC + "mqtt/MqttCommandRouter.java";
    private static final String AUTOMATION_CONTROL = SRC + "automation/action/VehicleControlAction.java";
    private static final String DAEMONS_FRAGMENT = SRC + "ui/fragment/DaemonsFragment.kt";
    private static final String WIFI_API = SRC + "server/WifiClientApiHandler.java";

    /** The owner's commands from the phone that act on the car. */
    private static final String[] OWNER_COMMANDS = {
        "/api/vehicle/lock", "/api/vehicle/unlock", "/api/vehicle/climate", "/api/vehicle/window",
        "/api/vehicle/lights", "/api/vehicle/flash", "/api/vehicle/find-car", "/api/vehicle/trunk",
    };

    @BeforeClass
    public static void quietLogs() {
        com.overdrive.app.logging.DaemonLogger.Config config = new com.overdrive.app.logging.DaemonLogger.Config();
        config.enableConsoleLog = false;
        config.enableFileLog = false;
        config.enableStdoutLog = true;
        com.overdrive.app.logging.DaemonLogger.configure(config);
    }

    @Before
    public void setUp() throws Exception {
        reset();
    }

    @After
    public void tearDown() throws Exception {
        reset();
    }

    private static void reset() throws Exception {
        ServiceVisitTestSupport.resetShared();
        ServiceModeFeatureGate.apply(null);
        OnCarPolicy.set(null);
    }

    @Test
    public void onCarPolicyRefusesWhileHidden() throws Exception {
        List<String> asked = new ArrayList<>();
        // A feature's veto in the one slot; this one refuses only the launcher's unlock.
        OnCarPolicy.set((surface, action) -> {
            asked.add(surface + " " + action);
            return !(OnCarPolicy.RAILS.equals(surface) && "unlock".equals(action));
        });
        ServiceVisit.apply(true, new JSONObject()); // the camera daemon's state during a hidden visit
        for (String surface : new String[] {OnCarPolicy.VOICE, OnCarPolicy.KEYMAP, OnCarPolicy.RAILS}) {
            assertFalse(surface + " does nothing on the car", OnCarPolicy.allows(surface, "lock"));
            assertFalse(surface + ", not even a control its veto would allow",
                    OnCarPolicy.allows(surface, "climate-defrost"));
        }
        assertTrue("decided before the feature's veto is asked", asked.isEmpty());

        RailsCommandRunnerAccess.Outcome rails = RailsCommandRunnerAccess.submit(VehicleCommand.of(VehicleCommand.LOCK));
        assertEquals("the launcher's command is refused", RailsContract.STATUS_REFUSED, rails.status);
        assertEquals("before it is sent", 0, rails.resultsHeard);
        JSONObject voice = com.overdrive.app.voice.daemon.VoiceIntentExecutor.execute(
                new JSONObject().put("intent", "vehicle.lock"));
        assertEquals("the voice assistant's intent is refused", "refused", voice.getString("code"));
        assertEquals(0, voice.getJSONArray("applied").length());
        String key = fire(new JSONObject().put("kind", "automation"));
        assertTrue("a mapped key is refused: " + key, key.startsWith("HTTP/1.1 403"));
        assertFalse("before its action runs", key.contains("Missing automation id"));

        ServiceVisit.apply(false, null);
        assertTrue("after the visit the feature's veto decides again", OnCarPolicy.allows(OnCarPolicy.VOICE, "lock"));
        assertFalse(OnCarPolicy.allows(OnCarPolicy.RAILS, "unlock"));
        assertEquals(List.of("voice lock", "rails unlock"), asked);
        OnCarPolicy.set(null);
        assertTrue("and with none, everything is allowed as before", OnCarPolicy.allows(OnCarPolicy.RAILS, "unlock"));

        String allows = body(read(ON_CAR_POLICY), "public static boolean allows(String surface, String action) {");
        int gate = allows.indexOf("ServiceVisit.isHidden()");
        assertTrue("the visit is checked inside allows() (every asker runs in the camera daemon)", gate >= 0);
        assertTrue("ahead of the veto slot", gate < allows.indexOf("Veto v = veto;"));
        assertTrue(allows.substring(gate, allows.indexOf(';', gate)).contains("return false"));
        assertFalse("never through set(), which would replace the feature's veto",
                read(SERVICE_MODE).contains("OnCarPolicy"));
    }

    @Test
    public void assistOffSkippedWhileHidden() throws Exception {
        // Seal D50F: driver monitoring and the speed-limit warning off at every ignition.
        String d50f = read(D50F);
        String schedule = body(d50f, "private static void schedule(Context context, long cycle, String trigger) {");
        int gate = assertGate(schedule, "after its own platform check", "!available()");
        assertTrue("before the cycle is marked, so a visit doesn't use it up",
                gate < schedule.indexOf("evaluatedCycle = cycle;"));
        assertTrue(gate < schedule.indexOf("executor.submit("));
        assertTrue("a run already going (the stationary watch) stops at its next step",
                body(d50f, "private static boolean current(long cycle) {").contains("!heldForServiceVisit()"));
        String held = body(d50f, "private static boolean heldForServiceVisit() {");
        assertTrue("an explicit request (the owner's dms-off) still runs",
                held.contains("MANUAL.get() != Boolean.TRUE") && held.contains("ServiceVisit.isHiddenInConfig()")
                        && held.contains("ServiceModeFeatureGate.isPausedInConfig(\"vehicle_assistance\")"));

        // DiLink 5 assist-off profile (CPD, LDA, ELKA, DMS, SLW), in the app process.
        String di5 = read(DI5_ASSIST);
        String eligible = body(di5, "private static void scheduleIfEligible(");
        gate = assertGate(eligible, "after the DiLink 5 check, so other cars pay nothing",
                "!DiLink5Platform.isSelected()");
        assertTrue("before the cycle is marked", gate < eligible.indexOf("evaluatedCycle = cycle;"));
        assertTrue(gate < eligible.indexOf("executor.submit("));
        String denial = body(di5, "String denial(Control control) {");
        int live = denial.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("the live check before every write refuses during a visit",
                live >= 0 && live < denial.indexOf("DiLink5AssistOffGate.writeDenial("));
        assertTrue(denial.contains("ServiceModeFeatureGate.isPausedInConfig(\"vehicle_assistance\")"));
        assertTrue(denial.substring(live, denial.indexOf(';', live)).contains("return \""));

        // Parked start-up assist-off (SLW, LDA, CPD) in P at power-on.
        String parked = read(PARKED_ASSIST);
        String powerOn = body(parked, "public synchronized void onPowerOn(Context context, BydDataCollector collector) {");
        gate = assertGate(powerOn, "after its own checks", "!collector.isInitialized()");
        assertTrue("before the ignition is claimed", gate < powerOn.indexOf("evaluated = true;")
                && gate < powerOn.indexOf("claim(marker(context)"));
        assertTrue(gate < powerOn.indexOf("worker.start();"));
        String parkedCurrent = body(parked, "private boolean current(BydDataCollector collector, boolean di5) {");
        assertTrue("a run already going stops before its next write",
                parkedCurrent.contains("!ServiceVisit.isHiddenInConfig()"));
        assertTrue("a selected pause also stops the running startup-assistance worker",
                parkedCurrent.contains("!ServiceModeFeatureGate.isPausedInConfig(\"vehicle_assistance\")"));

        for (String applier : new String[] {d50f, di5, parked}) {
            assertFalse("they run in the daemon or the app, so they read the shared visit",
                    withoutComments(applier).contains("ServiceVisit.isHidden()"));
        }
    }

    @Test
    public void keymapDaemonPathHonoursPause() throws Exception {
        assertTrue("no pause: a key's action runs", fire(automationKey()).contains("Missing automation id"));

        ServiceModeFeatureGate.apply(new JSONArray().put("keymap")); // a visit that pauses Key Mapping
        String paused = fire(automationKey());
        assertTrue("the daemon route refuses too: " + paused, paused.startsWith("HTTP/1.1 423"));
        assertFalse("before the action runs", paused.contains("Missing automation id"));

        ServiceModeFeatureGate.apply(new JSONArray().put("automations").put("seat_positions"));
        assertTrue("other paused features leave keys alone", fire(automationKey()).contains("Missing automation id"));
        ServiceModeFeatureGate.apply(null);
        assertTrue(fire(automationKey()).contains("Missing automation id"));

        String handler = body(read(KEYMAP_API), "private static void handleFire(OutputStream out, String body) throws Exception {");
        int gate = handler.indexOf("ServiceModeFeatureGate.isPaused(\"keymap\")");
        assertTrue("the fire route asks the Key Mapping pause", gate >= 0);
        assertTrue("before the step-up and the bound action",
                gate < handler.indexOf("stepUpForAction(") && gate < handler.indexOf("runBoundAction(req)"));
        assertTrue(handler.substring(gate, handler.indexOf("return;", gate)).contains("HttpResponse.sendError(out, 423,"));
    }

    @Test
    public void seatRecallHonoursPause() throws Exception {
        String recallBody = new JSONObject().put("action", "position").put("position", 1).toString();
        String seatPaused = Messages.withLocale("en", () -> Messages.get("errors.seatpos_paused_by_service_mode"));
        assertFalse("no pause: a recall goes on as before",
                vehicle("POST", "/api/vehicle/seat", recallBody).startsWith("HTTP/1.1 423"));

        ServiceModeFeatureGate.apply(new JSONArray().put("seat_positions")); // a visit that pauses Seat Positions
        String recall = vehicle("POST", "/api/vehicle/seat", recallBody);
        assertTrue("the car's own seat memory is not recalled: " + recall, recall.startsWith("HTTP/1.1 423"));
        assertTrue("with the Seat Positions reason", recall.contains(seatPaused));
        assertTrue("the positions API says the same",
                read(POSITIONS_API).contains("Messages.get(\"errors.seatpos_paused_by_service_mode\")"));
        for (String climate : new String[] {"heating", "ventilation"}) {
            // The route's own checks turn this one away (a level out of range), so no car call runs; the pause,
            // which comes first, would have answered 423.
            String reply = vehicle("POST", "/api/vehicle/seat", new JSONObject().put("action", climate)
                    .put("position", 1).put("level", 9).toString());
            assertFalse(climate + " is judged on its own under the pause: " + reply,
                    reply.startsWith("HTTP/1.1 423") || reply.contains(seatPaused));
        }

        String seat = body(read(VEHICLE_API), "private static void handleSeat(OutputStream out, String body) throws Exception {");
        int gate = seat.indexOf("ServiceModeFeatureGate.isPaused(\"seat_positions\")");
        assertTrue("the seat route asks the Seat Positions pause", gate >= 0);
        assertTrue("for a memory recall, which moves the seat",
                seat.substring(seat.lastIndexOf("if (", gate), gate).contains("\"position\".equals(action)"));
        assertTrue("before the recall is built and sent",
                gate < seat.indexOf("new VehicleCommandRouter.SeatMemoryCommand(position, false)")
                        && gate < seat.indexOf("VehicleCommandRouter.getInstance().execute(cmd)"));
        assertTrue(seat.substring(gate, seat.indexOf("return;", gate)).contains("HttpResponse.sendJson(out, 423,"));
    }

    @Test
    public void seatSaveHonoursPause() throws Exception {
        String saveBody = new JSONObject().put("action", "save").put("position", 1).toString();
        String seatPaused = Messages.withLocale("en", () -> Messages.get("errors.seatpos_paused_by_service_mode"));
        assertFalse("no pause: a save goes on as before",
                vehicle("POST", "/api/vehicle/seat", saveBody).startsWith("HTTP/1.1 423"));

        ServiceModeFeatureGate.apply(new JSONArray().put("seat_positions"));
        String save = vehicle("POST", "/api/vehicle/seat", saveBody);
        assertTrue("a save would rewrite the car's slot, so it waits too: " + save, save.startsWith("HTTP/1.1 423"));
        assertTrue(save.contains(seatPaused));
        VehicleCommandRouter.CommandResult routed =
                VehicleCommandRouter.getInstance().execute(new VehicleCommandRouter.SeatMemoryCommand(1, true));
        assertEquals("and on every other route", VehicleCommandRouter.Outcome.NOT_SUPPORTED, routed.outcome);
        assertEquals(seatPaused, routed.displayMessage);

        String seat = body(read(VEHICLE_API), "private static void handleSeat(OutputStream out, String body) throws Exception {");
        int gate = seat.indexOf("ServiceModeFeatureGate.isPaused(\"seat_positions\")");
        assertTrue(seat.substring(seat.lastIndexOf("if (", gate), gate).contains("\"save\".equals(action)"));
        assertTrue("before the save is built", gate < seat.indexOf("new VehicleCommandRouter.SeatMemoryCommand(position, true)"));
    }

    @Test
    public void seatRecallPausedOnEveryRoute() throws Exception {
        String seatPaused = Messages.withLocale("en", () -> Messages.get("errors.seatpos_paused_by_service_mode"));
        VehicleCommandRouter router = VehicleCommandRouter.getInstance();
        VehicleCommandRouter.SeatMemoryCommand recall = new VehicleCommandRouter.SeatMemoryCommand(1);

        ServiceModeFeatureGate.apply(new JSONArray().put("seat_positions"));
        for (VehicleCommandRouter.CommandResult routed : new VehicleCommandRouter.CommandResult[] {
                router.execute(recall), router.executeSdkOnly(recall), router.executeCloudOnly(recall)}) {
            assertEquals("every router entry refuses the recall", VehicleCommandRouter.Outcome.NOT_SUPPORTED,
                    routed.outcome);
            assertEquals("with the Seat Positions reason", seatPaused, routed.displayMessage);
        }
        JSONObject key = KeymapApiHandler.runBoundAction(new JSONObject().put("kind", "catalog")
                .put("key", "seat_memory_driver").put("payload", "PRESS")); // a catalog button's press
        assertFalse("a key or quick control bound to the seat-memory button: " + key, key.optBoolean("success", true));
        assertEquals(seatPaused, key.optString("message"));

        ServiceModeFeatureGate.apply(new JSONArray().put("keymap").put("automations"));
        assertFalse("other paused features leave the seat memory alone",
                seatPaused.equals(router.executeSdkOnly(recall).displayMessage));
        ServiceModeFeatureGate.apply(null);
        assertFalse("no pause: the router goes on as before",
                seatPaused.equals(router.executeSdkOnly(recall).displayMessage));

        String code = withoutComments(read(ROUTER));
        for (String entry : new String[] {"public CommandResult execute(VehicleCommand cmd) {",
                "public CommandResult executeSdkOnly(VehicleCommand cmd) {",
                "public CommandResult executeCloudOnly(VehicleCommand cmd) {"}) {
            String method = body(code, entry);
            int paused = method.indexOf("servicePauseRefusal(cmd)");
            assertTrue(entry + " asks first, like its other refusals",
                    paused >= 0 && paused < method.indexOf("missingEquipmentRefusal(cmd)"));
        }
        String refusal = body(code, "private static CommandResult servicePauseRefusal(VehicleCommand cmd) {");
        assertTrue(refusal.contains("cmd instanceof SeatMemoryCommand"));
        assertTrue(refusal.contains("ServiceModeFeatureGate.isPaused(\"seat_positions\")"));
        assertTrue(refusal.contains("Messages.get(\"errors.seatpos_paused_by_service_mode\")"));
        assertTrue("the catalog's button (keys, quick controls, automations, HA) is a SeatMemoryCommand",
                read(CATALOG).contains("ControlAction.of(new VehicleCommandRouter.SeatMemoryCommand(1))"));
        assertTrue("which automations hand to the router",
                read(AUTOMATION_CONTROL).contains("VehicleCommandRouter.getInstance().execute(action.command)"));
        assertTrue("and so does HA", read(MQTT_ROUTER).contains("router.execute(command) : router.executeSdkOnly(command)"));
    }

    @Test
    public void wifiSwitchDoesNotUseKeymapRoute() throws Exception {
        String fragment = read(DAEMONS_FRAGMENT);
        assertEquals("the car screen's Wi-Fi switch doesn't ride the key-mapping route, which a pause refuses",
                0, count(withoutComments(fragment), "/api/keymap/fire"));
        String set = body(fragment, "private fun setWifiEnabledThroughDaemon(enabled: Boolean): Boolean {");
        assertTrue("it posts to the daemon's Wi-Fi route, like the web page",
                set.contains("DaemonHttpClient.open(\"/api/network/wifi\", \"POST\", 2000, 7000)"));
        assertTrue("with that route's body", set.contains("JSONObject().put(\"enabled\", enabled)"));
        assertTrue("a refused or failed request still reads as not saved",
                set.contains("if (connection.responseCode !in 200..299) return false")
                        && set.contains(".optBoolean(\"success\", false)") && set.contains("} catch (_: Throwable) {"));
        String wifi = read(WIFI_API);
        assertTrue("which sets the radio as the key step did",
                body(wifi, "static boolean handle(String method, String path, String body, OutputStream out) "
                        + "throws Exception {").contains("RadioControl.set(RadioControl.Radio.WIFI, (Boolean) requested)"));
        assertFalse("and no Service Mode pause refuses it", wifi.contains("ServiceModeFeatureGate"));
    }

    @Test
    public void hotspotAutoStartSkipped() throws Exception {
        String arm = body(read(HOTSPOT), "fun armBootAutoStart(context: Context) {");
        int gate = arm.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("the app process reads the visit from the shared config", gate >= 0);
        assertTrue("before the one-shot latch, so the first power-up after the visit still honours the switch",
                gate < arm.indexOf("bootAutoStartArmed.compareAndSet(false, true)"));
        for (String effect : new String[] {"init(context)", "worker.execute", "enableInternal(null)"}) {
            assertTrue("before " + effect, gate < arm.indexOf(effect));
        }
        assertTrue(arm.substring(gate, arm.indexOf('}', gate)).contains("return"));
        assertEquals("the power-up start is the only automatic one (keep-alive re-asserts an AP the owner turned on)",
                1, count(withoutComments(read(BOOT_RECEIVER)), "HotspotManager.armBootAutoStart("));
    }

    @Test
    public void autoStartReapplySkipped() throws Exception {
        String reapply = read(REAPPLY);
        String reason = body(reapply, "private static String gateReason(Context context) {");
        int gate = reason.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("BYD's auto-start dialog waits for the end of a hidden visit", gate >= 0);
        assertTrue("asked first", gate < reason.indexOf("isScreenOn(") && gate < reason.indexOf("DrivingSafetyGuard"));
        assertTrue("with a reason, so the attempt is deferred and not counted",
                reason.substring(gate, reason.indexOf(';', gate)).contains("return \""));

        String check = body(reapply, "private static void check() {");
        int asks = check.indexOf("String blocked = gateReason(service);");
        int deferred = check.indexOf("blocked != null", asks);
        int launch = check.indexOf("launch(service);", asks);
        assertTrue(asks >= 0 && deferred > asks && launch > deferred);
        String blocked = check.substring(deferred, launch);
        assertTrue("a deferred check retries later without launching",
                blocked.contains("schedule(GATE_RECHECK_MS);") && blocked.contains("return;"));
        assertEquals("nothing else opens the dialog", 1, count(withoutComments(reapply), "launch(service);"));
    }

    @Test
    public void dashcamFollowsKeep() throws Exception {
        assertFalse("no visit: recording as configured", RecordingModeManager.dashcamHeldOff());
        ServiceModeFeatureGate.apply(new JSONArray().put("dashcam"));
        assertTrue("the selectable dashcam pause holds car-on recording", RecordingModeManager.dashcamHeldOff());
        ServiceModeFeatureGate.apply(null);
        ServiceVisit.apply(true, new JSONObject());
        assertFalse("a hidden visit keeps the dashcam by default", RecordingModeManager.dashcamHeldOff());
        ServiceVisit.apply(true, new JSONObject().put(ServiceVisit.KEEP_DASHCAM, false));
        assertTrue("unless the owner turned it off for the visit", RecordingModeManager.dashcamHeldOff());
        ServiceVisit.apply(true, new JSONObject().put(ServiceVisit.KEEP_DASHCAM, true));
        ServiceModeFeatureGate.apply(new JSONArray().put("dashcam"));
        assertFalse("Keep Dashcam overrides the hidden visit's forced feature pause",
                RecordingModeManager.dashcamHeldOff());
        ServiceVisit.apply(false, null);
        ServiceModeFeatureGate.apply(null);
        assertFalse(RecordingModeManager.dashcamHeldOff());

        String rmm = withoutComments(read(RECORDING));
        String constructor = body(rmm, "public RecordingModeManager(Context context, GpuSurveillancePipeline pipeline) {");
        int load = constructor.indexOf("loadPersistedMode();");
        int listen = constructor.indexOf("ServiceVisit.addListener(serviceVisitListener);");
        int start = constructor.indexOf("reconcileServiceVisit(\"manager start\");");
        assertTrue("a visit already on at start (a daemon restart) is followed before anything activates",
                load >= 0 && listen > load && start > listen && start < constructor.indexOf("\"BootAutoActivate\""));
        int field = rmm.indexOf("ServiceVisit.Listener serviceVisitListener = hidden -> {");
        String listener = rmm.substring(field, rmm.indexOf("};", field));
        assertTrue("each change is followed off the visit's notifier thread",
                listener.contains("new Thread(") && listener.contains("followServiceVisit("));
        assertTrue("and the OEM dashcam re-resolves after it", body(rmm, "private void followServiceVisit(String reason) {")
                .contains("OemDashcamApiHandler.scheduleLifecycleRecalc()"));
        String featureChanged = body(rmm, "public void onServiceModeFeatureChanged() {");
        assertTrue("a selected feature change reconciles off the Service Mode lock",
                featureChanged.contains("new Thread(") && featureChanged.contains("followServiceVisit("));
        assertTrue("the platform forwards the live dashcam pause",
                read("app/src/main/java/com/overdrive/app/server/ServiceModePlatform.java")
                        .contains("manager.onServiceModeFeatureChanged()"));

        String reconcile = body(rmm, "private boolean reconcileServiceVisit(String reason) {");
        assertTrue(reconcile.contains("dashcamHeldOff()"));
        assertTrue("held off: the configured mode is kept aside and NONE runs",
                reconcile.contains("serviceVisitHeld = currentMode;") && reconcile.contains("target = Mode.NONE;"));
        assertTrue("released: the configured mode runs again",
                reconcile.contains("serviceVisitHeld = null;") && reconcile.contains("target = held;"));
        assertTrue("with ACC off only the mode changes, so a parked Sentry recording is never touched",
                reconcile.contains("if (!accIsOn || currentMode == target) {"));
        assertTrue("with ACC on through the normal mode switch, which saves nothing",
                reconcile.contains("switchMode(target, false);"));
        assertFalse(reconcile.contains("persistMode("));
        assertTrue("an owner's pick during the visit is saved, and starts after it",
                body(rmm, "public void setMode(Mode mode) {").contains("serviceVisitHeld = mode;"));
        String setMode = body(rmm, "public void setMode(Mode mode) {");
        int held = setMode.indexOf("if (held) {");
        assertTrue(held >= 0 && setMode.indexOf("persistMode(mode);", held) > held
                && setMode.indexOf("return;", held) < setMode.indexOf("switchMode(mode, true);"));
        assertTrue("the switch saves only for the owner's pick",
                body(rmm, "private void switchMode(Mode mode, boolean persist) {").contains("if (persist) {"));
        assertTrue("status and the saved setting stay the owner's",
                body(rmm, "public Mode getCurrentMode() {").contains("serviceVisitHeld"));
        assertTrue("a config reload keeps NONE running", body(rmm, "private void loadPersistedMode() {")
                .contains("if (serviceVisitHeld != null) {"));
        assertTrue(body(rmm, "public void shutdown() {").contains("ServiceVisit.removeListener(serviceVisitListener);"));
        String ticker = body(rmm, "private void scheduleColdStartResync() {");
        int backstop = ticker.indexOf("followServiceVisit(\"periodic check\");");
        assertTrue("the resync ticker catches a keep option changed mid-visit",
                backstop >= 0 && backstop < ticker.indexOf("resyncFromHardware(\"periodic\");"));

        String oem = body(read(OEM_API), "public static void applyTriggerLifecycleFromUcm() {");
        int heldOff = oem.indexOf("RecordingModeManager.dashcamHeldOff()");
        assertTrue("the OEM dashcam's drive-time recording follows the same Service Mode pause",
                heldOff > oem.indexOf("String rec = ") && heldOff < oem.indexOf("boolean recordingDesired = false;"));
        assertTrue(oem.substring(heldOff, oem.indexOf(';', heldOff)).contains("rec = \"off\""));
        assertFalse("its parked axis carries on, like Sentry", oem.contains("surv = \"off\""));
    }

    @Test
    public void cabinListenerFollowsKeep() throws Exception {
        RemoteCommunicationSettings.Snapshot on = RemoteCommunicationForTest.listenerOn();
        assertTrue("no visit: listening as before", RemoteCommunicationAvailability.listener(false, on, false).ready);

        ServiceVisit.apply(true, new JSONObject()); // the camera daemon's state during a hidden visit
        RemoteCommunicationAvailability.Result listen = RemoteCommunicationAvailability.listener(false, on, false);
        assertFalse("a hidden visit opens no cabin mic by default", listen.ready);
        assertEquals(RemoteCommunicationAvailability.PAUSED_HIDDEN, listen.code);
        String paused = Messages.withLocale("en", () -> Messages.get("service_mode.paused_hidden"));
        assertEquals("the phone is told why", paused,
                Messages.withLocale("en", () -> RemoteCommunicationApiHandler.availabilityReason(listen)));
        assertEquals("whatever else holds", RemoteCommunicationAvailability.PAUSED_HIDDEN,
                RemoteCommunicationAvailability.listener(true, on, true).code);
        ServiceVisit.apply(true, new JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true));
        assertTrue("the owner kept cabin audio for the visit",
                RemoteCommunicationAvailability.listener(false, on, false).ready);
        ServiceVisit.apply(false, null);
        ServiceModeFeatureGate.apply(new JSONArray().put("remote_communication"));
        assertEquals(RemoteCommunicationAvailability.PAUSED_FEATURE,
                RemoteCommunicationAvailability.listener(false, on, false).code);
        ServiceModeFeatureGate.apply(null);
        assertEquals("car_off", RemoteCommunicationAvailability.listener(true, on, false).code);

        String socket = read(CABIN_SOCKET);
        String session = body(socket, "void run() throws Exception {");
        int asks = session.indexOf("RemoteCommunicationAvailability.listener(");
        int mic = session.indexOf("CabinAudioController.start(serviceToken);");
        assertTrue("a session asks before it opens the mic", asks >= 0 && mic > asks);
        int loop = session.indexOf("while (!stopRequested && !socket.isClosed()) {");
        int gate = session.indexOf("ServiceVisit.suppresses(ServiceVisit.KEEP_CABIN_AUDIO)", loop);
        assertTrue("a session already live when a visit starts ends, before it reads more",
                loop > mic && gate > loop && gate < session.indexOf("WebSocketFrames.readFrame(", loop));
        assertTrue("and tells the phone why", session.substring(gate, session.indexOf("break;", gate))
                .contains("stopReason = Messages.get(\"service_mode.paused_hidden\");"));
        assertTrue("a selected remote-audio pause ends an existing listener too",
                session.contains("ServiceModeFeatureGate.isPaused(\"remote_communication\")"));
        assertTrue("the app's capture stops with it",
                body(socket, "void close() {").contains("CabinAudioController.stop(serviceToken);"));

        String start = body(read(CABIN_SERVICE),
                "@Override public int onStartCommand(Intent intent, int flags, int startId) {");
        int app = start.indexOf("serviceModePaused()");
        assertTrue("the app's capture refuses a start that raced the visit or selected pause",
                app >= 0 && app < start.indexOf("active = true;") && app < start.indexOf("setListenerDemand("));
        assertTrue(start.substring(app, start.indexOf("return START_NOT_STICKY;", app)).contains("stopSelf();"));
        assertTrue("an already active capture is stopped on its health tick",
                body(read(CABIN_SERVICE), "private static boolean serviceModePaused() {")
                        .contains("ServiceModeFeatureGate.isPausedInConfig(\"remote_communication\")"));
    }

    @Test
    public void ownerLockStillWorks() throws Exception {
        LoopbackPeerAuthTest.FakePackages packages = new LoopbackPeerAuthTest.FakePackages();
        OverDriveApps.setPackagesForTest(packages);
        try {
            HttpServer.CallerFacts phone = caller(false, false, () -> PeerUid.UNKNOWN); // the car's Wi-Fi or hotspot
            HttpServer.CallerFacts tunnel = caller(true, true, () -> PeerUid.UNKNOWN);
            HttpServer.CallerFacts relay = caller(true, false, () -> OverDriveApps.SHELL_UID); // a local tunnel helper
            HttpServer.CallerFacts carScreen = caller(true, false, () -> LoopbackPeerAuthTest.MAIN_APP);
            HttpServer.CallerFacts launcher = caller(true, false, () -> LoopbackPeerAuthTest.LAUNCHER);
            for (String route : OWNER_COMMANDS) {
                assertFalse("no visit: " + route, refused("POST", route, null));
                assertFalse(refused("POST", route, carScreen));
            }

            ServiceVisit.apply(true, new JSONObject()); // the camera daemon's state during a hidden visit
            for (String route : OWNER_COMMANDS) {
                assertFalse("the owner's phone: " + route, refused("POST", route, phone));
                assertFalse("through a tunnel: " + route, refused("POST", route, tunnel));
                assertFalse("through a local relay: " + route, refused("POST", route, relay));
                assertTrue("an automation or a timer in the daemon: " + route, refused("POST", route, null));
                assertTrue("a mapped key, the Glass widgets or the car screen: " + route,
                        refused("POST", route, carScreen));
                assertTrue("the launcher: " + route, refused("POST", route, launcher));
            }
            for (String route : new String[] {"/api/vehicle/system", "/api/system/ivi-reboot", "/api/vehicle/media",
                    "/api/vehicle/dms-off", "/api/vehicle/seat", "/api/vehicle/charge-cap"}) {
                assertTrue("OverDrive acting on the car or the head unit by itself: " + route,
                        refused("POST", route, null));
                assertFalse("the owner may still: " + route, refused("POST", route, phone));
            }
            assertFalse("reads stay open", refused("GET", "/api/vehicle/state", null));
            assertFalse(refused("GET", "/api/vehicle/driving-safety/screenMedia", carScreen));
            for (String feed : new String[] {"/api/system/background-access", "/api/vehicle/di5-diag",
                    "/api/vehicle/drive-mode-window/resumed",
                    "/api/vehicle/stop-audio", "/api/vehicle/cluster-stop", "/api/vehicle/cluster-mirror-publish"}) {
                assertFalse("the app's own feeds and the stops stay open: " + feed, refused("POST", feed, carScreen));
                assertFalse(refused("POST", feed, null));
            }
            assertTrue("the drive-mode window switch is an opt-in, not a feed",
                    refused("POST", "/api/vehicle/drive-mode-window", carScreen));
            assertTrue(refused("POST", "/api/vehicle/drive-mode-window", null));
            assertFalse(refused("POST", "/api/vehicle/drive-mode-window", phone));

            String lock = vehicle("POST", "/api/vehicle/lock", "");
            assertTrue("an in-process lock is refused before it reaches the router: " + lock,
                    lock.startsWith("HTTP/1.1 423"));
            String paused = Messages.withLocale("en", () -> Messages.get("service_mode.paused_hidden"));
            assertTrue("with the visit's reason", lock.contains(paused));

            ServiceVisit.apply(false, null);
            for (String route : OWNER_COMMANDS) {
                assertFalse("after the visit: " + route, refused("POST", route, null));
                assertFalse(refused("POST", route, carScreen));
            }
        } finally {
            OverDriveApps.setPackagesForTest(null);
        }

        String vehicle = read(VEHICLE_API);
        String handle = body(vehicle, "public static boolean handle(String method, String path, String body, "
                + "OutputStream out) throws Exception {");
        int gate = handle.indexOf("refusedDuringServiceVisit(method, cleanPath, HttpServer.callerFacts())");
        assertTrue("every route of this handler asks first", gate >= 0 && gate < handle.indexOf("cleanPath.equals("));
        assertTrue(handle.substring(gate, handle.indexOf("return true;", gate))
                .contains("Messages.get(\"service_mode.paused_hidden\")"));
        assertEquals("the system keys, screenshot and moves are reached only through it", 2,
                count(withoutComments(vehicle), "handleSystem("));
        String code = withoutComments(vehicle);
        int list = code.indexOf("OPEN_DURING_SERVICE_VISIT = ");
        String open = code.substring(list, code.indexOf("));", list));
        assertEquals("only the app's own feeds and the stops are open", 5, count(open, "\"/api/"));
        assertFalse(open.contains("\"/api/vehicle/drive-mode-window\""));
        assertFalse("the owner's other paths (MQTT, the cloud) go through the router, which stays open",
                read(ROUTER).contains("ServiceVisit"));
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────────

    /** Asserts {@code method} asks about a hidden visit after {@code after} and returns there; its index. */
    private static int assertGate(String method, String message, String after) {
        int gate = method.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("asks about a hidden visit", gate >= 0);
        assertTrue(message, method.indexOf(after) >= 0 && method.indexOf(after) < gate);
        assertTrue("and stops there", method.substring(gate, method.indexOf(';', gate)).contains("return"));
        return gate;
    }

    private static boolean refused(String method, String route, HttpServer.CallerFacts caller) {
        return VehicleControlApiHandler.refusedDuringServiceVisit(method, route, caller);
    }

    private static HttpServer.CallerFacts caller(boolean loopback, boolean tunnel, IntSupplier uid) {
        return new HttpServer.CallerFacts(loopback, tunnel, "car.example", "fakeSessionValue", null, "POST",
                "/api/vehicle/lock", false, null, null, "", uid);
    }

    private static JSONObject automationKey() throws Exception {
        // An automation step with no id: it answers "Missing automation id" once it runs, and does nothing else.
        return new JSONObject().put("kind", "automation");
    }

    private static String fire(JSONObject action) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(KeymapApiHandler.handle("POST", "/api/keymap/fire", action.toString(), out));
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String vehicle(String method, String path, String body) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(VehicleControlApiHandler.handle(method, path, body, out));
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate repository file: " + relativePath);
    }
}
