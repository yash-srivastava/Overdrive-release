package com.overdrive.app.server;

import static com.overdrive.app.config.SourceTextForTest.body;
import static com.overdrive.app.config.SourceTextForTest.count;
import static com.overdrive.app.config.SourceTextForTest.withoutComments;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.monitor.AccMonitorForTest;
import com.overdrive.app.navmap.cluster.ClusterGuidanceDaemon;
import com.overdrive.app.navmap.cluster.ClusterGuidanceFrame;
import com.overdrive.app.surveillance.ClusterProjectionController;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A hidden Service Mode visit keeps the instrument cluster and the HUD stock: no OverDrive takeover opens on DiLink
 * 3/4, nothing starts on the DiLink 5 cluster and no guidance reaches the strip or the HUD. What is on the cluster when
 * the visit starts closes in the ACC-off order, and its end runs the public ACC-on auto-starts again, only with ACC
 * on. Android-bound code is checked in its source (the named method asks about the visit before its first effect);
 * the decisions that run on the JVM are checked for real.
 */
public class ServiceVisitClusterTest {
    private static final String SRC = "app/src/main/java/com/overdrive/app/";
    private static final String PROJECTION = SRC + "surveillance/ClusterProjectionController.java";
    private static final String CAST = SRC + "launcher/ClusterCast.java";
    private static final String DI5 = SRC + "launcher/DiLink5ClusterCast.kt";
    private static final String GUIDANCE = SRC + "navmap/cluster/ClusterGuidanceDaemon.java";
    private static final String ACC = SRC + "monitor/AccMonitor.java";
    private static final String DAEMON = SRC + "daemon/CameraDaemon.java";
    private static final String HTTP = SRC + "server/HttpServer.java";
    private static final String SERVER_EN = "app/src/main/assets/server-i18n/en.json";
    private static final String PAUSED = "Messages.get(\"service_mode.paused_hidden\")";

    @Before
    public void setUp() throws Exception {
        ServiceVisitTestSupport.resetShared();
    }

    @After
    public void tearDown() throws Exception {
        ServiceVisitTestSupport.resetShared();
    }

    @Test
    public void takeoverRefusedWhileHidden() throws Exception {
        String projection = read(PROJECTION);
        String open = body(projection, "public boolean requestOpen() {");
        int shutting = open.indexOf("if (shuttingDown) return false;");
        int gate = open.indexOf("if (pausedForServiceVisit()) return false;");
        assertTrue("a DiLink 3/4 open is refused beside the shutting-down check", shutting >= 0 && gate > shutting);
        for (String effect : new String[] {"lastSignalMs = ", "if (st == ST_OPEN || st == ST_OPENING) return true;",
                "projState = ST_OPENING;", "projHandler.post("}) {
            assertTrue(effect + " comes after the visit gate", open.indexOf(effect) > gate);
        }
        int locked = open.indexOf("synchronized (this) {");
        int again = open.indexOf("if (pausedForServiceVisit()) return false;", locked);
        assertTrue("asked again under the lock a force-close takes, so an open that races the visit's start loses",
                locked > gate && again > locked
                        && again < open.indexOf("if (projState == ST_OPEN || projState == ST_OPENING) {", locked)
                        && again < open.indexOf("projState = ST_OPENING;"));

        String sustained = body(projection, "private boolean acquireSustained(String token, boolean notifySelection) {");
        int held = sustained.indexOf("if (pausedForServiceVisit()) return false;");
        assertTrue("a map, cast, camera view, mirror or Layouts hold is refused before anything is held",
                held >= 0 && held < sustained.indexOf("sustainedHolders.add(holderToken)")
                        && held < sustained.indexOf("LayoutModeGate.allowsSustainedToken("));
        assertTrue("and every hold opens through requestOpen",
                sustained.indexOf("if (!requestOpen())") > sustained.indexOf("sustainedHolders.add(holderToken)"));
        // The automatic map and cast holds go through it too: the refusal stands even when Custom Layouts' claim on
        // automatic projection has dropped.
        for (String automatic : new String[] {"return acquireSustained(\"map\", false);",
                "return acquireSustained(\"castapp\", false);"}) {
            assertTrue(automatic, projection.contains(automatic));
        }

        // The owner's legacy cast is told why, not that the projection is busy.
        String admitted = squash(body(read(CAST),
                "private static boolean startAdmitted(String pkg, boolean explicitSelection) {"));
        int refused = admitted.indexOf("if(!acquired){");
        assertTrue(refused >= 0);
        assertTrue("a cast refused by the visit reports the Service Mode reason", admitted.substring(refused,
                admitted.indexOf('}', refused)).contains("returnrefuse(ClusterProjectionController.pausedForServiceVisit()"
                + "?com.overdrive.app.server." + squash(PAUSED) + ":userReason(\"legacy_busy\"));"));

        assertFalse("no visit: takeovers open as before", ClusterProjectionController.pausedForServiceVisit());
        ServiceVisit.apply(true, new JSONObject()); // the camera daemon's state during a hidden visit
        assertTrue("a hidden visit refuses every DiLink 3/4 takeover", ClusterProjectionController.pausedForServiceVisit());
        ServiceVisit.apply(false, null);
        assertFalse("and admits them again when it ends", ClusterProjectionController.pausedForServiceVisit());
        assertEquals("Paused while OverDrive is hidden by Service Mode.",
                new JSONObject(read(SERVER_EN)).getJSONObject("service_mode").getString("paused_hidden"));
    }

    @Test
    public void refusalReadsLiveState() throws Exception {
        // Each refusal is a read of the visit at that moment, never a flag that a listener keeps.
        assertEquals("publicstaticbooleanpausedForServiceVisit(){returncom.overdrive.app.config.ServiceVisit.isHidden();}",
                squash(body(read(PROJECTION), "public static boolean pausedForServiceVisit() {")));
        for (String gated : new String[] {PROJECTION, DI5, GUIDANCE}) {
            assertFalse(gated + " keeps no visit flag of its own", read(gated).contains("ServiceVisit.addListener"));
        }
        assertTrue(body(read(DI5), "private fun startTarget(target: LaunchTarget, preempt: Boolean = true): StartTicket? {")
                .contains("if (ServiceVisit.isHidden()) {"));

        // Hold the visit's listener thread, so no listener has run when the takeovers ask.
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ServiceVisit.addListener(hidden -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            ServiceVisit.apply(true, new JSONObject());
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue("refused the moment the visit starts, before any listener has run",
                    ClusterProjectionController.pausedForServiceVisit());
            assertFalse("a guidance frame too", ClusterGuidanceDaemon.submit(frame(), 1L));
            ServiceVisit.apply(false, null);
            assertFalse("admitted the moment the visit ends while the listeners still wait, so the first start after "
                    + "it (Custom Layouts' own resume) is not refused", ClusterProjectionController.pausedForServiceVisit());
        } finally {
            release.countDown();
        }
    }

    @Test
    public void activeTakeoverClosedOnHide() throws Exception {
        String acc = read(ACC);
        String code = withoutComments(acc);
        // The camera daemon listens as it marks itself the cluster owner, before its HTTP server restores a visit.
        String owner = body(acc, "public static void markClusterRecoveryOwner() {");
        int marked = owner.indexOf("clusterRecoveryOwner = true;");
        assertTrue("the cluster owner listens for a hidden visit",
                marked >= 0 && owner.indexOf("ServiceVisit.addListener(SERVICE_VISIT_CLUSTER);") > marked);
        assertEquals("once", 1, count(code, "ServiceVisit.addListener("));
        String daemon = withoutComments(read(DAEMON));
        int ownerMarked = daemon.indexOf("AccMonitor.markClusterRecoveryOwner();");
        assertTrue("before Service Mode starts",
                ownerMarked >= 0 && daemon.indexOf("new Thread(httpServer::start, \"HttpServer\").start();") > ownerMarked);
        assertTrue(body(read(HTTP), "public void start() {").contains("ServiceModeManager.start();"));

        // The listener only queues the work, in order, on the cluster's own thread: the visit's is shared.
        int at = code.indexOf("SERVICE_VISIT_CLUSTER = hidden -> {");
        String listener = squash(code.substring(at, code.indexOf("};", at)));
        assertTrue(listener.contains("ServiceVisitCluster.WORKER.execute(hidden?AccMonitor::closeClusterForServiceVisit"
                + ":AccMonitor::resumeClusterAfterServiceVisit);"));
        assertTrue("one thread, so a resume never overlaps the pause before it",
                body(acc, "private static final class ServiceVisitCluster {").contains("Executors.newSingleThreadExecutor("));

        // What is on the cluster closes in the ACC-off order; the car stays on, so the cast app and Layouts go back
        // to the head unit as on the owner's Stop, and Custom Layouts, which pauses itself, is waited for.
        String edge = body(acc, "private static void notifyAccEdge(boolean isAccOn) {");
        int off = edge.indexOf("if (!isAccOn) {");
        String accOff = squash(edge.substring(off, edge.indexOf("return;", off)));
        String pause = squash(body(acc, "private static void closeClusterForServiceVisit() {"));
        String[][] steps = {
                {"ClusterViewMirrorService.forceDetachIfActive(\"acc-off\")",
                        "ClusterViewMirrorService.forceDetachIfActive(SERVICE_VISIT)"},
                {"ClusterMirrorController.forceCloseIfActive(\"acc-off\")",
                        "ClusterMirrorController.forceCloseIfActive(SERVICE_VISIT)"},
                {"ClusterLayouts.stopForAccOff()", "ClusterLayouts.stop()"},
                {"ClusterMapProjector.stop()", "ClusterMapProjector.stop()"},
                {"CustomLayoutsController.onAccEdge(false)", "AccMonitor::awaitCustomLayoutsRelease"},
                {"ClusterCast.stopForAccOff()", "ClusterCast.stop()"},
                {"ClusterProjectionController.forceCloseIfActive(\"acc-off\")",
                        "ClusterProjectionController.forceCloseIfActive(SERVICE_VISIT)"},
        };
        int accOffAt = -1;
        int pauseAt = -1;
        for (String[] step : steps) {
            int nextAccOff = accOff.indexOf(step[0], accOffAt + 1);
            int nextPause = pause.indexOf(step[1], pauseAt + 1);
            assertTrue("ACC-off: " + step[0], nextAccOff > accOffAt);
            assertTrue("the visit's pause, in the same place: " + step[1], nextPause > pauseAt);
            accOffAt = nextAccOff;
            pauseAt = nextPause;
        }
        assertTrue("then the guidance strip and the HUD clear",
                pause.indexOf("ClusterGuidanceDaemon::settingsChanged") > pauseAt);
        assertTrue("a DiLink 5 cast still being prepared stops too", pause.contains(
                "if(com.overdrive.app.launcher.ClusterCast.isActive()||com.overdrive.app.launcher.ClusterCast"
                        + ".getCastPackage()!=null)"));
        assertFalse("no ACC-off-only stop", pause.contains("stopForAccOff"));
        assertFalse("Custom Layouts is never told that ACC is off", pause.contains("onAccEdge("));
        assertFalse("never the terminal shutdown", pause.contains("shutdown"));
        assertFalse("the ACC-off edge itself is unchanged", accOff.contains("ServiceVisit"));

        String step = body(acc, "private static void serviceVisitStep(String step, Runnable work) {");
        int live = step.indexOf("if (!com.overdrive.app.config.ServiceVisit.isHidden()) return;");
        assertTrue("each step runs only while the visit lasts", live >= 0 && live < step.indexOf("work.run();"));
        assertTrue("and never throws", step.contains("catch (Throwable"));
        String await = squash(body(acc, "private static void awaitCustomLayoutsRelease() {"));
        assertTrue("Custom Layouts' own release comes first, as at ACC-off, bounded and only while the visit lasts",
                await.contains("while(com.overdrive.app.customlayouts.daemon.CustomLayoutsController.ownsCluster()"
                        + "&&com.overdrive.app.config.ServiceVisit.isHidden()&&android.os.SystemClock.elapsedRealtime()"
                        + "<deadline)"));
    }

    @Test
    public void di5CastGated() throws Exception {
        String di5 = read(DI5);
        String start = body(di5, "private fun startTarget(target: LaunchTarget, preempt: Boolean = true): StartTicket? {");
        int gate = start.indexOf("if (ServiceVisit.isHidden()) {");
        assertTrue("every DiLink 5 start asks about a hidden visit first", gate >= 0);
        for (String effect : new String[] {"LayoutModeGate.enterStandard()", "onOtherOwnerStarted(",
                "startTargetAdmitted(target)"}) {
            assertTrue(effect + " comes after the visit gate", start.indexOf(effect) > gate);
        }
        String refused = start.substring(gate, start.indexOf("return null", gate));
        assertTrue("and tells the owner's phone why", refused.contains("lastFailureReason = servicePausedReason()"));
        assertTrue("an automatic start is refused before Custom Layouts' claim is even asked",
                body(di5, "private fun startTargetAdmitted(target: LaunchTarget): StartTicket? {")
                        .contains("if (!selectionStillAllows(target)) return null"));
        assertTrue(di5.contains("private fun servicePausedReason(): String = " + PAUSED));

        // The app cast, the map, Custom Layouts and a guardian's migration all start there, and only there.
        for (String entry : new String[] {"fun start(pkg: String?, explicitSelection: Boolean = true): Boolean {",
                "fun startAndAwait(pkg: String?, timeoutMs: Long): Boolean {",
                "fun startMap(explicitSelection: Boolean): Boolean {", "fun startCustomLayouts(owner: Long): Long {"}) {
            assertTrue(entry + " starts through the gate", body(di5, entry).contains("startTarget("));
        }
        String di5Code = withoutComments(di5);
        assertEquals("a session is admitted only behind the gate", 2, count(di5Code, "startTargetAdmitted("));
        assertEquals("and runs only from that admission", 2, count(di5Code, "startSession("));

        // A start admitted just before the visit began ends before the cluster changes: with the pause, which stops
        // a session it finds, neither order leaves one running.
        String session = body(di5, "private fun startSession(expectedGeneration: Long, target: LaunchTarget) {");
        int current = session.indexOf("if (!isCurrent(expectedGeneration, pkg)) return");
        int late = session.indexOf("if (ServiceVisit.isHidden()) {");
        assertTrue("an admitted start asks again before the cluster changes",
                current >= 0 && late > current && late < session.indexOf("enableAndAwaitProjectionDisplay("));
        String ended = session.substring(late, session.indexOf("return", late));
        assertTrue("and fails with the Service Mode reason",
                ended.contains("failCurrent(expectedGeneration, pkg, servicePausedReason())"));

        // The pause's stops on DiLink 5: the cast app goes back to the head unit in the background, the map ends.
        String cast = read(CAST);
        assertTrue(cast.contains("public static boolean stop() { return stop(CLEAR_AFFINITY, 0L); }"));
        assertTrue(body(cast, "private static boolean stop(int rehomeMode, long expectedGeneration) {")
                .contains("return DiLink5ClusterCast.stop(rehomeMode == FOREGROUND);"));
        assertTrue(body(read(SRC + "navmap/ClusterMapProjector.java"), "public static synchronized boolean stop() {")
                .contains("return com.overdrive.app.launcher.DiLink5ClusterCast.stopMap();"));
    }

    @Test
    public void guidanceGated() throws Exception {
        String guidance = read(GUIDANCE);
        String submit = body(guidance, "public static boolean submit(ClusterGuidanceFrame frame, long sequence) {");
        int gate = submit.indexOf("if (ServiceVisit.isHidden() || ServiceModeFeatureGate.isPaused(\"navigation\")) return false;");
        assertTrue("a guidance frame asks about a hidden visit first", gate >= 0);
        for (String effect : new String[] {"enabledForPlatform()", "queueDi5RestoreLocked();", "SESSION.submit(",
                "pending = frame;", "scheduleLocked();"}) {
            assertTrue(effect + " comes after the visit gate", submit.indexOf(effect) > gate);
        }
        int locked = submit.indexOf("synchronized (LOCK) {");
        int again = submit.indexOf("if (ServiceVisit.isHidden() || ServiceModeFeatureGate.isPaused(\"navigation\")) return false;", locked);
        assertTrue("and again under the lock the pause's clear takes, so a frame racing the visit's start is dropped",
                locked > gate && again > locked && again < submit.indexOf("SESSION.submit("));

        // What shows when the visit starts goes: the DiLink 3 strip and HUD lane clear, the DiLink 5 settings return.
        String cleared = body(guidance, "public static void settingsChanged() {");
        assertTrue(cleared.contains("queueDi5RestoreLocked();") && cleared.contains("clearLocked();"));
        assertTrue(squash(body(read(ACC), "private static void closeClusterForServiceVisit() {"))
                .contains("ClusterGuidanceDaemon::settingsChanged"));

        ServiceVisit.apply(true, new JSONObject());
        assertFalse("nothing reaches the cluster strip or the HUD", ClusterGuidanceDaemon.submit(frame(), 1L));
        ServiceVisit.apply(false, null);
        ServiceModeFeatureGate.apply(new JSONArray().put("navigation"));
        try {
            assertFalse("nor with navigation paused", ClusterGuidanceDaemon.submit(frame(), 2L));
        } finally {
            ServiceModeFeatureGate.apply(null);
        }
    }

    @Test
    public void resumeOnlyWhenAccOn() throws Exception {
        assertTrue("over, with ACC known and on: the ACC-on auto-starts run",
                AccMonitorForTest.resumesClusterAfterServiceVisit(false, true, true));
        assertFalse("ACC off: the next ACC-on edge runs them",
                AccMonitorForTest.resumesClusterAfterServiceVisit(false, true, false));
        assertFalse("ACC not known yet: the first ACC report's edge runs them",
                AccMonitorForTest.resumesClusterAfterServiceVisit(false, false, true));
        assertFalse(AccMonitorForTest.resumesClusterAfterServiceVisit(false, false, false));
        assertFalse("a new visit began meanwhile", AccMonitorForTest.resumesClusterAfterServiceVisit(true, true, true));

        String acc = read(ACC);
        String resume = body(acc, "private static void resumeClusterAfterServiceVisit() {");
        int decides = resume.indexOf("resumesClusterAfterServiceVisit(");
        int starts = resume.indexOf("autoStartClusterProjectionUnlessActive(\"service-visit-end\");");
        assertTrue("it decides with the visit and ACC as they are now", squash(resume).contains(
                "resumesClusterAfterServiceVisit(com.overdrive.app.config.ServiceVisit.isHidden(),"
                        + "isAccStateAuthoritative(),isAccOn())"));
        assertTrue("before it starts anything", decides >= 0 && starts > decides
                && resume.substring(decides, starts).contains("return;"));
        assertFalse("Custom Layouts resumes through its own participant, not from here",
                resume.contains("CustomLayoutsController"));

        // The same auto-start logic as after a cluster recovery: the map or the chosen cast, unless one holds it.
        assertTrue(body(acc, "public static void retryClusterAutoProjectionAfterRecovery() {")
                .contains("autoStartClusterProjectionUnlessActive(\"projection-recovery\");"));
        String unless = body(acc, "private static void autoStartClusterProjectionUnlessActive(String reason) {");
        int map = unless.indexOf("ClusterMapProjector.isActive()");
        int cast = unless.indexOf("ClusterCast.isActive()", map);
        int held = unless.indexOf("return;", cast);
        assertTrue(map >= 0 && cast > map && held > cast
                && unless.indexOf("maybeAutoStartClusterProjection(reason);") > held);

        // While the visit lasts, neither an ACC-on edge nor a recovery starts one.
        String auto = body(acc, "private static void maybeAutoStartClusterProjection(String reason) {");
        int skip = auto.indexOf("if (com.overdrive.app.config.ServiceVisit.isHidden()) {");
        assertTrue("the ACC-on auto-starts stay off during a hidden visit",
                skip >= 0 && skip < auto.indexOf("UnifiedConfigManager")
                        && auto.substring(skip, auto.indexOf('}', skip)).contains("return;"));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────

    private static ClusterGuidanceFrame frame() {
        return new ClusterGuidanceFrame("roadsense", 9, 250, "High Street", 1_200, 90, 0);
    }

    /** {@code text} without whitespace, so a check doesn't depend on line breaks. */
    private static String squash(String text) {
        return text.replaceAll("\\s+", "");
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
