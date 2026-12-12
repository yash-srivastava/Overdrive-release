package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * Cabin audio hold (issue #2112, 1a): while the camera pipeline is stopped the daemon has no recorder and drops
 * every AAC packet, so it may ask the app to stop feeding its encoder. Only an app that set the CONFIG flag is
 * asked; a short gap (a pipeline restart) is not enough; the app holds on a lease, and anything but a fresh HOLD
 * means encode. AudioRecord, the wake word and the listener are not touched. With its opt-in (#2112 b) the same
 * hold covers a pipeline kept up in P with nothing to record.
 */
public class AacIngestHoldTest {

    private static final String SERVER = "app/src/main/java/com/overdrive/app/server/AacIngestServer.java";
    private static final String APP = "app/src/main/java/com/overdrive/app/audio/AppAudioCaptureController.java";
    private static final String APP_CLASS = "com.overdrive.app.audio.AppAudioCaptureController";

    @Test
    public void onlyAConfigWithTheFlagCanBeHeld() throws Exception {
        byte[] csd0 = {0x11, (byte) 0x88};
        // What an app that predates the flag sends, and what this one sends (initIngestSocket).
        assertFalse(AacIngestServer.canHold(config(csd0, null), 16 + csd0.length));
        assertTrue(AacIngestServer.canHold(config(csd0, AacIngestServer.CONFIG_FLAG_CAN_HOLD), 20 + csd0.length));
        assertFalse(AacIngestServer.canHold(config(csd0, 0), 20 + csd0.length));
        assertFalse(AacIngestServer.canHold(new byte[8], 8));
        // A CSD-0 length past the payload never reads as a flag.
        byte[] bad = config(csd0, AacIngestServer.CONFIG_FLAG_CAN_HOLD);
        bad[15] = 40;
        assertFalse(AacIngestServer.canHold(bad, bad.length));
    }

    @Test
    public void holdOnlyAfterTheRecorderHasBeenGoneAWhile() {
        long t0 = 5_000_000_000L;
        long after = AacIngestServer.HOLD_AFTER_NANOS;
        assertFalse(AacIngestServer.holdDue(t0, 0L, t0));
        assertFalse(AacIngestServer.holdDue(t0, 0L, t0 + after - 1));
        assertTrue(AacIngestServer.holdDue(t0, 0L, t0 + after));
        // DATA still in flight right after a HOLD is not answered again at once.
        assertFalse(AacIngestServer.holdDue(t0, t0 + after, t0 + after + 1));
        assertTrue(AacIngestServer.holdDue(t0, t0 + after, t0 + after + 500_000_000L));
    }

    @Test
    public void theAppHoldsOnALeaseAndAnythingElseMeansEncode() throws Exception {
        Class<?> app = Class.forName(APP_CLASS);
        Method next = app.getDeclaredMethod("nextHoldUntil", int.class, long.class);
        next.setAccessible(true);
        long lease = (Long) constant(app, "HOLD_LEASE_NANOS");
        long now = 7_000_000_000L;
        assertEquals(now + lease, next.invoke(null, AacIngestServer.DAEMON_HOLD, now));
        assertEquals(0L, next.invoke(null, AacIngestServer.DAEMON_RESUME, now));
        assertEquals(0L, next.invoke(null, 99, now));
        // 0 means "not held": a deadline that lands on 0 is moved off it.
        assertEquals(1L, next.invoke(null, AacIngestServer.DAEMON_HOLD, -lease));
    }

    @Test
    public void bothEndsAgreeOnTheWire() throws Exception {
        Class<?> app = Class.forName(APP_CLASS);
        assertEquals(AacIngestServer.CONFIG_FLAG_CAN_HOLD, constant(app, "CONFIG_FLAG_CAN_HOLD"));
        assertEquals(AacIngestServer.DAEMON_HOLD, constant(app, "DAEMON_HOLD"));
        assertEquals(AacIngestServer.DAEMON_RESUME, constant(app, "DAEMON_RESUME"));
        assertEquals(AacIngestServer.MSG_PROBE, constant(app, "MSG_PROBE"));
        assertTrue(AacIngestServer.DAEMON_HOLD != AacIngestServer.DAEMON_RESUME);
    }

    @Test
    public void theDaemonHoldsOnlyAFlaggedAppWithNoRecorderOrParkedIdle() throws Exception {
        String raw = body(read(SERVER), "private void handleClient(Socket client) {");
        // Every packet reaches a live encoder, also while a park hold is pending: the first clip after P
        // must find a packet since its CONFIG, or it opens video-only.
        int push = raw.indexOf("enc.pushAudioPacket(payloadBuf, 8, aacLength, ptsUs);");
        int open = raw.lastIndexOf("if (enc != null) {", push);
        assertTrue(open > 0 && push > open);
        String guard = raw.substring(open + "if (enc != null) {".length(), push).replaceAll("//[^\\n]*", "");
        assertFalse("nothing may gate the push of a live encoder: " + guard,
                guard.contains("if (") || guard.contains("parkedIdle") || guard.contains("canHold"));
        String client = flat(raw);
        assertTrue(client.contains("canHold = canHold(payloadBuf, payloadLength);"));
        int idle = client.indexOf("boolean idle = canHold && (enc == null ? !recorderUp() : parkedIdle(enc));");
        assertTrue(idle > client.indexOf("enc.pushAudioPacket(payloadBuf, 8, aacLength, ptsUs);"));
        // Held only for a flagged app, once the idle state has lasted.
        assertTrue(client.indexOf("holdDue(noRecorderSince, holdSentAt, now)", idle) > idle);
        // A PROBE resumes once the pipeline has its recorder (built before the camera opens) and is not
        // parked idle, so leaving P resumes as a drive mode starts its clip.
        assertTrue(client.contains("boolean resume = recorderUp() && (enc == null || !parkedIdle(enc));"));
        assertTrue(client.contains("sendDown(down, resume ? DAEMON_RESUME : DAEMON_HOLD);"));
    }

    @Test
    public void aParkHoldNeedsAFreshPTheLaneOffAndNothingWriting() {
        int p = com.overdrive.app.monitor.GearMonitor.GEAR_P;
        assertTrue(AacIngestServer.parkedIdle(p, true, false, false));
        // A stale or unknown gear reads as not P (GearMonitor.getFreshSample() is null): encode.
        assertFalse(AacIngestServer.parkedIdle(-1, true, false, false));
        assertFalse(AacIngestServer.parkedIdle(com.overdrive.app.monitor.GearMonitor.GEAR_R, true, false, false));
        assertFalse(AacIngestServer.parkedIdle(com.overdrive.app.monitor.GearMonitor.GEAR_D, true, false, false));
        // Something records or arms (lane on), a clip is written, or a flush reads the history ring.
        assertFalse(AacIngestServer.parkedIdle(p, false, false, false));
        assertFalse(AacIngestServer.parkedIdle(p, true, true, false));
        assertFalse(AacIngestServer.parkedIdle(p, true, false, true));
    }

    @Test
    public void theParkHoldIsOptInAndFailsOpen() throws Exception {
        String idle = flat(body(read(SERVER), "private boolean parkedIdle(HardwareEventRecorderGpu enc) {"));
        assertTrue(idle.contains("UnifiedConfigManager.getRecording().optBoolean(\"audioHoldInPark\", false)"));
        assertTrue(idle.contains("return parkOptIn;"));
        assertTrue(idle.contains("getFreshSample()"));
        assertTrue(idle.contains("} catch (Throwable t) { return false;"));
        // An encoder rebuilt while held has no CONFIG until DATA flows again: never hold it.
        int unconfigured = idle.indexOf(
                "if (cachedCsd0 != null && (lastConfiguredEncoder != enc || !enc.hasAudioConfig())) return false;");
        assertTrue(unconfigured > 0 && unconfigured < idle.indexOf("return parkOptIn;"));
    }

    @Test
    public void theAppStopsOnlyTheEncoderInputAndFailsOpen() throws Exception {
        String src = read(APP);
        assertTrue(body(src, "private void initIngestSocket() throws IOException {")
                .contains("out.writeInt(CONFIG_FLAG_CAN_HOLD);"));
        String capture = body(src, "private void captureLoop() {");
        int gate = capture.indexOf("if (heldByDaemon()) continue;");
        assertTrue(gate > capture.indexOf("if (!recordForMuxing) continue;"));
        assertTrue(gate < capture.indexOf("freeInputs.poll(INPUT_WAIT_MS, TimeUnit.MILLISECONDS)"));
        // The wake word and the live listener are served before the gate.
        assertTrue(capture.indexOf("sink.onPcm(") < gate);
        assertTrue(capture.indexOf("sendListenerPcm(consumerPcm, consumerLength);") < gate);

        String held = body(src, "private boolean heldByDaemon() {");
        assertTrue(held.contains("while (in.available() >= 8) {"));  // never blocks the capture thread
        assertTrue(held.contains("holdBroken = true;") && held.contains("held = false;"));
        // Once broken it still drains what the daemon writes.
        assertTrue(held.contains("if (n > 0) in.skipBytes(n);"));
        // The MIC chip keys on recordForMuxing: a hold leaves it as it is.
        assertFalse(held.contains("recordForMuxing"));
        assertTrue(held.contains("if (!held) staleOutputs.set(STALE_OUTPUTS_AFTER_HOLD);"));
    }

    private static byte[] config(byte[] csd0, Integer flags) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(48_000);
        out.writeInt(1);
        out.writeInt(64_000);
        out.writeInt(csd0.length);
        out.write(csd0);
        if (flags != null) out.writeInt(flags);
        return bytes.toByteArray();
    }

    private static Object constant(Class<?> type, String name) throws Exception {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

    private static String body(String src, String opening) {
        int start = src.indexOf(opening);
        assertTrue("missing " + opening, start >= 0);
        int end = src.indexOf("\n    }\n", start);
        assertTrue(end > start);
        return src.substring(start, end);
    }

    /** Whitespace runs as one space, so the checks do not depend on line breaks or indentation. */
    private static String flat(String src) {
        return src.replaceAll("\\s+", " ");
    }

    private static String read(String relative) throws Exception {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
