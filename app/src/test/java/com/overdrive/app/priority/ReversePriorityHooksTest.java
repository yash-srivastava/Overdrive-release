package com.overdrive.app.priority;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * Where OverDrive steps back for BYD's camera view and the ACC-on start-up: the inputs reach {@link ReversePriority},
 * the non-critical work asks it, and what must never wait doesn't. Source-level, like the other contract tests: these
 * paths need a car (or a shell daemon) to run.
 */
public class ReversePriorityHooksTest {

    private static final String MAIN = "app/src/main/java/com/overdrive/app/";

    @Test
    public void theInputsReachTheSourceOfTruth() throws IOException {
        String daemon = read(MAIN + "daemon/CameraDaemon.java");
        assertTrue(daemon.contains("com.overdrive.app.priority.ReversePriority.start();"));
        assertOrdered(body(daemon, "public static void onGearChanged(int gear)"),
                "BydCameraViewWatch.onGearChanged(gear)", "ReversePriority.onGear(gear)");
        String acc = body(read(MAIN + "monitor/AccMonitor.java"), "private static void notifyAccEdge(boolean isAccOn)");
        assertTrue(acc.contains("ReversePriority.onAcc(isAccOn)"));
        String watch = body(read(MAIN + "camera/BydCameraViewWatch.java"), "private void fill()");
        assertTrue(watch.contains("ReversePriority.onViewLook("));
        // The app process hears it on every change, and catches a missed broadcast up from /status.
        String status = read(MAIN + "server/HttpServer.java");
        assertTrue(status.contains("status.put(com.overdrive.app.priority.PriorityWord.STATUS_KEY, priority)"));
        String overlay = read(MAIN + "overlay/StatusOverlayService.java");
        assertTrue(overlay.contains("PriorityClient.register(this, handler)"));
        assertOrdered(body(overlay, "private void parseStatus(JSONObject status, long fetchStartElapsedMs)"),
                "PriorityClient.fromStatus(status)", "recordingStatus");
    }

    @Test
    public void theWordIsTheShellDaemonsOnly() throws IOException {
        assertTrue(PriorityWord.SENDER_PERMISSION.equals("android.permission.DUMP"));
        String send = body(read(MAIN + "priority/ReversePriority.java"), "private void sendWord()");
        assertTrue(send.contains(".setPackage(PriorityWord.CORE)"));
        assertTrue(send.contains("FLAG_RECEIVER_REGISTERED_ONLY"));
        // A binder call from the shell context, never an `am` process.
        assertFalse(send.contains("exec("));
        String register = body(read(MAIN + "priority/PriorityClient.java"), "public static void register(");
        assertTrue(register.contains("PriorityWord.SENDER_PERMISSION, handler)"));
    }

    @Test
    public void voicePausesItsAlwaysOnListeningAndAPressStillWorks() throws IOException {
        String runtime = read(MAIN + "voice/VoiceAssistantRuntime.java");
        String reconcile = body(runtime, "public static void reconcile(");
        assertOrdered(reconcile, "boolean held = PriorityClient.held();", "if (held) {", "heldBack = cfg;",
                "startLocked(cfg, false);", "engine.setPaused(held);");
        assertTrue(body(runtime, "public static void pushToTalk()").contains("startLocked(heldBack"));
        String engine = read(MAIN + "voice/VoiceEngine.java");
        assertTrue(body(engine, "void ensureCapture()").contains("(wakeLoaded && !paused) || wantsCapture"));
        assertTrue(body(engine, "private void beginTurn(").contains("if (wake == null || paused) {"));
        assertTrue(engine.contains("if (wake != null && now >= refractoryUntil && !paused)"));
        // Its microphone goes: no wake capture while paused and armed.
        assertTrue(body(engine, "private void applyPause()").contains("captureOff();"));
    }

    @Test
    public void roadSensesDetectionWaitsButItsWarningsDont() throws IOException {
        String c = read(MAIN + "roadsense/RoadSenseController.kt");
        String transition =
                between(c, "private fun applyRegimeTransitionLocked(", "private fun pauseDetectionLocked(");
        assertTrue(transition.contains("VehicleStateGate.sidecarWaits(true, runningFast, held)"));
        assertTrue(transition.contains("VehicleStateGate.sidecarWaits(false, runningFast, held)"));
        // the regime itself still follows the gear: the overlay and the approach warnings go on
        String poll = between(c, "fun onVehicleStatePoll() {", "private fun applyRegimeTransitionLocked(");
        assertTrue(poll.contains("VehicleStateGate.evaluate(accOn, accAuth, gear)"));
        assertTrue(poll.contains("synchronized(lifecycleLock) { if (started) resumeDetectionLocked(now) }"));
        // a hold that begins while it detects (no regime edge) pauses the stream too
        assertTrue(poll.contains("synchronized(lifecycleLock) { if (started) pauseDetectionLocked() }"));
        String stall = between(c, "SIDECAR STALL RECOVERY", "val rawPose");
        assertTrue(stall.contains("!detectionOwed"));
        assertTrue(between(c, "private fun maybeSync(", "lastSyncMs < 0L").contains("ReversePriority.held()"));
    }

    @Test
    public void theBackgroundJobsAskFirst() throws IOException {
        String daemon = read(MAIN + "daemon/CameraDaemon.java");
        assertTrue(daemon.contains("ReversePriority.whenFree(com.overdrive.app.genai.GenAiInsights::catchUpAsync)"));
        assertTrue(daemon.contains("com.overdrive.app.server.RecordingsIndex.getInstance()::warmupAsync)"));
        assertTrue(daemon.contains("ReversePriority.whenFree(() -> com.overdrive.app.server.RecordingsIndex"));
        assertOrdered(daemon, "if (com.overdrive.app.priority.ReversePriority.held()) return;",
                "GeoBackfillSweep.run();");
        assertOrdered(daemon, "if (com.overdrive.app.priority.ReversePriority.held()) return;",
                "AnalyticsPinger.INSTANCE.maybePing(");
        assertTrue(body(read(MAIN + "storage/StorageManager.java"), "private void enqueueMediaScan(Runnable task)")
                .contains("ReversePriority.whenFree("));
        assertTrue(read(MAIN + "server/timeline/TimelineEnricher.java")
                .contains("if (com.overdrive.app.priority.ReversePriority.held()) {"));
        assertTrue(read(MAIN + "monitor/DataUsageMonitor.java")
                .contains("if (!com.overdrive.app.priority.ReversePriority.held()) safeSampleTick();"));
        assertOrdered(read(MAIN + "updater/AutoUpdateScheduler.java"),
                "if (com.overdrive.app.priority.ReversePriority.held()) return;", "checkOnce(app);");
        assertTrue(read(MAIN + "rails/bundle/LauncherBundle.java")
                .contains("() -> driving() || com.overdrive.app.priority.ReversePriority.held()"));
        String signals = read(MAIN + "safekeep/UploadSignals.java");
        assertTrue(signals.contains("s.priorityHeld = com.overdrive.app.priority.ReversePriority.held();"));
        assertTrue(signals.contains("return bsVisible || voiceBusy || devView || priorityHeld;"));
    }

    @Test
    public void theMapStaysQuietUnderBydsViewAndDoesntStartThere() throws IOException {
        String prefetch = read(MAIN + "navmap/MapTilePrefetcher.kt");
        assertTrue(prefetch.contains("if (!hold.request(Runnable { prefetchAround("));
        assertTrue(prefetch.contains("if (hold.held || inFlight || placeQueue.isEmpty()) return"));
        String pane = read(MAIN + "rails/panes/Pane.java");
        String retry = body(pane, "private void retryHeldStart(Intent intent, int seq)");
        assertOrdered(retry, "if (!shown) {", "heldForShown = () -> retryHeldStart(intent, seq);",
                "PaneTasks.start(intent, displayId");
        assertTrue(body(pane, "void setShown(boolean s)").contains("handler.post(held);"));
    }

    @Test
    public void whatTheDriverSeesNeverAsks() throws IOException {
        // Recording, the cluster, the bar and the camera path never look at the priority.
        for (String f : new String[] {
                "recording/RecordingModeManager.java",
                "surveillance/GpuSurveillancePipeline.java",
                "camera/PanoramicCameraGpu.java",
                "rails/bar/BarHost.java",
                "customlayouts/daemon/CustomLayoutsController.java",
        }) {
            String src;
            try {
                src = read(MAIN + f);
            } catch (IOException absent) {
                continue; // (the OSS build's stand-in)
            }
            assertFalse(f, src.contains("ReversePriority"));
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────────────

    private static void assertOrdered(String source, String... needles) {
        int previous = -1;
        for (String needle : needles) {
            int position = source.indexOf(needle, previous + 1);
            assertTrue("Missing or out of order: " + needle, position > previous);
            previous = position;
        }
    }

    /** From {@code signature} to the next member at the same indent ("\n    " then a letter or '@'). */
    private static String body(String src, String signature) {
        int at = src.indexOf(signature);
        assertTrue(signature, at >= 0);
        int from = at + signature.length();
        int end = src.length();
        for (String next : new String[] {"\n    private ", "\n    public ", "\n    static ", "\n    void ",
                "\n    boolean ", "\n    @", "\n    /**", "\n    // ──", "\n    fun ", "\n    override "}) {
            int i = src.indexOf(next, from);
            if (i >= 0 && i < end) end = i;
        }
        return src.substring(at, end);
    }

    private static String between(String src, String from, String to) {
        int a = src.indexOf(from);
        assertTrue(from, a >= 0);
        int b = src.indexOf(to, a + from.length());
        assertTrue(to, b >= 0);
        return src.substring(a, b);
    }

    private static String read(String relativePath) throws IOException {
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
        throw new IOException("not found: " + relativePath);
    }
}
