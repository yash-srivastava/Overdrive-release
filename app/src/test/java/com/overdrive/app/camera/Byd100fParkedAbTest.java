package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.monitor.GearMonitor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * #1911 A/B: on a BYD100F with the parked Sentry opt-in on and ACC off, no car sentry-mode pair,
 * no 409 vote, an MCU keep-awake loop instead, and no com.byd.avc keep-alive or warm-up.
 * Everything else is unchanged.
 */
public class Byd100fParkedAbTest {

    @Test
    public void appliesOnlyOnByd100fWithTheOptInWhileParked() {
        for (boolean byd100f : new boolean[] {false, true}) {
            for (boolean optIn : new boolean[] {false, true}) {
                for (boolean parked : new boolean[] {false, true}) {
                    assertEquals(byd100f + "/" + optIn + "/" + parked,
                            byd100f && optIn && parked,
                            Byd100fParkedAb.applies(byd100f, optIn, parked));
                }
            }
        }
    }

    @Test
    public void keepAwakeWriteIsDueOnlyAtPowerLevelOff() {
        assertTrue(Byd100fParkedAb.writesKeepAwakeAt(0));
        assertFalse(Byd100fParkedAb.writesKeepAwakeAt(1));  // ACC
        assertFalse(Byd100fParkedAb.writesKeepAwakeAt(2));  // ON
        assertFalse(Byd100fParkedAb.writesKeepAwakeAt(3));  // OK
        assertFalse(Byd100fParkedAb.writesKeepAwakeAt(-1)); // unknown
    }

    @Test
    public void parkedNeedsAnOffReadingAndNoAuthoritativeAccOn() {
        assertTrue(Byd100fParkedAb.parked(Boolean.TRUE, false, false));
        assertTrue(Byd100fParkedAb.parked(null, true, false));
        assertTrue(Byd100fParkedAb.parked(Boolean.FALSE, true, false));
        assertFalse(Byd100fParkedAb.parked(null, false, false));
        assertFalse(Byd100fParkedAb.parked(Boolean.FALSE, false, false));
        // AccMonitor saw ACC on: driving, whatever the admitted state still says.
        assertFalse(Byd100fParkedAb.parked(Boolean.TRUE, false, true));
        assertFalse(Byd100fParkedAb.parked(Boolean.TRUE, true, true));
    }

    @Test
    public void cadenceAndValueMatchTheFieldAnalysis() {
        assertEquals(5_000L, Byd100fParkedAb.MCU_KEEP_AWAKE_INTERVAL_MS);
        assertEquals(10, Byd100fParkedAb.MCU_KEEP_AWAKE_VALUE);
        assertEquals("BYD100F parked A/B: car sentry-mode pair and 409 vote skipped;"
                + " MCU keep-awake every 5 s (#1911)", Byd100fParkedAb.POWER_LOG);
    }

    @Test
    public void theLaunchGateRefusesEveryKindWhileTheAbApplies() {
        AvcLaunchGate.Car parkedAb = new AvcLaunchGate.Car(true, GearMonitor.GEAR_P, Boolean.FALSE, true);
        for (AvcLaunchGate.Kind kind : AvcLaunchGate.Kind.values()) {
            assertEquals(kind.name(), AvcLaunchGate.BYD100F_PARKED_AB_REFUSAL,
                    AvcLaunchGate.refusal(kind, parkedAb));
        }
        AvcLaunchGate.ColdOpen cold = AvcLaunchGate.coldOpen(true, true, parkedAb);
        assertFalse(cold.start);
        assertFalse(cold.bringToFront);
        // Without the A/B the same car may start it, as before.
        AvcLaunchGate.Car parked = new AvcLaunchGate.Car(true, GearMonitor.GEAR_P, Boolean.FALSE);
        assertNull(AvcLaunchGate.refusal(AvcLaunchGate.Kind.COLD_OPEN, parked));
        assertTrue(AvcLaunchGate.coldOpen(true, false, parked).start);
    }

    /** Other head units must not even read the setting. */
    @Test
    public void platformIsCheckedBeforeTheSetting() throws Exception {
        String ab = read("src/main/java/com/overdrive/app/camera/Byd100fParkedAb.java");
        for (String method : new String[] {"public static boolean appliesWhenParked()",
                "public static boolean skipsAvcNow()"}) {
            int start = ab.indexOf(method);
            int platform = ab.indexOf("if (!DiLink100Platform.isByd100f()) return false;", start);
            int optIn = ab.indexOf("Byd100fParkedSentryGate.isOptedIn()", start);
            assertTrue(method, start > 0 && platform > start && optIn > platform);
        }
    }

    /** The power batch: A/B branch skips the pair and the 409 vote; the OFF branch is unchanged. */
    @Test
    public void accSentryBatchSkipsThePairAndThe409OnlyInTheAbBranch() throws Exception {
        String d = read("src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        int batch = d.indexOf("private static boolean applyPeripheralPowerBatch(");
        int end = d.indexOf("// ==================== OEM-PARITY MCU POWER HOLD", batch);
        String body = d.substring(batch, end);
        int stopAtOff = body.indexOf("byd100fMcuKeepAwake.stop(\"parked holds ended\");");
        int offBranch = body.indexOf("SPECIAL_CONFIG_REMOTE_POWER_MODE, 0)");
        int ab = body.indexOf("Byd100fParkedAb.appliesWhenParked()");
        int loop = body.indexOf("byd100fMcuKeepAwake.ensureRunning(generation, keepAwakeId);", ab);
        int abReturn = body.indexOf("return batch.finish();", loop);
        int pair = body.indexOf("SPECIAL_CONFIG_REMOTE_POWER_MODE, 1)");
        int vote = body.indexOf("SENTRY_ISP_NEED_409_SET, 1)");
        int mcuHold = body.indexOf("batch.writePower(OEM_MCU_POWER_HOLD_ID, 1)");
        assertTrue(stopAtOff > 0 && stopAtOff < offBranch);
        assertTrue(offBranch < ab);
        assertTrue(ab < loop && loop < abReturn);
        // The A/B returns before every enable-side write.
        assertTrue(abReturn < mcuHold && abReturn < pair && abReturn < vote);
        // The OFF branch still restores the stock values, 409 included.
        String off = body.substring(offBranch, ab);
        assertTrue(off.contains("SPECIAL_CONFIG_DATA_MODULE_POWER, 2)"));
        assertTrue(off.contains("batch.writePower(OEM_MCU_POWER_HOLD_ID, 0)"));
        assertTrue(off.contains("SENTRY_ISP_NEED_409_SET, 0)"));
        assertTrue(off.contains("SENTRY_ISP_WORK_STATE_SET, 0)"));
        // An unknown feature id falls back to the existing writes instead of guessing.
        assertTrue(body.contains("Byd100fParkedAb.POWER_FALLBACK_LOG"));
    }

    @Test
    public void loopStopsAtAccOnOptOutAndEndOfHolds() throws Exception {
        String d = read("src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        int start = d.indexOf("private static String byd100fMcuKeepAwakeStopReason(long generation)");
        String body = d.substring(start, d.indexOf("\n    }\n", start));
        assertTrue(body.contains("\"daemon stopping\""));
        assertTrue(body.contains("\"parked cycle ended\""));
        assertTrue(body.contains("\"ACC on\""));
        assertTrue(body.contains("\"parked holds ended\""));
        assertTrue(body.contains("\"opt-in off\""));
        assertTrue(d.contains(".writesKeepAwakeAt(lastPowerLevel)"));
    }

    /** No com.byd.avc warm-up, keep-alive or static keep-alive while the A/B applies. */
    @Test
    public void avcWarmupAndKeepAliveSkipWhileTheAbApplies() throws Exception {
        String w = read("src/main/java/com/overdrive/app/camera/AvcHalWarmup.java");
        int warm = w.indexOf("public boolean warmupAndWait(\n");
        int skip = w.indexOf("if (skipForByd100fParkedAb()) {", warm);
        int lane = w.indexOf("synchronized (WARMUP_LANE)", warm);
        assertTrue(warm > 0 && skip > warm && skip < lane);
        int keep = w.indexOf("public synchronized void startKeepAlive()");
        assertTrue(w.indexOf("isDiLink100AvmPath() || skipForByd100fParkedAb()", keep) > keep);
        int ensure = w.indexOf("public static boolean ensureAvcAlive()");
        int ensureSkip = w.indexOf("if (skipForByd100fParkedAb()) return false;", ensure);
        int ensureLane = w.indexOf("synchronized (AVC_PROCESS_LANE)", ensure);
        assertTrue(ensureSkip > ensure && ensureSkip < ensureLane);
        assertTrue(w.contains("if (skipForByd100fParkedAb()) continue;"));
    }

    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
    }
}
