package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class Byd100fCameraRecoveryTest {

    private static final long SPACING = Byd100fCameraRecovery.ZERO_FRAME_REOPEN_SPACING_MS;
    private static final int FREE = Byd100fCameraRecovery.FREE_ZERO_FRAME_REOPENS;

    @Test
    public void reopensOfAStreamingCameraAreNeverDelayed() {
        Byd100fCameraRecovery.ReopenBudget b = new Byd100fCameraRecovery.ReopenBudget();
        for (int i = 0; i < 20; i++) {
            assertEquals(0L, b.delayBeforeReopen(false, 1_000L + i));
        }
        assertEquals(0, b.zeroFrameReopens());
    }

    @Test
    public void firstZeroFrameReopensRunBackToBackSoTheRebuildEscalationIsUnchanged() {
        Byd100fCameraRecovery.ReopenBudget b = new Byd100fCameraRecovery.ReopenBudget();
        for (int i = 0; i < FREE; i++) {
            assertEquals(0L, b.delayBeforeReopen(true, 7_000L * i));
        }
        assertEquals(FREE, b.zeroFrameReopens());
    }

    @Test
    public void laterZeroFrameReopensAreSpacedButNeverStopped() {
        Byd100fCameraRecovery.ReopenBudget b = new Byd100fCameraRecovery.ReopenBudget();
        long t = 0L;
        for (int i = 0; i < FREE; i++) {
            assertEquals(0L, b.delayBeforeReopen(true, t));
            t += 7_000L;
        }
        long last = t - 7_000L;
        long wait = b.delayBeforeReopen(true, t);
        assertEquals(last + SPACING - t, wait);
        // A denied attempt is not counted and does not move the clock.
        assertEquals(FREE, b.zeroFrameReopens());
        assertTrue(b.delayBeforeReopen(true, last + SPACING - 1) > 0L);
        assertEquals(0L, b.delayBeforeReopen(true, last + SPACING));
        assertTrue(b.delayBeforeReopen(true, last + SPACING + 1) > 0L);
        assertEquals(0L, b.delayBeforeReopen(true, last + 2 * SPACING));
    }

    @Test
    public void aRealFrameRestoresImmediateReopens() {
        Byd100fCameraRecovery.ReopenBudget b = new Byd100fCameraRecovery.ReopenBudget();
        for (int i = 0; i <= FREE; i++) b.delayBeforeReopen(true, 0L);
        assertTrue(b.delayBeforeReopen(true, 1L) > 0L);
        b.onGenuineFrame();
        assertEquals(0, b.zeroFrameReopens());
        assertEquals(0L, b.delayBeforeReopen(true, 2L));
    }

    @Test
    public void aReopenAfterStreamingResetsTheSpacing() {
        Byd100fCameraRecovery.ReopenBudget b = new Byd100fCameraRecovery.ReopenBudget();
        for (int i = 0; i <= FREE; i++) b.delayBeforeReopen(true, 0L);
        assertEquals(0L, b.delayBeforeReopen(false, 5L));
        assertEquals(0, b.zeroFrameReopens());
        assertEquals(0L, b.delayBeforeReopen(true, 6L));
    }

    @Test
    public void sleepIsWallTimeThatUptimeDidNotSee() {
        // 26 Nov log: a 95-minute sleep read as "GL thread blocked for 5696113ms".
        assertTrue(Byd100fCameraRecovery.crossedSleep(5_696_113L, 1_000L));
        assertTrue(Byd100fCameraRecovery.crossedSleep(7_001L, 1_000L));
        // A normal tick, and a genuinely blocked tick, advance both clocks together.
        assertFalse(Byd100fCameraRecovery.crossedSleep(1_000L, 1_000L));
        assertFalse(Byd100fCameraRecovery.crossedSleep(40_000L, 40_000L));
        assertFalse(Byd100fCameraRecovery.crossedSleep(6_000L, 1_000L));
        // A backwards wall-clock step is never treated as sleep.
        assertFalse(Byd100fCameraRecovery.crossedSleep(-60_000L, 1_000L));
    }

    @Test
    public void scopeIsTheReverseGateScopeWhichNowCoversSurfaceTextureMode() throws Exception {
        String rec = read("app/src/main/java/com/overdrive/app/camera/Byd100fCameraRecovery.java");
        assertTrue(rec.contains("return ReverseViewCameraGate.appliesHere();"));
        String gate = read("app/src/main/java/com/overdrive/app/camera/ReverseViewCameraGate.java");
        int body = gate.indexOf("public static boolean appliesHere()");
        String applies = gate.substring(body, gate.indexOf("}\n", gate.indexOf("catch", body)));
        assertTrue(applies.contains("DiLink100Platform.isAvmPathActive()"));
        assertTrue(applies.contains("AvmSurfaceTexturePlatform.usesByd100fTileOrder()"));
    }

    @Test
    public void everyNewBehaviourIsGatedOnByd100f() throws Exception {
        String gpu = read("app/src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java");
        assertTrue(gpu.contains(
            "private final boolean byd100fRecovery = Byd100fCameraRecovery.appliesHere();"));
        // HAL event 8: BYD100F checks frames; everyone else keeps the immediate restart.
        int check = gpu.indexOf("if (byd100fRecovery) {\n                        logger.error(\"CAMERA ERROR");
        int legacy = gpu.indexOf("postLegacyErrorRestart(errorOpenSeq);");
        assertTrue(check > 0 && legacy > check);
        assertTrue(gpu.indexOf("postByd100fErrorCheck(errorOpenSeq);", check) < legacy);
        // Stall restart spacing, frame-path reset, dead-slot holds, watchdog sleep.
        assertTrue(gpu.contains(
            "if (byd100fRecovery && deferZeroFrameReopen(\"stall restart\") > 0L) return;"));
        assertTrue(gpu.contains(
            "if (byd100fRecovery) Byd100fCameraRecovery.PROCESS_BUDGET.onGenuineFrame();"));
        assertTrue(gpu.contains(
            "if (byd100fRecovery && holdReopenForReverseView(\"dead-slot camera switch\")) {"));
        assertTrue(gpu.contains(
            "if (byd100fRecovery && holdReopenForReverseView(\"dead-slot camera retry\")) {"));
        assertTrue(gpu.contains("boolean crossedSleep = byd100fRecovery\n"));
        // The new hold is inert off BYD100F.
        assertTrue(gpu.contains("new ReverseViewCameraGate.Hold(byd100fRecovery);"));
    }

    @Test
    public void errorCheckKeepsAStreamingCameraAndHoldsBeforeSpacing() throws Exception {
        String gpu = read("app/src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java");
        int start = gpu.indexOf("private void runByd100fErrorCheck(");
        String body = gpu.substring(start, gpu.indexOf("\n    }\n", start));
        int stale = body.indexOf("cameraOpenSeq != openSeq) return;");
        int frames = body.indexOf("if (frameCounter != framesAtError) {");
        int hold = body.indexOf("holdReopenForReverseView(");
        int spacing = body.indexOf("deferZeroFrameReopen(");
        int restart = body.indexOf("restartCameraAfterError();");
        assertTrue(stale > 0 && frames > stale && hold > frames && spacing > hold
            && restart > spacing);
        // A deferred check re-schedules itself; only a proven-dead camera stands down (#1911),
        // and that is decided before the R hold so a dead camera is never held open through R.
        assertTrue(body.contains(
            "handler.postDelayed(() -> runByd100fErrorCheck(openSeq, framesAtError), delay);"));
        int standDown = body.indexOf("if (standDownIfProvenDead(\"camera restart after HAL error\")) return;");
        assertTrue(standDown > frames && standDown < hold);
    }

    // ---- #1911 stand-down ----

    private static final int P = com.overdrive.app.monitor.GearMonitor.GEAR_P;
    private static final int R = com.overdrive.app.monitor.GearMonitor.GEAR_R;
    private static final int D = com.overdrive.app.monitor.GearMonitor.GEAR_D;
    private static final int UNKNOWN = Integer.MIN_VALUE;

    @Test
    public void provenDeadNeedsTheFreeReopensSpentAndAFramelessOpen() {
        Byd100fCameraRecovery.ReopenBudget b = new Byd100fCameraRecovery.ReopenBudget();
        for (int i = 0; i < FREE; i++) {
            assertFalse(b.provenDead(true));
            b.delayBeforeReopen(true, i);
        }
        assertTrue(b.provenDead(true));
        // An open that streamed is never dead, and a real frame clears the evidence.
        assertFalse(b.provenDead(false));
        b.onGenuineFrame();
        assertFalse(b.provenDead(true));
    }

    @Test
    public void standDownStartsOnceAndHoldsWithoutATrigger() {
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        assertFalse(s.active());
        assertNull(s.poll(P, 0L, 0L, 0L));
        assertTrue(s.enter(P, 100L, 50L, 1_000L));
        assertFalse(s.enter(P, 100L, 50L, 2_000L));
        assertTrue(s.active());
        for (long t = 2_000L; t < 600_000L; t += 1_000L) {
            assertNull(s.poll(P, 100L, 50L, t));
        }
        assertTrue(s.active());
    }

    @Test
    public void accOnEdgeEndsTheStandDown() {
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        s.enter(P, 100L, 0L, 1_000L);
        String reason = s.poll(P, 31_000L, 0L, 31_000L);
        assertEquals("ACC ON after 30s", reason);
        assertFalse(s.active());
        assertNull(s.poll(P, 40_000L, 0L, 40_000L));
    }

    @Test
    public void unlockEdgeEndsTheStandDown() {
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        s.enter(UNKNOWN, 0L, 500L, 1_000L);
        assertNull(s.poll(UNKNOWN, 0L, 500L, 2_000L));
        assertTrue(s.poll(UNKNOWN, 0L, 9_000L, 9_000L).startsWith("unlock"));
    }

    @Test
    public void parkedUnlockWithoutTheOptInIsConsumedAndAccOnStillEndsTheStandDown() {
        // #1911: while parked on BYD100F without the opt-in an unlock must not reopen.
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        s.enter(UNKNOWN, 0L, 500L, 1_000L);
        assertNull(s.poll(UNKNOWN, 0L, 9_000L, false, 9_000L));
        assertTrue(s.active());
        // The parked unlock is not remembered for later either.
        assertNull(s.poll(UNKNOWN, 0L, 9_000L, true, 10_000L));
        assertTrue(s.active());
        assertEquals("ACC ON after 19s", s.poll(UNKNOWN, 20_000L, 9_000L, false, 20_000L));
        assertFalse(s.active());
    }

    @Test
    public void unlockAfterTheParkedOneStillEndsTheStandDownOnceAllowed() {
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        s.enter(UNKNOWN, 0L, 0L, 0L);
        assertNull(s.poll(UNKNOWN, 0L, 1_000L, false, 1_000L));
        assertTrue(s.poll(UNKNOWN, 0L, 5_000L, true, 5_000L).startsWith("unlock"));
    }

    @Test
    public void gearChangeEndsTheStandDownButAFirstKnownGearDoesNot() {
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        s.enter(UNKNOWN, 0L, 0L, 0L);
        assertNull(s.poll(P, 0L, 0L, 1_000L));
        assertNull(s.poll(UNKNOWN, 0L, 0L, 2_000L));
        assertEquals("gear P->D after 3s", s.poll(D, 0L, 0L, 3_000L));
    }

    @Test
    public void reverseKeepsTheCameraClosedUntilRIsLeft() {
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        s.enter(P, 0L, 0L, 0L);
        assertNull(s.poll(R, 0L, 0L, 1_000L));
        assertNull(s.poll(R, 5_000L, 0L, 5_000L));
        assertTrue(s.active());
        String reason = s.poll(P, 5_000L, 0L, 20_000L);
        assertTrue(reason, reason.startsWith("gear P->R"));
        assertFalse(s.active());
    }

    @Test
    public void aStaleGearNeverBlocksAResume() {
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        s.enter(R, 0L, 0L, 0L);
        assertEquals("ACC ON after 1s", s.poll(UNKNOWN, 1_000L, 0L, 1_000L));
    }

    @Test
    public void aDeathAfterTheResumeStandsDownAgainWithFreshBaselines() {
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        s.enter(P, 100L, 0L, 0L);
        s.poll(P, 200L, 0L, 1_000L);
        assertTrue(s.enter(P, 200L, 0L, 10_000L));
        assertNull(s.poll(P, 200L, 0L, 11_000L));
        assertTrue(s.poll(P, 300L, 0L, 12_000L).startsWith("ACC ON"));
    }

    @Test
    public void standDownIsWiredIntoEveryReopenAndLaunchPathOnBYD100FOnly() throws Exception {
        String gpu = read("app/src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java");
        // Stall restart: stand-down decided before the existing spacing.
        int stallStandDown = gpu.indexOf(
            "if (byd100fRecovery && standDownIfProvenDead(\"stall restart\")) return;");
        int stallSpacing = gpu.indexOf(
            "if (byd100fRecovery && deferZeroFrameReopen(\"stall restart\") > 0L) return;");
        assertTrue(stallStandDown > 0 && stallSpacing > stallStandDown);
        // No restart (so no rebuild escalation) while stood down.
        int restart = gpu.indexOf("private void restartCameraAfterError() {");
        int restartGate = gpu.indexOf(
            "if (byd100fRecovery && Byd100fCameraRecovery.isStoodDown()) {", restart);
        assertTrue(restartGate > restart && restartGate < gpu.indexOf("if (!claimRestart()) {", restart));
        assertTrue(restartGate < gpu.indexOf("yieldListener.onHalRecoveryNeeded();", restart));
        // No cold open, and the gate sits before the AVC warmup.
        int start = gpu.indexOf("private void startCamera() throws Exception {");
        int openGate = gpu.indexOf(
            "if (byd100fRecovery && Byd100fCameraRecovery.isStoodDown()) {", start);
        assertTrue(openGate > start
            && openGate < gpu.indexOf("AvcHalWarmup.warmupBeforeColdOpen(", start));
        // No reacquire either, so a refused reacquire never counts towards a daemon restart.
        assertTrue(gpu.contains("|| (byd100fRecovery && Byd100fCameraRecovery.isStoodDown());"));
        // Watchdog: the stand-down tick is BYD100F-only and fences dead-slot, retry and stall.
        assertTrue(gpu.contains("final boolean byd100fStoodDown = byd100fRecovery\n"
            + "                            && byd100fStandDownTick(nowElapsed);"));
        assertEquals(3, count(gpu, "&& !byd100fStoodDown"));
        // The resume does not feed the rebuild escalation.
        int resume = gpu.indexOf("private void postStandDownResume(");
        String body = gpu.substring(resume, gpu.indexOf("\n    }\n", resume));
        assertTrue(body.indexOf("consecutiveZeroFrameRestarts = 0;")
            < body.indexOf("restartCameraAfterError();"));
        // Recording's wedge recovery waits for the trigger too (BYD100F-only method).
        int hold = gpu.indexOf("public boolean isCarViewHoldActive() {");
        assertTrue(gpu.indexOf("if (!byd100fRecovery) return false;", hold)
            < gpu.indexOf("if (Byd100fCameraRecovery.isStoodDown()) return true;", hold));
        // standDownIfProvenDead is only reached from BYD100F-gated paths.
        assertEquals(1, count(gpu, "if (byd100fRecovery && standDownIfProvenDead("));
        int check = gpu.indexOf("private void runByd100fErrorCheck(");
        assertTrue(gpu.indexOf("if (standDownIfProvenDead(") > check);

        String avc = read("app/src/main/java/com/overdrive/app/camera/AvcHalWarmup.java");
        assertEquals(3, count(avc, "Byd100fCameraRecovery.isStoodDown()"));
        int alive = avc.indexOf("public static boolean ensureAvcAlive() {");
        assertTrue(avc.indexOf("if (Byd100fCameraRecovery.isStoodDown()) return false;", alive)
            < avc.indexOf("synchronized (AVC_PROCESS_LANE)", alive));
        int warm = avc.indexOf("java.util.function.BooleanSupplier stillRequired, boolean driveStart) {\n        if (isDiLink5Selected())");
        assertTrue(warm > 0 && avc.indexOf("if (Byd100fCameraRecovery.isStoodDown()) {", warm)
            < avc.indexOf("synchronized (WARMUP_LANE)", warm));
    }

    @Test
    public void onlyEvents3And5WhileParkedOnByd100fAreAPowerDown() {
        // #1911: 20:00:08 events 3 and 5, 5.5 min after switch-off.
        assertTrue(Byd100fCameraRecovery.isParkedPowerDownEvent(true, Boolean.TRUE, 3));
        assertTrue(Byd100fCameraRecovery.isParkedPowerDownEvent(true, Boolean.TRUE, 5));
        // ACC ON (they flood there too while the cameras are dark) or not known: unchanged.
        assertFalse(Byd100fCameraRecovery.isParkedPowerDownEvent(true, Boolean.FALSE, 3));
        assertFalse(Byd100fCameraRecovery.isParkedPowerDownEvent(true, null, 5));
        // Other head units never.
        assertFalse(Byd100fCameraRecovery.isParkedPowerDownEvent(false, Boolean.TRUE, 3));
        // Other events are not a power-down: 8 (daemon died), 1003, 1008/1009 (car view).
        for (int e : new int[] {0, 1, 2, 4, 6, 8, 1002, 1003, 1008, 1009, -10086}) {
            assertFalse(String.valueOf(e),
                Byd100fCameraRecovery.isParkedPowerDownEvent(true, Boolean.TRUE, e));
        }
    }

    @Test
    public void powerDownIgnoresUnlocksEvenWhenAllowedAndEndsOnAccOn() {
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        assertTrue(s.enterPowerDown(P, 100L, 50L, 1_000L));
        assertFalse(s.enterPowerDown(P, 100L, 50L, 2_000L));
        assertTrue(s.active());
        assertTrue(s.powerDown());
        // Unlock with the opt-in on (unlockReopens=true) and without: both consumed.
        assertNull(s.poll(P, 100L, 9_000L, true, 9_000L));
        assertNull(s.poll(P, 100L, 12_000L, false, 12_000L));
        assertTrue(s.active());
        assertEquals("ACC ON after 19s", s.poll(P, 20_000L, 12_000L, true, 20_000L));
        assertFalse(s.active());
        assertFalse(s.powerDown());
        // After ACC ON a fresh stand-down is the ordinary one again: an unlock ends it.
        assertTrue(s.enter(UNKNOWN, 20_000L, 12_000L, 30_000L));
        assertTrue(s.poll(UNKNOWN, 20_000L, 40_000L, true, 40_000L).startsWith("unlock"));
    }

    @Test
    public void aProvenDeadStandDownTurnsIntoAPowerDownKeepingItsClock() {
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        assertTrue(s.enter(P, 100L, 0L, 1_000L));
        assertTrue(s.enterPowerDown(P, 100L, 0L, 5_000L));
        assertNull(s.poll(P, 100L, 8_000L, true, 8_000L));
        assertEquals("ACC ON after 9s", s.poll(P, 10_000L, 8_000L, true, 10_000L));
    }

    @Test
    public void restoredPowerDownWithAZeroBaselineEndsOnAnyAccOnReport() {
        // A restarted daemon has no ACC ON edge yet (0); its first ON report ends the hold.
        Byd100fCameraRecovery.StandDown s = new Byd100fCameraRecovery.StandDown();
        assertTrue(s.enterPowerDown(UNKNOWN, 0L, 0L, 0L));
        for (long t = 1_000L; t < 3_600_000L; t += 60_000L) {
            assertNull(s.poll(UNKNOWN, 0L, t, true, t));
        }
        assertTrue(s.poll(UNKNOWN, 3_700_000L, 0L, true, 3_700_000L).startsWith("ACC ON"));
    }

    @Test
    public void powerDownWiringIsByd100fParkedOnlyAndClosesWithoutAReopen() throws Exception {
        String coord = read("app/src/main/java/com/overdrive/app/camera/BydCameraCoordinator.java");
        assertTrue(coord.contains("if (Byd100fCameraRecovery.isNoVideoEvent(eventType)"
            + " && yieldCallback != null) {"));
        String gpu = read("app/src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java");
        int note = gpu.indexOf("private void noteByd100fNoVideoEvent(int eventType) {");
        assertTrue(note > 0);
        String noteBody = gpu.substring(note, gpu.indexOf("\n    }\n", note));
        assertTrue(noteBody.contains("isParkedPowerDownEvent(byd100fRecovery,"));
        assertTrue(noteBody.contains("CameraDaemon.admittedAccOffHint()"));
        int run = gpu.indexOf("private void runByd100fPowerDownCheck(");
        String runBody = gpu.substring(run, gpu.indexOf("\n    }\n", run));
        assertTrue(runBody.contains("if (frameCounter != framesAtEvent) {"));
        assertTrue(runBody.indexOf("Byd100fCameraRecovery.enterPowerDown(")
            < runBody.indexOf("closeCameraForStandDown();"));
        assertFalse(runBody.contains("restartCameraAfterError"));
        assertFalse(runBody.contains("AvcHalWarmup.warmup"));
        // The restart restore runs before the stand-down gate of the cold open.
        int start = gpu.indexOf("private void startCamera() throws Exception {");
        int restore = gpu.indexOf("Byd100fCameraRecovery.restorePowerDownAfterRestart(", start);
        int gate = gpu.indexOf("if (byd100fRecovery && Byd100fCameraRecovery.isStoodDown()) {",
            start);
        int warm = gpu.indexOf("AvcHalWarmup.warmupBeforeColdOpen(", start);
        assertTrue(restore > start && restore < gate && gate < warm);
    }

    @Test
    public void standDownIsOffByDefault() {
        assertFalse(Byd100fCameraRecovery.isStoodDown());
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String read(String path) throws Exception {
        java.nio.file.Path p = java.nio.file.Paths.get(path);
        if (!java.nio.file.Files.exists(p)) p = java.nio.file.Paths.get("..").resolve(path);
        return new String(java.nio.file.Files.readAllBytes(p), "UTF-8");
    }
}
