package com.overdrive.app.overlay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.MessageOverlayController;
import com.overdrive.app.config.HiddenVisitForTest;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.roadsense.config.RoadSenseConfig;
import com.overdrive.app.server.Messages;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * A hidden Service Mode visit keeps OverDrive's app-process overlays, and the camera daemon's requests for them, off
 * the head unit. Android-bound code is checked in its source: the named method asks about the visit before its first
 * visible effect. The decisions that run on the JVM are checked for real.
 */
public class ServiceVisitOverlayGatesTest {
    private static final String SRC = "app/src/main/java/com/overdrive/app/";
    private static final String STATUS = SRC + "overlay/StatusOverlayService.java";
    private static final String ROADSENSE_CONFIG = SRC + "roadsense/config/RoadSenseConfig.kt";
    private static final String ROADSENSE_OVERLAY = SRC + "roadsense/overlay/RoadSenseOverlayService.kt";
    private static final String TRIP_SERVICE = SRC + "briefing/daemon/TripBriefingService.kt";
    private static final String TRIP_LAUNCHER = SRC + "briefing/app/TripBriefingLauncher.kt";
    private static final String MESSAGE_CONTROLLER = SRC + "byd/MessageOverlayController.java";
    private static final String DEFERRED_NAV = SRC + "telenav/DeferredNavManager.kt";
    private static final String CLUSTER_TEXT = SRC + "services/ClusterTextInputService.java";
    private static final String CLUSTER_TEXT_ACTIVITY = SRC + "ui/ClusterTextInputActivity.kt";
    private static final String NAV_PROMPT = SRC + "telenav/NavPromptOverlay.kt";
    private static final String MESSAGE_SERVICE = SRC + "overlay/MessageOverlayService.java";
    private static final String GLASS_OVERLAY = SRC + "overlay/GlassWidgetsOverlayService.kt";
    private static final String GLASS_API = SRC + "server/GlassWidgetsApiHandler.java";
    private static final String SERVER_EN = "app/src/main/assets/server-i18n/en.json";

    @Before
    public void setUp() {
        HiddenVisitForTest.reset();
    }

    @After
    public void tearDown() {
        HiddenVisitForTest.reset();
    }

    @Test
    public void statusPillHiddenDuringVisit() throws Exception {
        String service = read(STATUS);
        String updateUi = body(service, "private void updateUI() {");
        int runningGuard = updateUi.indexOf("if (!running.get()) return;");
        int gate = updateUi.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("updateUI asks about a hidden visit right after its running guard",
                runningGuard >= 0 && gate > runningGuard);
        String beforeGate = updateUi.substring(0, gate);
        for (String effect : new String[] {"createOverlay()", "removeOverlay()", "publishHomeStatus(",
                "setVisibility(", "setActionBarExpanded(", "CloseVisible("}) {
            assertFalse(effect + " runs before the visit gate", beforeGate.contains(effect));
        }
        String block = updateUi.substring(gate, updateUi.indexOf('}', gate));
        assertTrue("the pill, its chips and both close buttons go", block.contains("hideForServiceVisit();"));
        assertTrue("and updateUI stops there", block.contains("return;"));
        String hide = body(service, "private void hideForServiceVisit() {");
        assertTrue(hide.contains("removeOverlay();"));
        assertTrue(hide.contains("publishHomeStatus(com.overdrive.rails.bar.HomeStatus.NONE);"));
        assertTrue(hide.contains("setCamCloseVisible(false);"));
        assertTrue(hide.contains("setBsCloseVisible(false);"));

        String reconcile = body(service, "private void reconcileCloseButtons() {");
        int closeGate = reconcile.indexOf(
                "boolean hiddenVisit = com.overdrive.app.config.ServiceVisit.isHiddenInConfig();");
        assertTrue("a close-button edge or a poll can't bring a close button back during the visit",
                closeGate >= 0 && closeGate < reconcile.indexOf("setBsCloseVisible("));
        assertTrue("the blind-spot close button",
                reconcile.contains("boolean bsVisible = bsCardWantsClose && !hiddenVisit;"));
        assertTrue("the camera-view close button",
                reconcile.contains("boolean camVisible = camViewWantsClose && !bsCardWantsClose && !hiddenVisit;"));

        assertFalse("the poll keeps running: it drives the cabin audio, the voice assistant and ACC edges",
                body(service, "private void pollStatus() {").contains("ServiceVisit"));
    }

    @Test
    public void nullLaunchIntentSafe() throws Exception {
        String build = body(read(STATUS), "private Notification buildNotification() {");
        int launch = build.indexOf("getLaunchIntentForPackage(getPackageName())");
        int check = build.indexOf("if (intent == null)");
        int fallback = build.indexOf("com.overdrive.app.ui.MainActivity.class");
        int pending = build.indexOf("PendingIntent.getActivity(");
        assertTrue("the launch entry is read", launch >= 0);
        assertTrue("and checked for null (MainActivity disabled) before the PendingIntent",
                check > launch && check < pending);
        assertTrue("which then holds the explicit entry instead", fallback > check && fallback < pending);
        assertTrue("started as a new task, like the launch entry",
                build.substring(fallback, pending).contains("Intent.FLAG_ACTIVITY_NEW_TASK"));
        assertEquals(1, count(build, "PendingIntent.getActivity("));
        assertTrue(build.contains("PendingIntent.getActivity(this, 0, intent,"));
    }

    @Test
    public void cabinTrackFollowsKeep() throws Exception {
        String reconcile = body(read(STATUS), "private void reconcileAudioCapture() {");
        int decision = reconcile.indexOf("boolean shouldCapture =");
        assertTrue(decision >= 0);
        String statement = reconcile.substring(decision, reconcile.indexOf(';', decision));
        assertTrue("the clip audio is captured only when the visit doesn't suppress cabin audio",
                statement.contains("!com.overdrive.app.config.ServiceVisit.suppressesInConfig("));
        assertTrue(statement.contains("ServiceVisit.KEEP_CABIN_AUDIO"));
        assertTrue("decided before the demand is set",
                decision < reconcile.indexOf("setRecordingDemand(shouldCapture)"));

        HiddenVisitForTest.hiddenInConfig(null);
        assertTrue("a hidden visit drops the clip audio by default",
                ServiceVisit.suppressesInConfig(ServiceVisit.KEEP_CABIN_AUDIO));
        HiddenVisitForTest.hiddenInConfig(new JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true));
        assertFalse("unless the owner keeps cabin audio",
                ServiceVisit.suppressesInConfig(ServiceVisit.KEEP_CABIN_AUDIO));
        HiddenVisitForTest.noVisitInConfig();
        assertFalse("outside a hidden visit nothing changes",
                ServiceVisit.suppressesInConfig(ServiceVisit.KEEP_CABIN_AUDIO));
    }

    @Test
    public void roadsenseAppSideHonoursPause() throws Exception {
        HiddenVisitForTest.hiddenInConfig(null);
        assertTrue("a hidden visit keeps the RoadSense pill off", RoadSenseConfig.overlayPausedByServiceMode());
        HiddenVisitForTest.noVisitInConfig();
        assertFalse("no visit: the pill shows as before", RoadSenseConfig.overlayPausedByServiceMode());

        String config = withoutComments(read(ROADSENSE_CONFIG));
        int shouldShowAt = config.indexOf("fun overlayShouldShow(): Boolean =");
        String shouldShow = config.substring(shouldShowAt, config.indexOf("fun warnsFor(", shouldShowAt));
        int policy = shouldShow.indexOf("RoadSenseOverlayPolicy.shouldShow(");
        int paused = shouldShow.indexOf("!overlayPausedByServiceMode()");
        assertTrue("overlayShouldShow honours Service Mode", paused >= 0);
        assertTrue("after the feature's own switches, so a disabled RoadSense reads nothing more",
                policy >= 0 && policy < paused);
        int pausedAt = config.indexOf("fun overlayPausedByServiceMode(): Boolean =");
        String pausedBody = config.substring(pausedAt, config.indexOf("\n\n", pausedAt));
        assertTrue(pausedBody.contains("ServiceVisit.isHiddenInConfig()"));
        assertTrue("the existing \"roadsense\" pause, which the app side ignored",
                pausedBody.contains("ServiceModeFeatureGate.isPausedInConfig(\"roadsense\")"));

        String overlay = read(ROADSENSE_OVERLAY);
        for (String startPath : new String[] {
                "override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {",
                "fun startIfPermitted(context: Context, knownShouldShow: Boolean? = null): Boolean {",
                "fun syncWithConfig(context: Context): Boolean {",
                "private fun startPolling() {"}) {
            assertTrue(startPath + " asks overlayShouldShow",
                    body(overlay, startPath).contains(".overlayShouldShow()"));
        }
    }

    @Test
    public void tripBriefingGated() throws Exception {
        String service = read(TRIP_SERVICE);
        String live = body(service, "private fun livePending(): PublishedOffer? {");
        int gate = live.indexOf("ServiceVisit.isHidden()");
        assertTrue("the daemon's pending offer asks about a hidden visit", gate >= 0);
        assertTrue("before any offer is returned, a test offer too", gate < live.indexOf("return p"));
        String hidden = live.substring(gate, live.indexOf('}', gate));
        assertTrue("the offer is dropped rather than shown after the visit", hidden.contains("withdraw(p)"));
        assertTrue(hidden.contains("return null"));
        assertTrue("the /status marker reads it",
                body(service, "fun pendingOfferMarker(): JSONObject? {").contains("livePending()"));
        assertTrue("the offer fetch reads it",
                body(service, "fun pendingOfferJson(): JSONObject? {").contains("livePending()"));

        String launcher = withoutComments(read(TRIP_LAUNCHER));
        String start = body(launcher,
                "fun start(ctx: Context, app: String, label: String, lat: Double, lng: Double): Boolean {");
        int startGate = start.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("a yes starts no directions during a hidden visit",
                startGate >= 0 && startGate < start.indexOf("when (app)"));
        assertTrue("and reports it handled, so no failure toast shows",
                start.substring(startGate, start.indexOf('}', startGate)).contains("return true"));
        assertEquals("OverDrive's own map opens only through start()",
                count(start, "startOverDrive(") + 1, count(launcher, "startOverDrive("));
        String settings = body(launcher, "fun openSettings(ctx: Context) {");
        int settingsGate = settings.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("the card's settings key opens no OverDrive screen",
                settingsGate >= 0 && settingsGate < settings.indexOf("startActivity("));
    }

    @Test
    public void messageOverlayGated() throws Exception {
        ServiceVisit.apply(true, new JSONObject()); // the camera daemon's state during a hidden visit
        long started = System.nanoTime();
        MessageOverlayController.DisplayResult toast = Messages.withLocale("en", () ->
                MessageOverlayController.showToastAcknowledged("Hello", "short", "bottom", "info"));
        MessageOverlayController.DisplayResult dialog = Messages.withLocale("en", () ->
                MessageOverlayController.showDialogAcknowledged("Title", "Body", "OK", "info", 0));
        long tookMs = (System.nanoTime() - started) / 1_000_000L;
        String paused = Messages.withLocale("en", () -> Messages.get("service_mode.paused_hidden"));
        assertFalse(toast.displayed);
        assertFalse(dialog.displayed);
        assertEquals("the caller learns why", paused, toast.reason);
        assertEquals(paused, dialog.reason);
        assertTrue("refused at once, without waiting out the acknowledgement", tookMs < 2_000L);
        assertFalse(MessageOverlayController.showToast("Hello", "short", "bottom", "info"));
        assertFalse(MessageOverlayController.showDialog("Title", "Body", "OK", "info", 0));
        assertEquals("Paused while OverDrive is hidden by Service Mode.",
                new JSONObject(read(SERVER_EN)).getJSONObject("service_mode").getString("paused_hidden"));

        String controller = withoutComments(read(MESSAGE_CONTROLLER));
        String dispatchSignature = "private static DisplayResult dispatchAcknowledged(CommandFactory factory) {";
        for (String entry : new String[] {"public static boolean showToast(", "public static boolean showDialog(",
                dispatchSignature}) {
            String method = body(controller, entry);
            int gate = method.indexOf("ServiceVisit.isHidden()");
            assertTrue(entry + " refuses before its am command", gate >= 0 && gate < method.indexOf("exec("));
        }
        String dispatch = body(controller, dispatchSignature);
        assertTrue("and before it opens the acknowledgement socket",
                dispatch.indexOf("ServiceVisit.isHidden()") < dispatch.indexOf("new ServerSocket()"));
        int listener = controller.indexOf("ServiceVisit.addListener(");
        assertTrue("a message already on screen goes when a hidden visit starts", listener >= 0
                && controller.substring(listener, controller.indexOf(';', listener)).contains("dismiss()"));
    }

    @Test
    public void deferredNavGated() throws Exception {
        String onAccOn = body(read(DEFERRED_NAV), "private fun onAccOn() {");
        int gate = onAccOn.indexOf("ServiceVisit.isHidden()");
        int inFlight = onAccOn.indexOf("promptInFlight.compareAndSet(");
        assertTrue("the ACC-on offer asks about a hidden visit first", gate >= 0 && gate < inFlight);
        assertFalse("and keeps the target for an ACC-on after the visit",
                onAccOn.substring(0, inFlight).contains("clearPendingNav"));
        int settle = onAccOn.indexOf("Thread.sleep(SHOW_DELAY_MS)");
        int recheck = onAccOn.indexOf("ServiceVisit.isHidden()", settle);
        int send = onAccOn.indexOf("sendShowPrompt(");
        assertTrue("a visit that starts during the settle wait keeps the prompt off too",
                settle >= 0 && recheck > settle && recheck < send);
        assertFalse(onAccOn.substring(recheck, send).contains("clearPendingNav"));
    }

    @Test
    public void clusterTextInputGated() throws Exception {
        String event = body(read(CLUSTER_TEXT),
                "@Override public void onAccessibilityEvent(AccessibilityEvent event) {");
        int workerGate = event.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("no daemon call or window scan during a hidden visit",
                workerGate >= 0 && workerGate < event.indexOf("readSession()"));
        int post = event.indexOf("main.post(");
        int mainGate = event.indexOf("ServiceVisit.isHidden()", post);
        int open = event.indexOf("ClusterTextInputActivity.openAutomatic(");
        assertTrue("and the keyboard doesn't open on the head unit if a visit started meanwhile",
                post >= 0 && mainGate > post && mainGate < open);
    }

    @Test
    public void pausedServicesFollowVisit() throws Exception {
        String service = read(STATUS);
        assertTrue("listens while it runs",
                body(service, "public int onStartCommand(Intent intent, int flags, int startId) {")
                        .contains("ServiceVisit.addListener(serviceVisitListener)"));
        assertTrue("and stops listening with it",
                body(service, "public void onDestroy() {")
                        .contains("ServiceVisit.removeListener(serviceVisitListener)"));
        String changed = body(service, "private void onServiceVisitChanged(boolean hidden) {");
        assertTrue(changed.contains("syncPausedServices(hidden)"));
        assertTrue("the pill follows at once, not a poll later", changed.contains("rescheduleImmediatePoll"));
        assertTrue("a Trip Briefing card goes when the visit starts",
                changed.contains("TripBriefingPrompt::dismiss"));
        String sync = body(service, "private void syncPausedServices(boolean hidden) {");
        assertTrue("RoadSense's overlay stops, and comes back through its own start path",
                sync.contains("RoadSenseOverlayService.Companion.syncWithConfig("));
        assertTrue("so do the widgets, with the widgets pause",
                sync.contains("GlassWidgetsOverlayService.Companion.syncWithConfig("));
        int hiddenOnly = sync.indexOf("if (hidden)");
        assertTrue("a message on screen goes when the visit starts",
                hiddenOnly >= 0 && sync.indexOf("MessageOverlayService.class") > hiddenOnly);
    }

    @Test
    public void onScreenPromptsDismissedOnHide() throws Exception {
        String changed = body(read(STATUS), "private void onServiceVisitChanged(boolean hidden) {");
        int hiddenOnly = changed.indexOf("if (hidden)");
        int navPrompt = changed.indexOf("handler.post(com.overdrive.app.telenav.NavPromptOverlay::dismiss)");
        assertTrue("the \"navigate in the car?\" prompt goes when the visit starts, not 20 s later",
                hiddenOnly >= 0 && navPrompt > hiddenOnly);
        assertTrue("its dismiss takes the window down",
                body(read(NAV_PROMPT), "fun dismiss() {").contains("wm?.removeView(v)"));

        String keyboard = read(CLUSTER_TEXT_ACTIVITY);
        String listener = withoutComments(keyboard);
        int declared = listener.indexOf("private val serviceVisitListener = ServiceVisit.Listener { hidden ->");
        assertTrue("the cluster keyboard listens for the visit", declared >= 0);
        String onHide = listener.substring(declared, listener.indexOf("\n    }", declared));
        assertTrue("and closes itself on the UI thread when it starts",
                onHide.contains("if (hidden) runOnUiThread") && onHide.contains("finish()"));
        String onCreate = body(keyboard, "override fun onCreate(savedInstanceState: Bundle?) {");
        int listens = onCreate.indexOf("ServiceVisit.addListener(serviceVisitListener)");
        int alreadyHidden = onCreate.indexOf("if (ServiceVisit.isHidden())", listens);
        int prepares = onCreate.indexOf("prepare(intent.getLongExtra(EXTRA_TARGET, 0L))");
        assertTrue("it listens, then checks, before it asks for a field: no gap for a visit that just started",
                listens >= 0 && alreadyHidden > listens && alreadyHidden < prepares);
        assertTrue(onCreate.substring(alreadyHidden, prepares).contains("finish()"));
        assertTrue("and stops listening when it goes", body(keyboard, "override fun onDestroy() {")
                .contains("ServiceVisit.removeListener(serviceVisitListener)"));
    }

    @Test
    public void messageOverlayServiceRefusesWhileHidden() throws Exception {
        String start = body(read(MESSAGE_SERVICE),
                "@Override public int onStartCommand(Intent intent, int flags, int startId) {");
        int gate = start.indexOf("ServiceVisit.isHiddenInConfig()");
        assertTrue("the app side refuses a message that started before the visit began", gate >= 0);
        for (String show : new String[] {"showDialog(intent)", "showToast(intent)",
                "showStyledToastFallback(intent)"}) {
            assertTrue(show + " comes after the visit gate", start.indexOf(show) > gate);
        }
        String refused = start.substring(gate, start.indexOf('}', gate));
        assertTrue("the daemon hears at once, rather than waiting out its acknowledgement",
                refused.contains("sendAcknowledgement(intent, false,"));
        assertTrue("and the service stops", refused.contains("stopSelf();"));
        assertTrue(refused.contains("return START_NOT_STICKY;"));
    }

    /** A check, not new code: the widgets already pause with the "widgets" feature, which a hidden visit includes. */
    @Test
    public void glassWidgetsPauseWithTheWidgetsFeature() throws Exception {
        String overlay = read(GLASS_OVERLAY);
        assertTrue(body(overlay, "private fun loadSettings(force: Boolean): Settings? = try {")
                .contains("ServiceModeFeatureGate.isPausedInConfig(\"widgets\")"));
        assertTrue(body(overlay, "fun syncWithConfig(context: Context): Boolean {")
                .contains("ServiceModeFeatureGate.isPausedInConfig(\"widgets\")"));
        String api = read(GLASS_API);
        assertTrue(body(api, "public static boolean sync() {")
                .contains("ServiceModeFeatureGate.isPaused(\"widgets\")"));
        assertTrue(body(api, "private static Boolean arrange() {")
                .contains("ServiceModeFeatureGate.isPaused(\"widgets\")"));
    }

    // ── source helpers ──────────────────────────────────────────────────────────────────────────────────

    /** The code of the method that starts at {@code signature}, through its closing brace, without comments. */
    private static String body(String source, String signature) {
        String code = withoutComments(source);
        int start = code.indexOf(signature);
        assertTrue("missing: " + signature, start >= 0);
        assertEquals("not unique: " + signature, start, code.lastIndexOf(signature));
        int depth = 0;
        for (int i = code.indexOf('{', start); i >= 0 && i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '"' || c == '\'') {
                i = endOfLiteral(code, i);
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return code.substring(start, i + 1);
            }
        }
        throw new AssertionError("unbalanced: " + signature);
    }

    /** {@code source} without its line and block comments; string and char literals are kept as they are. */
    private static String withoutComments(String source) {
        StringBuilder code = new StringBuilder(source.length());
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '"' || c == '\'') {
                int end = endOfLiteral(source, i);
                code.append(source, i, end + 1);
                i = end;
            } else if (c == '/' && i + 1 < source.length() && source.charAt(i + 1) == '/') {
                int lineEnd = source.indexOf('\n', i);
                i = (lineEnd < 0 ? source.length() : lineEnd) - 1;
            } else if (c == '/' && i + 1 < source.length() && source.charAt(i + 1) == '*') {
                int commentEnd = source.indexOf("*/", i + 2);
                i = commentEnd < 0 ? source.length() : commentEnd + 1;
            } else {
                code.append(c);
            }
        }
        return code.toString();
    }

    private static int endOfLiteral(String source, int open) {
        char quote = source.charAt(open);
        for (int i = open + 1; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\\') i++;
            else if (c == quote) return i;
        }
        throw new AssertionError("unterminated literal at " + open);
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) n++;
        return n;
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
