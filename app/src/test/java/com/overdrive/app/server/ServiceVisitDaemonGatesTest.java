package com.overdrive.app.server;

import static com.overdrive.app.config.SourceTextForTest.body;
import static com.overdrive.app.config.SourceTextForTest.count;
import static com.overdrive.app.config.SourceTextForTest.withoutComments;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.AudioPlaybackController;
import com.overdrive.app.communication.RemoteCommunicationAvailability;
import com.overdrive.app.communication.RemoteCommunicationForTest;
import com.overdrive.app.communication.RemoteCommunicationSettings;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * A hidden Service Mode visit: no Sentry deterrent, blind-spot card, camera view or sound in the cabin, while Sentry
 * keeps recording and the owner can still preview the screen deterrent. Android-bound code is checked in its source:
 * the named method asks about the visit before its first effect. The decisions that run on the JVM are checked for real.
 */
public class ServiceVisitDaemonGatesTest {
    private static final String SRC = "app/src/main/java/com/overdrive/app/";
    private static final String PIPELINE = SRC + "surveillance/GpuSurveillancePipeline.java";
    private static final String SCREEN_DETERRENT = SRC + "surveillance/ScreenDeterrent.java";
    private static final String CLOUD_DETERRENT = SRC + "byd/cloud/BydCloudDeterrent.java";
    private static final String SENTRY_ENGINE = SRC + "surveillance/SurveillanceEngineGpu.java";
    private static final String IMPACT = SRC + "surveillance/impact/ParkedImpactController.java";
    private static final String AUDIO = SRC + "byd/AudioPlaybackController.java";
    private static final String HTTP_SERVER = SRC + "server/HttpServer.java";
    private static final String CAMERA_DAEMON = SRC + "daemon/CameraDaemon.java";
    private static final String VEHICLE_API = SRC + "server/VehicleControlApiHandler.java";
    private static final String AUDIO_API = SRC + "server/AudioApiHandler.java";
    private static final String ROADSENSE_API = SRC + "server/RoadSenseApiHandler.java";
    private static final String TALK_SOCKET = SRC + "server/RemoteCommunicationWebSocket.java";
    private static final String TALK_API = SRC + "server/RemoteCommunicationApiHandler.java";
    private static final String VOICE = SRC + "voice/VoiceAssistantRuntime.java";
    private static final String NAV_VOICE = SRC + "navmap/nav/NavVoice.kt";
    private static final String HOME_NOTICES = SRC + "rails/bundle/HomeNotices.kt";
    private static final String SERVER_EN = "app/src/main/assets/server-i18n/en.json";
    private static final String STREAMING_API = SRC + "server/StreamingApiHandler.java";
    private static final String COMMUNICATE_JS = "app/src/main/assets/web/shared/communicate.js";

    @Before
    public void setUp() throws Exception {
        ServiceVisitTestSupport.resetShared();
    }

    @After
    public void tearDown() throws Exception {
        ServiceVisitTestSupport.resetShared();
    }

    @Test
    public void deterrentBlockedRecordingUntouched() throws Exception {
        String screen = read(SCREEN_DETERRENT);
        String request = body(screen, "private int requestSession() {");
        int screenGate = request.indexOf("ServiceVisit.isHidden()");
        assertTrue("the screen deterrent asks about a hidden visit", screenGate >= 0);
        assertTrue("the selectable deterrence pause also blocks screen sessions",
                request.contains("ServiceModeFeatureGate.isPaused(\"deterrence\")"));
        assertTrue("after its own switch, so a disabled deterrent reads nothing more",
                request.indexOf("if (!hotCacheEnabled)") < screenGate);
        for (String effect : new String[] {"session.request(", "cancelled.set(", "executor.execute("}) {
            assertTrue("before " + effect, screenGate < request.indexOf(effect));
        }
        assertTrue("and reports that nothing fired",
                request.substring(screenGate, request.indexOf(';', screenGate))
                        .contains("return ScreenDeterrentSession.OFF"));
        assertTrue("which a motion trigger hears as \"not fired\"",
                body(screen, "public boolean onMotionDetected(boolean sawPerson, boolean sawMovingObject, "
                        + "float nearestRow) {").contains("return requestSession() == ScreenDeterrentSession.STARTED;"));

        String cloud = read(CLOUD_DETERRENT);
        String dispatch = body(cloud, "private boolean dispatch(String action, boolean impact) {");
        int cloudGate = dispatch.indexOf("ServiceVisit.isHidden()");
        assertTrue("the lights and horn ask about a hidden visit first", cloudGate >= 0);
        assertTrue("the selectable deterrence pause also blocks cloud commands",
                dispatch.contains("ServiceModeFeatureGate.isPaused(\"deterrence\")"));
        for (String effect : new String[] {"SystemClock.elapsedRealtime()", "commandInFlight.compareAndSet(",
                "executor.execute("}) {
            assertTrue("before " + effect, cloudGate < dispatch.indexOf(effect));
        }
        assertTrue("and report that nothing fired",
                dispatch.substring(cloudGate, dispatch.indexOf('}', cloudGate)).contains("return false;"));
        assertTrue("motion goes through it",
                body(cloud, "public boolean onMotionDetected(boolean sawPerson, boolean sawMovingObject, "
                        + "float nearestRow) {").contains("return dispatch(action, false);"));
        assertTrue("and so does a parked impact",
                body(cloud, "public boolean onImpactDetected() {").contains("return dispatch(action, true);"));
        assertEquals("nothing else sends a deterrent command", 1,
                count(withoutComments(cloud), "executeDeterrent(dispatchedAction, impact)"));

        // Sentry's own trigger -> recording path is untouched: it never asks about the visit, and the deterrents'
        // results only stamp the light-echo suppression, so a held deterrent can't stop or skip a recording.
        String engine = read(SENTRY_ENGINE);
        assertFalse("Sentry's detection and recording never ask about the visit", engine.contains("ServiceVisit"));
        String engineCode = withoutComments(engine);
        int blocks = 0;
        for (int at = engineCode.indexOf("boolean cloudFired ="); at >= 0;
                at = engineCode.indexOf("boolean cloudFired =", at + 1)) {
            int screenFired = engineCode.indexOf(
                    "boolean screenFired = ScreenDeterrent.getInstance().onMotionDetected(", at);
            int use = engineCode.indexOf("if (screenFired | cloudFired", at);
            assertTrue(screenFired > at && use > screenFired);
            String stamped = engineCode.substring(engineCode.indexOf('{', use) + 1, engineCode.indexOf('}', use));
            assertEquals("a deterrent's result only stamps the light-echo suppression",
                    "deterrentFiredTime = now;", stamped.trim());
            blocks++;
        }
        assertEquals("the four motion triggers", 4, blocks);
        assertEquals("and nothing else reads their results", 2 * blocks, count(engineCode, "screenFired"));
        assertEquals(2 * blocks, count(engineCode, "cloudFired"));

        String impact = read(IMPACT);
        assertFalse("nor does the parked-impact watch", impact.contains("ServiceVisit"));
        String onImpact = body(impact, "public static boolean onImpact(double peakMs2) {");
        int heldDeterrent = onImpact.indexOf("BydCloudDeterrent.getInstance().onImpactDetected()");
        int recording = onImpact.indexOf("sentry.triggerImpactRecording()");
        assertTrue("an impact still records after its deterrent", heldDeterrent >= 0 && recording > heldDeterrent);
        assertTrue("in its own try, whatever the deterrent did",
                onImpact.substring(heldDeterrent, recording).contains("catch (Throwable t)"));
    }

    @Test
    public void ownerPreviewStillAllowed() throws Exception {
        String screen = read(SCREEN_DETERRENT);
        for (String preview : new String[] {"public String previewNow() {",
                "private String startPreview(java.util.concurrent.CompletableFuture<String> outcome) {",
                "private void firePreview(Context ctx, String inputToken) {",
                "private static boolean previewBlocked() {"}) {
            String method = body(screen, preview);
            if ("private static boolean previewBlocked() {".equals(preview)) {
                assertTrue("a selected deterrence pause blocks previews only outside Hide OverDrive",
                        method.contains("!ServiceVisit.isHidden() && ServiceModeFeatureGate.isPaused(\"deterrence\")"));
            } else {
                assertFalse(preview + " stays open to the owner during a visit", method.contains("ServiceVisit"));
            }
            assertFalse(preview + " doesn't go through the motion gate", method.contains("requestSession()"));
        }
    }

    @Test
    public void deterrentCancelledOnHide() throws Exception {
        String screen = withoutComments(read(SCREEN_DETERRENT));
        int listener = screen.indexOf("ServiceVisit.addListener(");
        assertTrue("the screen deterrent listens for a hidden visit", listener >= 0);
        assertEquals("once", listener, screen.lastIndexOf("ServiceVisit.addListener("));
        int block = screen.lastIndexOf("static {", listener);
        assertTrue("from its class, not per instance",
                block >= 0 && screen.substring(block + "static {".length(), listener).trim().isEmpty());
        String onHide = screen.substring(listener, screen.indexOf("});", listener));
        assertTrue("a live warning ends when the visit starts",
                onHide.contains("if (hidden && current != null) current.cancel();"));
        assertTrue("on the deterrent that exists: none is made just to cancel it",
                onHide.contains("ScreenDeterrent current = instance;") && !onHide.contains("getInstance()"));
        String cancel = body(screen, "public void cancel() {");
        assertTrue("cancel ends a session in flight", cancel.contains("terminateCurrentSession();"));
        assertTrue("and stops its render loop", cancel.contains("t.interrupt();"));
    }

    @Test
    public void blindSpotGated() throws Exception {
        String pipeline = read(PIPELINE);
        String tick = body(pipeline, "private void bsTurnTick() {");
        int tryAt = tick.indexOf("try {");
        int gate = tick.indexOf("ServiceVisit.isHidden()");
        assertTrue("the blind-spot tick asks about a hidden visit first, inside its try so the close button follows",
                tryAt >= 0 && gate > tryAt);
        for (String effect : new String[] {"if (!blindSpotEnabled)", "camViewTick();", "setBlindSpotVisible(",
                "UnifiedConfigManager.getBlindSpot()", "readTurnNow()", "requestOpen()"}) {
            assertTrue(effect + " comes after the visit gate", tick.indexOf(effect) > gate);
        }
        String hidden = tick.substring(gate, tick.indexOf('}', gate));
        assertTrue("the card and the camera view go", hidden.contains("hideLaneForServiceVisit();"));
        assertTrue("and the tick stops there", hidden.contains("return;"));
        assertTrue("the close button is still reconciled on that exit",
                tick.substring(tick.lastIndexOf("finally {")).contains("fireBsCardStateChanged();"));
        assertEquals("this tick is the only one that draws a camera view",
                count(withoutComments(pipeline), "camViewTick();"), count(tick, "camViewTick();"));

        String hide = body(pipeline, "private void hideLaneForServiceVisit() {");
        int shown = hide.indexOf("if (bsLayerVisible");
        assertTrue("only a shown layer is hidden, so the ticks after that do nothing",
                shown >= 0 && shown < hide.indexOf("setBlindSpotVisible(false);"));
        assertTrue("a card on the cluster hands the gauges back",
                hide.indexOf("if (cluster)") >= 0
                        && hide.indexOf("requestCloseLingered()") > hide.indexOf("if (cluster)"));
        int ends = hide.indexOf("hideCamView();");
        assertTrue("a camera view ends, so it doesn't come back after the visit",
                ends >= 0 && hide.indexOf("if (camViewActive") < ends);
        assertTrue("off the tick's thread: ending it can stop the loop the tick runs on",
                hide.lastIndexOf("new Thread(", ends) >= 0);
    }

    @Test
    public void audioStoppedAndRefused() throws Exception {
        ServiceVisit.apply(true, new JSONObject()); // the camera daemon's state during a hidden visit
        assertFalse("Play Audio", AudioPlaybackController.play("/storage/emulated/0/Music/test.mp3", "media"));
        assertFalse("a looping or queued play",
                AudioPlaybackController.play("/storage/emulated/0/Music/test.mp3", "media", true, true));
        assertFalse("Play Video", AudioPlaybackController.playVideoOnScreen("/storage/emulated/0/Movies/test.mp4", false));
        assertFalse("Speak", AudioPlaybackController.speak("Hello", "voice"));
        assertFalse("a chime, and so the test chime",
                AudioPlaybackController.playRawResource("roadsense_chime_minor", "navigation", 50));
        String paused = Messages.withLocale("en", () -> Messages.get("service_mode.paused_hidden"));
        assertEquals("the owner's phone is told why", paused,
                Messages.withLocale("en", AudioPlaybackController::refusal));
        assertEquals("Paused while OverDrive is hidden by Service Mode.",
                new JSONObject(read(SERVER_EN)).getJSONObject("service_mode").getString("paused_hidden"));
        ServiceVisit.apply(false, null);
        assertNull("outside a hidden visit nothing is refused", AudioPlaybackController.refusal());

        String audio = withoutComments(read(AUDIO));
        for (String entry : new String[] {
                "public static boolean playRawResource(String resName, String channel, int volumePercent) {",
                "public static boolean speak(String text, String channel, boolean queue) {",
                "private static boolean dispatchPlay("}) {
            String method = body(audio, entry);
            int gate = method.indexOf("refusedForServiceVisit(");
            assertTrue(entry + " refuses before its am command",
                    gate >= 0 && gate < firstOf(method, "exec(", "execLogged("));
            assertTrue(method.substring(gate, method.indexOf(';', gate)).contains("return false"));
        }
        assertTrue(body(audio, "private static boolean refusedForServiceVisit(String what) {")
                .contains("ServiceVisit.isHidden()"));
        assertFalse("Stop stays open", body(audio, "public static void stop() {").contains("ServiceVisit"));

        // Each owner route that sounds in the cabin reports the visit as its reason.
        String vehicle = read(VEHICLE_API);
        assertReportsRefusal(body(vehicle, "private static void handleSpeak(OutputStream out, String body) "
                + "throws Exception {"), "AudioPlaybackController.speak(text, channel, queue)");
        assertReportsRefusal(body(vehicle, "private static void handlePlayAudio(OutputStream out, String body) "
                + "throws Exception {"), "AudioPlaybackController.play(resolved, channel, loop, queue)");
        assertReportsRefusal(body(read(AUDIO_API), "private static void handleAudioLibraryPlay(OutputStream out, "
                + "String body) throws Exception {"), "AudioPlaybackController.play(f.getAbsolutePath(), channel)");
        assertReportsRefusal(body(read(ROADSENSE_API), "static void handleTestChime(OutputStream out, String body, "
                + "ChimeDispatcher dispatcher)"), "dispatcher.dispatch(res, channel, vol)");
    }

    @Test
    public void gatesInstalledBeforeIpcAndSurveillance() throws Exception {
        // A daemon restart mid-visit: the persisted gates are in before anything that carries an ACC edge or starts a
        // surface. The TCP, HTTP and IPC servers bring ACC edges and requests, initSurveillance builds recording and
        // Sentry, and the cluster session owners and the launcher bundle read the visit as they start.
        String main = body(read(CAMERA_DAEMON), "public static void main(String[] args) {");
        int clusterListener = main.indexOf("AccMonitor.markClusterRecoveryOwner();");
        int config = main.indexOf("UnifiedConfigManager.init();");
        int sound = main.indexOf("AudioPlaybackController.installServiceVisitStop();");
        int gates = main.indexOf("ServiceModeManager.start();");
        assertEquals("the camera daemon applies the persisted visit once, early", 1,
                count(main, "ServiceModeManager.start();"));
        assertTrue("after the config is ready and the cluster listens for the visit",
                clusterListener >= 0 && config > clusterListener && sound > config);
        assertTrue("the sound stop listens before the gates go in", gates > sound);
        assertTrue("in its own try, so a failure there can't skip the gates",
                main.substring(sound, gates).contains("catch (Throwable"));
        assertTrue("and the gates' own failure can't stop the daemon",
                main.substring(gates, main.indexOf("new TcpCommandServer(")).contains("catch (Throwable"));
        for (String later : new String[] {
                "new TcpCommandServer(", "new HttpServer(", "new SurveillanceIpcServer(", "new AccMonitor()",
                "new Thread(ipcServer", "CustomLayoutsController.init(", "initSurveillance();", "accMonitor.start(",
                "LauncherBundle.start();"}) {
            int at = main.indexOf(later);
            assertTrue(later + " comes after the persisted gates", at > gates);
        }

        // HttpServer keeps its own start for the gates before the first request: a no-op once they are in.
        String http = body(read(HTTP_SERVER), "public void start() {");
        assertEquals(1, count(http, "ServiceModeManager.start();"));
        assertTrue(http.indexOf("AudioPlaybackController.installServiceVisitStop();")
                < http.indexOf("ServiceModeManager.start();"));
    }

    @Test
    public void audioStopInstalledBeforeServiceModeStart() throws Exception {
        String start = body(read(HTTP_SERVER), "public void start() {");
        int install = start.indexOf("AudioPlaybackController.installServiceVisitStop();");
        int gates = start.indexOf("ServiceModeManager.start();");
        assertTrue("the camera daemon listens for the sound stop before it applies a persisted visit",
                install >= 0 && gates > install);
        assertTrue("in its own try, so a failure there can't skip the gates",
                start.substring(install, gates).contains("catch (Throwable"));

        String audio = withoutComments(read(AUDIO));
        String installer = body(audio, "public static void installServiceVisitStop() {");
        int listens = installer.indexOf("ServiceVisit.addListener(STOP_ON_HIDE);");
        int alreadyHidden = installer.indexOf("if (ServiceVisit.isHidden()) stop();");
        assertTrue("it listens, then stops at once if a visit is already hidden: no gap between the two",
                listens >= 0 && alreadyHidden > listens);
        assertEquals("the only place it listens: not when the class first loads", 1,
                count(audio, "ServiceVisit.addListener("));
        int listener = audio.indexOf("STOP_ON_HIDE =");
        assertTrue("one listener object, so a second install adds nothing; it stops what plays when a visit starts",
                listener >= 0 && audio.substring(listener, audio.indexOf(';', listener)).contains("if (hidden) stop()"));
    }

    @Test
    public void projectionReadyRefusedWhileHidden() throws Exception {
        String ready = body(read(PIPELINE), "public void onClusterProjectionReady() {");
        int sustained = ready.indexOf("sustained = false;");
        int gate = ready.indexOf("ServiceVisit.isHidden()");
        assertTrue("a projection that becomes ready during a hidden visit asks about the visit",
                sustained >= 0 && gate > sustained);
        assertTrue("before it paints a card", gate < ready.lastIndexOf("clusterShowWhenReady();"));
        assertTrue("for a camera view too, not only inside the blind-spot gate",
                gate < ready.indexOf("if (!camViewCluster && blindSpotEnabled)"));
        String refused = ready.substring(gate, ready.indexOf("return;", gate));
        int notSustained = refused.indexOf("if (!sustained)");
        assertTrue("it hands the gauges back unless a sustained holder owns the projection",
                notSustained >= 0 && refused.indexOf("forceClose(") > notSustained);
    }

    @Test
    public void deterrentRecheckedAfterDispatch() throws Exception {
        String execute = body(read(CLOUD_DETERRENT), "private void executeDeterrent(String action, boolean impact) {");
        int recheck = execute.indexOf("ServiceVisit.isHidden()");
        assertTrue("a command dispatched just before a visit starts is held on its worker", recheck >= 0);
        assertTrue("a selectable pause is rechecked after dispatch",
                execute.contains("ServiceModeFeatureGate.isPaused(\"deterrence\")"));
        for (String effect : new String[] {"lastCommandTimeMs.set(", "publishActuationWindow(", "hornBudget.record(",
                "recordDeterrentFired(", "VehicleCommandRouter.getInstance().execute("}) {
            assertTrue("before " + effect, recheck < execute.indexOf(effect));
        }
        assertTrue("and sends nothing", execute.substring(recheck, execute.indexOf('}', recheck)).contains("return;"));
    }

    @Test
    public void pushToTalkRefused() throws Exception {
        RemoteCommunicationSettings.Snapshot on = RemoteCommunicationForTest.voiceOn();
        ServiceVisit.apply(true, new JSONObject()); // the camera daemon's state during a hidden visit
        RemoteCommunicationAvailability.Result talk = RemoteCommunicationAvailability.voice(false, on, false, true);
        assertFalse("push-to-talk and the speaker test are refused", talk.ready);
        assertEquals(RemoteCommunicationAvailability.PAUSED_HIDDEN, talk.code);
        assertEquals("the visit is the reason, whatever else holds", RemoteCommunicationAvailability.PAUSED_HIDDEN,
                RemoteCommunicationAvailability.voice(true, on, true, false).code);
        String paused = Messages.withLocale("en", () -> Messages.get("service_mode.paused_hidden"));
        assertEquals("the phone shows the Service Mode reason", paused,
                Messages.withLocale("en", () -> RemoteCommunicationApiHandler.availabilityReason(talk)));
        ServiceVisit.apply(false, null);
        ServiceModeFeatureGate.apply(new JSONArray().put("remote_communication"));
        RemoteCommunicationAvailability.Result selectedPause =
                RemoteCommunicationAvailability.voice(false, on, false, true);
        assertEquals(RemoteCommunicationAvailability.PAUSED_FEATURE, selectedPause.code);
        assertEquals(selectedPause.reason, RemoteCommunicationApiHandler.availabilityReason(selectedPause));
        ServiceModeFeatureGate.apply(null);
        assertTrue("no visit or selected pause: talk is ready as before",
                RemoteCommunicationAvailability.voice(false, on, false, true).ready);
        assertEquals("car_off", RemoteCommunicationAvailability.voice(true, on, false, true).code);

        String session = body(read(TALK_SOCKET), "void run() throws Exception {");
        int asks = session.indexOf("RemoteCommunicationAvailability.voice(");
        int live = session.indexOf("bridge = RemoteVoiceBridge.connect(");
        assertTrue("a talk session asks before it reaches the cabin", asks >= 0 && live > asks);
        int loop = session.indexOf("while (!stopRequested && !socket.isClosed()) {");
        int gate = session.indexOf("ServiceVisit.isHidden()", loop);
        assertTrue("a talk session already live when a visit starts ends, before more audio plays",
                loop > live && gate > loop && gate < session.indexOf("bridge.sendPcm(", loop));
        assertTrue("and tells the phone why", session.substring(gate, session.indexOf("break;", gate))
                .contains("stopReason = Messages.get(\"service_mode.paused_hidden\");"));
        assertTrue("a selected remote-communication pause ends an existing talk session",
                session.contains("ServiceModeFeatureGate.isPaused(\"remote_communication\")"));
        String api = withoutComments(read(TALK_API));
        int speakerTest = api.indexOf("\"/api/communicate/test-speaker\"");
        int testAsks = api.indexOf("RemoteCommunicationAvailability.voice(", speakerTest);
        assertTrue("the speaker test asks too", speakerTest >= 0 && testAsks > speakerTest
                && testAsks < api.indexOf("RemoteVoiceController.testSpeaker();", speakerTest));
    }

    @Test
    public void camViewShowRefusedWhileHidden() throws Exception {
        // The phone (or an automation, a key) asks for a camera view during a visit: refused with the visit's reason,
        // before any session, config write or camera warm-up.
        String routes = body(read(STREAMING_API), "private static boolean handleCamView(String path, OutputStream out)");
        String show = routes.substring(routes.indexOf("if (clean.equals(\"/api/camview/show\")) {"));
        int gate = show.indexOf("if (ServiceVisit.isHidden()) {");
        assertTrue(show, gate > 0);
        String refusal = show.substring(gate, show.indexOf("}", gate));
        assertTrue(refusal, refusal.contains("HttpResponse.sendJsonError(out, Messages.get(\"service_mode.paused_hidden\"));"));
        assertTrue(refusal, show.indexOf("return true;", gate) < show.indexOf("noteCamViewShowRequest("));
        for (String effect : new String[] {"noteCamViewShowRequest(", "persistCamViewGeometry(", "setCamViewValues(",
                "ensurePanoStartedNonBlocking(", "enableCamView("}) {
            assertTrue(effect, show.indexOf(effect) > gate);
        }
        // Hide and status stay open.
        assertFalse(routes.substring(routes.indexOf("if (clean.equals(\"/api/camview/hide\")) {"),
                routes.indexOf("if (clean.equals(\"/api/camview/show\")) {")).contains("ServiceVisit"));
    }

    @Test
    public void avasTestRefusedWhileHidden() throws Exception {
        // The AVAS test plays a tone, speech or a file, through the cabin's own audio when the exterior speaker isn't
        // there: refused with the visit's reason before anything is switched or played.
        String handle = body(read(AUDIO_API), "public static boolean handle(String method, String path, String body, "
                + "OutputStream out) throws Exception {");
        String route = handle.substring(handle.indexOf("if (cleanPath.equals(\"/api/audio/test-avas\")"));
        route = route.substring(0, route.indexOf("return true;", route.indexOf("handleTestAvas(")) + 1);
        int asks = route.indexOf("AudioPlaybackController.refusal()");
        assertTrue(route, asks > 0 && asks < route.indexOf("handleTestAvas(out, body);"));
        assertTrue(route, route.contains("HttpResponse.sendJsonError(out, refused);"));
    }

    @Test
    public void communicatePageSaysTalkIsUnavailableWhilePaused() throws Exception {
        // Not "Setup required": nothing is to be set up, talk is paused for the visit (the reason line says why).
        String page = read(COMMUNICATE_JS);
        String render = page.substring(page.indexOf("renderStatus: function () {"),
                page.indexOf("renderMessageAvailability: function (carState) {"));
        assertTrue(render.contains("var paused = status.audioState === 'paused_hidden';"));
        String line = render.substring(render.indexOf("} else if (status.audioState === 'busy') {"),
                render.indexOf("if (availability) {"));
        assertTrue(line, line.indexOf("} else if (paused) {") < line.indexOf("communicate.setup_required"));
        assertTrue(line, line.contains("this.ttSuffix('communicate.talk_unavailable', ' \\u2022 Talk unavailable')"));
        String title = render.substring(render.indexOf("var title = carOff"));
        title = title.substring(0, title.indexOf(";") + 1);
        assertTrue(title, title.indexOf("paused") < title.indexOf("communicate.setup_required"));
        assertTrue(title, title.contains("status.audioState === 'busy' || paused"));
        assertTrue(read("app/src/main/assets/web/local/communicate.html").contains("../shared/communicate.js?v=16\""));
    }

    @Test
    public void voiceOff() throws Exception {
        String voice = read(VOICE);
        String reconcile = body(voice,
                "public static void reconcile(Context context, boolean daemonReachable, boolean accOn) {");
        int settings = reconcile.indexOf("VoiceAssistantConfig.isEnabled(root)");
        int gate = reconcile.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("the assistant asks about a hidden visit after its own switch", settings >= 0 && gate > settings);
        assertTrue("the selectable voice-assistant pause is part of the same fail-closed gate",
                reconcile.contains("ServiceModeFeatureGate.isPausedInConfig(\"voice_assistant\")"));
        assertEquals("a disabled assistant reads nothing more; either Service Mode pause counts as off",
                "if (enabled && (ServiceVisit.isHiddenInConfig() || ServiceModeFeatureGate.isPausedInConfig(\"voice_assistant\"))) enabled = false",
                reconcile.substring(reconcile.lastIndexOf("if (", gate), reconcile.indexOf(';', gate)));
        // The engine is made and started in startLocked: reconcile's start, or what it held back for OverDrive's
        // step-back (the ACC-on start-up, BYD's camera view), comes after the visit gate.
        for (String effect : new String[] {"enabledSeen = enabled;", "stopLocked(\"off\");", "heldBack = cfg;",
                "startLocked(cfg, false);", "engine.ensureCapture();"}) {
            assertTrue(effect + " comes after the visit gate", reconcile.indexOf(effect) > gate);
        }
        String start = body(voice, "private static void startLocked(VoiceAssistantConfig cfg, boolean paused) {");
        assertTrue(start.contains("engine = new VoiceEngine(") && start.contains("engine.start();"));
        assertEquals("only reconcile and a press start it (and its own definition)", 3,
                count(withoutComments(voice), "startLocked("));
        // A press starts it only for what reconcile held back with the assistant seen on: never during a visit, as
        // the gate turns it off there and the off stop drops what was held back.
        String press = body(voice, "public static boolean pushToTalk() {");
        assertTrue(press, press.contains("if (e == null && heldBack != null && enabledSeen && accOnSeen"));
        assertTrue(body(voice, "private static void stopLocked(String state) {").contains("heldBack = null;"));
        int off = reconcile.indexOf("if (!enabled) {");
        assertTrue("off closes the engine: its wake word, speech, ducking and intents",
                off > gate && reconcile.indexOf("stopLocked(\"off\");", off) > off);
    }

    @Test
    public void navVoiceOff() throws Exception {
        String nav = read(NAV_VOICE);
        for (String entry : new String[] {"fun speak(text: String) {", "fun speakQueued(text: String) {"}) {
            String method = body(nav, entry);
            int gate = method.indexOf("ServiceVisit.isHiddenInConfig()");
            assertTrue(entry + " is silent during a hidden visit or selected navigation pause",
                    gate >= 0 && gate < method.indexOf("tts?.speak("));
            assertTrue(method.contains("ServiceModeFeatureGate.isPausedInConfig(\"navigation\")"));
            int returnAt = method.indexOf("return", gate);
            assertTrue(entry + " returns before speaking when navigation is paused",
                    returnAt > gate && returnAt < method.indexOf("tts?.speak("));
        }
    }

    @Test
    public void homeNoticeSilent() throws Exception {
        String notices = read(HOME_NOTICES);
        String notice = body(notices, "fun onCoreNotice(context: Context?, notice: Int, homePackage: String?) {");
        int gate = notice.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("a core notice asks about a hidden visit before it posts",
                gate >= 0 && gate < notice.indexOf("post(ctx, ") && gate < notice.indexOf("when (notice)"));
        String hidden = notice.substring(gate, notice.indexOf('}', gate));
        assertTrue("it posts nothing, so nothing sounds, and clears a notice left from before",
                hidden.contains("cancel(ctx)") && hidden.contains("return"));
        assertEquals("nothing else posts one", count(notice, "post(ctx, "),
                count(withoutComments(notices), "post(ctx, "));
    }

    // ── source helpers (the parser is SourceTextForTest's) ─────────────────────────────────────────────

    private static void assertReportsRefusal(String handler, String call) {
        int at = handler.indexOf(call);
        int reason = handler.indexOf("AudioPlaybackController.refusal()");
        assertTrue(call + " reports a refused sound with the visit's reason", at >= 0 && reason > at);
    }

    /** The first of [needles] in [text]; one of them must be there. */
    private static int firstOf(String text, String... needles) {
        int first = -1;
        for (String needle : needles) {
            int at = text.indexOf(needle);
            if (at >= 0 && (first < 0 || at < first)) first = at;
        }
        assertTrue("no side effect found", first >= 0);
        return first;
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
