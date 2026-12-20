package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** When a snapshot samples, waits, wakes the cameras, uses an event clip or refuses. */
public class CameraToolsPolicyTest {

    @Test
    public void runningCamerasWithAPictureAreSampledWithoutWaking() {
        CameraPolicy.Facts f = live();
        assertEquals(CameraPolicy.Action.SAMPLE, CameraPolicy.decide(f, true));
        assertEquals(CameraPolicy.Action.SAMPLE, CameraPolicy.decide(f, false));
        // Reversing only matters for opening the cameras; sampling running ones is safe.
        f.reversing = true;
        assertEquals(CameraPolicy.Action.SAMPLE, CameraPolicy.decide(f, true));
    }

    @Test
    public void camerasOffAreWokenUnlessTheCarIsReversing() {
        CameraPolicy.Facts f = off();
        assertEquals(CameraPolicy.Action.WAKE, CameraPolicy.decide(f, true));
        f.reversing = true;
        assertEquals(CameraPolicy.Action.BUSY_CAR_VIEW, CameraPolicy.decide(f, true));
    }

    @Test
    public void aStartUnderWayIsWaitedForWithoutAnotherWake() {
        CameraPolicy.Facts f = off();
        f.starting = true;
        assertEquals(CameraPolicy.Action.WAIT, CameraPolicy.decide(f, false));
        CameraPolicy.Facts warming = live();
        warming.ready = false;
        warming.notReadyMs = 2_000L;
        assertEquals(CameraPolicy.Action.WAIT, CameraPolicy.decide(warming, false));
    }

    @Test
    public void camerasRunningLongWithoutAPictureAreReportedNotRetried() {
        CameraPolicy.Facts f = live();
        f.ready = false;
        f.notReadyMs = CameraPolicy.STUCK_MS;
        assertEquals(CameraPolicy.Action.NO_PICTURE, CameraPolicy.decide(f, true));
        f.notReadyMs = CameraPolicy.STUCK_MS - 1;
        assertEquals(CameraPolicy.Action.WAIT, CameraPolicy.decide(f, true));
    }

    // ── DiLink 5: the agent never wakes or reopens; a still only while a consumer holds the open source ─────────

    @Test
    public void diLink5StillsOnlyWhileAConsumerHoldsTheOpenSource() {
        assertEquals(CameraPolicy.Action.SAMPLE, CameraPolicy.decide(diLink5Held(), true));
        assertEquals(CameraPolicy.Action.SAMPLE, CameraPolicy.decide(diLink5Held(), false));

        CameraPolicy.Facts warming = diLink5Held();
        warming.ready = false;
        assertEquals("a consumer's cameras warming up", CameraPolicy.Action.WAIT, CameraPolicy.decide(warming, true));
        warming.notReadyMs = CameraPolicy.STUCK_MS;
        assertEquals(CameraPolicy.Action.NO_PICTURE, CameraPolicy.decide(warming, true));
    }

    @Test
    public void diLink5RefusesWithoutAConsumerAndNeverWakes() {
        // A live consumer that the last reconcile hasn't recorded yet (just after ACC on): wait, don't refuse.
        CameraPolicy.Facts justOn = diLink5Held();
        justOn.consumerHeld = false;
        assertEquals("the last reconcile found no consumer, but one is live", CameraPolicy.Action.WAIT,
                CameraPolicy.decide(justOn, true));
        assertFalse(CameraPolicy.liveReady(justOn));

        CameraPolicy.Facts stale = diLink5Held();
        stale.liveConsumer = false;
        assertEquals("a stale verdict with no live consumer", CameraPolicy.Action.DILINK5_ASLEEP,
                CameraPolicy.decide(stale, true));

        CameraPolicy.Facts released = diLink5Held();
        released.sourceReleased = true;
        assertEquals("a released source with a live consumer is waited for, never reopened",
                CameraPolicy.Action.WAIT, CameraPolicy.decide(released, true));
        assertFalse(CameraPolicy.liveReady(released));
        released.liveConsumer = false;
        assertEquals(CameraPolicy.Action.DILINK5_ASLEEP, CameraPolicy.decide(released, true));

        CameraPolicy.Facts stopped = diLink5Held();
        stopped.running = false;
        stopped.ready = false;
        assertEquals("never a cold start: a live consumer brings it up", CameraPolicy.Action.WAIT,
                CameraPolicy.decide(stopped, false));
        stopped.starting = true;
        assertEquals(CameraPolicy.Action.WAIT, CameraPolicy.decide(stopped, false));
        stopped.liveConsumer = false;
        assertEquals("someone else's start without a consumer", CameraPolicy.Action.DILINK5_ASLEEP,
                CameraPolicy.decide(stopped, false));
        stopped.starting = false;
        assertEquals(CameraPolicy.Action.DILINK5_ASLEEP, CameraPolicy.decide(stopped, false));
    }

    @Test
    public void diLink5WaitsForAHolderOnlyForAWhile() {
        // ACC on, but the pipeline is stopped and nothing restarts it: the verdict never flips.
        CameraPolicy.Facts f = diLink5Held();
        f.running = false;
        f.ready = false;
        f.consumerHeld = false;
        f.noHolderMs = CameraPolicy.STUCK_MS - 1;
        assertEquals(CameraPolicy.Action.WAIT, CameraPolicy.decide(f, true));
        assertTrue(CameraPolicy.diLink5WaitForHolder(f));
        assertFalse(CameraPolicy.diLink5Asleep(f));
        f.noHolderMs = CameraPolicy.STUCK_MS;
        assertEquals("not 'warming, retry' forever", CameraPolicy.Action.DILINK5_ASLEEP, CameraPolicy.decide(f, true));
        assertFalse(CameraPolicy.diLink5WaitForHolder(f));
        assertTrue(CameraPolicy.diLink5Asleep(f));
        // Running with a live consumer: a slow reopen on a car that's on is no picture (yet), not asleep.
        CameraPolicy.Facts reopening = diLink5Held();
        reopening.sourceReleased = true;
        reopening.noHolderMs = CameraPolicy.STUCK_MS;
        assertEquals(CameraPolicy.Action.NO_PICTURE, CameraPolicy.decide(reopening, true));
        assertEquals(CameraPolicy.Action.NO_PICTURE, CameraPolicy.diLink5WithoutHolder(reopening));
        assertFalse(CameraPolicy.diLink5Asleep(reopening));
        reopening.noHolderMs = CameraPolicy.STUCK_MS - 1;
        assertEquals(CameraPolicy.Action.WAIT, CameraPolicy.diLink5WithoutHolder(reopening));
        // Once a consumer holds the source, the span doesn't matter.
        CameraPolicy.Facts held = diLink5Held();
        held.noHolderMs = CameraPolicy.STUCK_MS * 10;
        assertEquals(CameraPolicy.Action.SAMPLE, CameraPolicy.decide(held, true));
        assertFalse(CameraPolicy.diLink5Asleep(held));
    }

    @Test
    public void diLink5DecisionTableNeverWakesAndSamplesOnlyWhenHeld() {
        for (int bits = 0; bits < 256; bits++) {
            CameraPolicy.Facts f = off();
            f.diLink5 = true;
            f.consumerHeld = (bits & 1) != 0;
            f.liveConsumer = (bits & 2) != 0;
            f.running = (bits & 4) != 0;
            f.sourceReleased = (bits & 8) != 0;
            f.ready = (bits & 16) != 0;
            f.starting = (bits & 32) != 0;
            f.reversing = (bits & 64) != 0;
            f.noHolderMs = (bits & 128) != 0 ? CameraPolicy.STUCK_MS : 0L;
            CameraPolicy.Action a = CameraPolicy.decide(f, true);
            assertFalse("bits " + bits, a == CameraPolicy.Action.WAKE);
            boolean holds = f.consumerHeld && f.liveConsumer && f.running && !f.sourceReleased;
            assertEquals("bits " + bits, holds, CameraPolicy.diLink5ConsumerHolds(f));
            // A held source samples once ready. Otherwise a live consumer is waited for until the span runs out;
            // then a running pipeline has no picture and a stopped one is asleep. No live consumer: asleep.
            boolean waitOver = f.noHolderMs >= CameraPolicy.STUCK_MS;
            CameraPolicy.Action expected;
            if (holds) {
                expected = f.ready ? CameraPolicy.Action.SAMPLE : CameraPolicy.Action.WAIT;
            } else if (!f.liveConsumer) {
                expected = CameraPolicy.Action.DILINK5_ASLEEP;
            } else if (!waitOver) {
                expected = CameraPolicy.Action.WAIT;
            } else {
                expected = f.running ? CameraPolicy.Action.NO_PICTURE : CameraPolicy.Action.DILINK5_ASLEEP;
            }
            assertEquals("bits " + bits, expected, a);
            assertEquals("bits " + bits, !holds && expected == CameraPolicy.Action.DILINK5_ASLEEP,
                    CameraPolicy.diLink5Asleep(f));
            // Waiting only reads facts: sampling still needs a holding consumer.
            assertEquals("bits " + bits, holds && f.ready, CameraPolicy.liveReady(f));
        }
    }

    @Test
    public void diLink5KeepsTheGeneralRefusalsFirst() {
        CameraPolicy.Facts view = diLink5Held();
        view.carView = true;
        assertEquals(CameraPolicy.Action.BUSY_CAR_VIEW, CameraPolicy.decide(view, true));
        CameraPolicy.Facts restarting = diLink5Held();
        restarting.restarting = true;
        assertEquals(CameraPolicy.Action.BUSY_RESTART, CameraPolicy.decide(restarting, true));
        CameraPolicy.Facts noBackend = diLink5Held();
        noBackend.backendMissing = true;
        assertEquals(CameraPolicy.Action.CLIP, CameraPolicy.decide(noBackend, true));
        CameraPolicy.Facts oneView = diLink5Held();
        oneView.singleViews = false;
        assertEquals(CameraPolicy.Action.SINGLE_UNSUPPORTED, CameraPolicy.decide(oneView, true));
        // Not DiLink 5: the consumer facts don't matter.
        CameraPolicy.Facts legacy = live();
        assertFalse(CameraPolicy.diLink5Asleep(legacy));
        assertEquals(CameraPolicy.Action.SAMPLE, CameraPolicy.decide(legacy, true));
    }

    @Test
    public void anyLiveCameraConsumerCounts() {
        assertFalse(CameraPolicy.liveConsumer(false, false, false, false, false, false));
        assertTrue("ACC on", CameraPolicy.liveConsumer(true, false, false, false, false, false));
        assertTrue("recording", CameraPolicy.liveConsumer(false, true, false, false, false, false));
        assertTrue("Sentry active", CameraPolicy.liveConsumer(false, false, true, false, false, false));
        assertTrue("live view", CameraPolicy.liveConsumer(false, false, false, true, false, false));
        assertTrue("camera view", CameraPolicy.liveConsumer(false, false, false, false, true, false));
        assertTrue("blind spot", CameraPolicy.liveConsumer(false, false, false, false, false, true));
    }

    @Test
    public void theCarsOwnCameraViewIsNeverDisturbed() {
        CameraPolicy.Facts running = live();
        running.carView = true;
        assertEquals(CameraPolicy.Action.BUSY_CAR_VIEW, CameraPolicy.decide(running, true));
        CameraPolicy.Facts stopped = off();
        stopped.carView = true;
        assertEquals(CameraPolicy.Action.BUSY_CAR_VIEW, CameraPolicy.decide(stopped, false));
    }

    @Test
    public void aRestartingCameraServiceAnswersBusy() {
        CameraPolicy.Facts f = off();
        f.restarting = true;
        assertEquals(CameraPolicy.Action.BUSY_RESTART, CameraPolicy.decide(f, true));
        CameraPolicy.Facts running = live();
        running.restarting = true;
        assertEquals(CameraPolicy.Action.BUSY_RESTART, CameraPolicy.decide(running, false));
    }

    @Test
    public void eventClipsAreUsedOnlyWhenNoLivePictureIsPossible() {
        CameraPolicy.Facts none = new CameraPolicy.Facts();
        assertEquals(CameraPolicy.Action.CLIP, CameraPolicy.decide(none, true));
        CameraPolicy.Facts noBackend = live();
        noBackend.backendMissing = true;
        assertEquals(CameraPolicy.Action.CLIP, CameraPolicy.decide(noBackend, false));
        for (CameraPolicy.Facts f : new CameraPolicy.Facts[] {live(), off()}) {
            assertFalse(CameraPolicy.decide(f, true) == CameraPolicy.Action.CLIP);
        }
    }

    @Test
    public void theCombinedViewOnlyServesAll() {
        CameraPolicy.Facts f = live();
        f.singleViews = false;
        assertEquals(CameraPolicy.Action.SINGLE_UNSUPPORTED, CameraPolicy.decide(f, true));
        assertEquals(CameraPolicy.Action.SAMPLE, CameraPolicy.decide(f, false));
        CameraPolicy.Facts stopped = off();
        stopped.singleViews = false;
        assertEquals(CameraPolicy.Action.SINGLE_UNSUPPORTED, CameraPolicy.decide(stopped, true));
        assertEquals(CameraPolicy.Action.WAKE, CameraPolicy.decide(stopped, false));
    }

    @Test
    public void waitsEndOnAPictureOrWhenHopeless() {
        CameraPolicy.Facts f = live();
        assertTrue(CameraPolicy.liveReady(f));
        assertFalse(CameraPolicy.waitHopeless(f));
        f.ready = false;
        assertFalse(CameraPolicy.liveReady(f));
        f.sourceReleased = true;
        assertFalse("a released source is never a picture", CameraPolicy.liveReady(f));
        CameraPolicy.Facts view = live();
        view.carView = true;
        assertFalse(CameraPolicy.liveReady(view));
        assertTrue(CameraPolicy.waitHopeless(view));
        CameraPolicy.Facts restarting = off();
        restarting.restarting = true;
        assertTrue(CameraPolicy.waitHopeless(restarting));
        assertTrue(CameraPolicy.waitHopeless(new CameraPolicy.Facts()));
        assertFalse(CameraPolicy.waitHopeless(off()));
    }

    @Test
    public void notReadySpanContinuesAcrossCloseLooksAndRestartsAfterAGap() {
        assertEquals(0L, CameraPolicy.notReadySince(5_000L, 6_000L, false, 7_000L));
        assertEquals(7_000L, CameraPolicy.notReadySince(0L, 0L, true, 7_000L));
        assertEquals(7_000L, CameraPolicy.notReadySince(7_000L, 7_000L, true, 7_200L));
        long lastLook = 20_000L;
        assertEquals(7_000L, CameraPolicy.notReadySince(7_000L, lastLook,
                true, lastLook + CameraPolicy.OBSERVE_GAP_MS));
        assertEquals(lastLook + CameraPolicy.OBSERVE_GAP_MS + 1, CameraPolicy.notReadySince(7_000L, lastLook,
                true, lastLook + CameraPolicy.OBSERVE_GAP_MS + 1));
    }

    @Test
    public void waitHintsAreWholeSeconds() {
        assertEquals(1, CameraPolicy.retrySeconds(0L));
        assertEquals(1, CameraPolicy.retrySeconds(1L));
        assertEquals(1, CameraPolicy.retrySeconds(1_000L));
        assertEquals(2, CameraPolicy.retrySeconds(1_001L));
        assertEquals(120, CameraPolicy.retrySeconds(119_500L));
        assertEquals(3600, CameraPolicy.retrySeconds(Long.MAX_VALUE / 2));
        assertEquals(1, CameraPolicy.retrySeconds(-5L));
    }

    @Test
    public void waitIsBoundedToEightSeconds() {
        assertEquals(8_000L, CameraPolicy.WAIT_MS);
        assertEquals(3, CameraPolicy.RETRY_WARMING_SEC);
        assertEquals(3, CameraPolicy.RETRY_IN_USE_SEC);
    }

    @Test
    public void aStartThatEndedWithoutAPipelineIsReportedNotWaitedOut() {
        CameraPolicy.Facts starting = off();
        starting.starting = true;
        assertFalse(CameraPolicy.startEnded(starting));
        assertFalse(CameraPolicy.startEnded(live()));
        CameraPolicy.Facts warming = live();
        warming.ready = false;
        assertFalse("running without a picture yet is still warming up", CameraPolicy.startEnded(warming));
        assertTrue("start finished, nothing running", CameraPolicy.startEnded(off()));
        assertFalse("no pipeline is the hopeless case, not a failed start",
                CameraPolicy.startEnded(new CameraPolicy.Facts()));
    }

    @Test
    public void everyParkedDiLink5StillChecksTheBattery() {
        assertTrue(CameraPolicy.guardParkedSample(true, false));
        assertFalse("car on", CameraPolicy.guardParkedSample(true, true));
        assertFalse("not DiLink 5: a still of running cameras costs nothing extra",
                CameraPolicy.guardParkedSample(false, false));
        assertFalse(CameraPolicy.guardParkedSample(false, true));
    }

    // ── the preview lease: only this tool's own wake keeps it, and only for a minute ──────────────────────────

    @Test
    public void leaseIsRefreshedOnlyWithinAMinuteOfThisToolsWake() {
        long wake = 500_000L;
        assertTrue(CameraPolicy.mayRefreshLease(wake, wake));
        assertTrue(CameraPolicy.mayRefreshLease(wake, wake + 8_000L));
        assertTrue(CameraPolicy.mayRefreshLease(wake, wake + CameraPolicy.LEASE_WINDOW_MS - 1));
        assertFalse(CameraPolicy.mayRefreshLease(wake, wake + CameraPolicy.LEASE_WINDOW_MS));
        assertFalse("an hour of polling never keeps it", CameraPolicy.mayRefreshLease(wake, wake + 3_600_000L));
        assertFalse("never woke", CameraPolicy.mayRefreshLease(0L, wake));
        assertFalse("clock before the wake", CameraPolicy.mayRefreshLease(wake, wake - 1));
        // Lease lapse (30 s) after the last refresh: at most window + 30 s of camera time per wake, and the next
        // wake waits for the 2-minute limiter.
        assertEquals(60_000L, CameraPolicy.LEASE_WINDOW_MS);
    }

    // ── the power guard: the readings Sentry acts on ───────────────────────────────────────────────────────────

    @Test
    public void sentryCutoffIsReadLikeSentryReadsIt() throws Exception {
        assertEquals(10, CameraPolicy.socCutoffPercent(null));
        assertEquals(10, CameraPolicy.socCutoffPercent(new JSONObject()));
        assertEquals(20, CameraPolicy.socCutoffPercent(new JSONObject().put("lowSocCutoffPercent", 20)));
        assertEquals(0, CameraPolicy.socCutoffPercent(new JSONObject().put("lowSocCutoffPercent", 0)));
        assertEquals(0, CameraPolicy.socCutoffPercent(new JSONObject().put("lowSocCutoffPercent", -4)));
        assertEquals(100, CameraPolicy.socCutoffPercent(new JSONObject().put("lowSocCutoffPercent", 1000)));
        assertEquals(10, CameraPolicy.socCutoffPercent(new JSONObject().put("lowSocCutoffPercent", "x")));
    }

    @Test
    public void onlyAChargingGunCountsAsPluggedIn() {
        assertTrue(CameraPolicy.pluggedIn(2));
        assertTrue(CameraPolicy.pluggedIn(3));
        assertTrue(CameraPolicy.pluggedIn(4));
        assertFalse("vehicle-to-load discharges", CameraPolicy.pluggedIn(5));
        assertFalse(CameraPolicy.pluggedIn(0));
        assertFalse(CameraPolicy.pluggedIn(Integer.MIN_VALUE));
    }

    @Test
    public void camerasAreNotWokenOnALowBattery() {
        int normal = 1;
        int low = CameraPolicy.VOLTAGE_LEVEL_LOW;
        int unknown = Integer.MIN_VALUE;
        // HV at or below Sentry's cutoff.
        assertTrue(CameraPolicy.batteryTooLow(10.0, 10, false, false, normal));
        assertTrue(CameraPolicy.batteryTooLow(4.0, 10, false, false, unknown));
        assertFalse(CameraPolicy.batteryTooLow(10.5, 10, false, false, normal));
        assertFalse(CameraPolicy.batteryTooLow(55.0, 10, false, false, normal));
        // Cutoff 0 = off, as in Sentry.
        assertFalse(CameraPolicy.batteryTooLow(3.0, 0, false, false, normal));
        // Charging lifts the HV limit, as Sentry's cutoff does.
        assertFalse(CameraPolicy.batteryTooLow(4.0, 10, false, true, normal));
        // Sentry already latched its low-battery cutoff for this park.
        assertTrue(CameraPolicy.batteryTooLow(Double.NaN, 10, true, false, normal));
        assertFalse(CameraPolicy.batteryTooLow(Double.NaN, 10, true, true, normal));
        // The car reports its 12 V battery low: never, even while charging.
        assertTrue(CameraPolicy.batteryTooLow(80.0, 10, false, false, low));
        assertTrue(CameraPolicy.batteryTooLow(80.0, 10, false, true, low));
        // Unknown readings never block.
        assertFalse(CameraPolicy.batteryTooLow(Double.NaN, 10, false, false, unknown));
        assertFalse(CameraPolicy.batteryTooLow(0.0, 10, false, false, unknown));
        assertFalse(CameraPolicy.batteryTooLow(-1.0, 10, false, false, unknown));
    }

    private static CameraPolicy.Facts off() {
        CameraPolicy.Facts f = new CameraPolicy.Facts();
        f.pipeline = true;
        return f;
    }

    private static CameraPolicy.Facts live() {
        CameraPolicy.Facts f = off();
        f.running = true;
        f.ready = true;
        return f;
    }

    /** DiLink 5 running with an open source that a consumer holds (by the last reconcile and right now). */
    private static CameraPolicy.Facts diLink5Held() {
        CameraPolicy.Facts f = live();
        f.diLink5 = true;
        f.consumerHeld = true;
        f.liveConsumer = true;
        return f;
    }
}
