package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** #2370: the DiLink 5 keyfob detection test's gate, frame log, cleanup and lack of any vehicle command. */
public class KeyFobDi5ProbeTest {
    private static final byte[] DETECTED = frame14(0x01, 0x08);
    private static final byte[] AWAY = frame14(0x01, 0x04);

    // ---- Gate ------------------------------------------------------------------------------------

    @Test public void switchDefaultsOffAndSavesOnlyAsABoolean() throws Exception {
        assertFalse(RemoteAccessSettings.defaults().has(RemoteAccessSettings.KEY_FOB_DI5_PROBE_KEY));
        assertFalse(RemoteAccessSettings.keyFobDi5Probe(RemoteAccessSettings.defaults()));
        assertFalse(RemoteAccessSettings.keyFobDi5Probe(null));
        assertFalse(RemoteAccessSettings.keyFobDi5Probe(new JSONObject().put("keyFobDi5Probe", "true")));
        JSONObject on = RemoteAccessSettings.merge(RemoteAccessSettings.defaults(),
                new JSONObject().put("keyFobDi5Probe", true));
        assertTrue(RemoteAccessSettings.keyFobDi5Probe(on));
        assertTrue(RemoteAccessSettings.keyFobDi5Probe(RemoteAccessSettings.fromPersisted(on)));
        // The master switch stays off: the test does not need it.
        assertFalse(on.getBoolean("enabled"));
        try {
            RemoteAccessSettings.merge(RemoteAccessSettings.defaults(), new JSONObject().put("keyFobDi5Probe", 1));
            fail("a non-boolean must be rejected");
        } catch (IllegalArgumentException expected) {
            assertEquals("keyFobDi5Probe must be a boolean", expected.getMessage());
        }
    }

    @Test public void gateNeedsTheSwitchDiLink5ModeAnAllowedHeadUnitAndNoServiceMode() throws Exception {
        for (Boolean on : new Boolean[]{null, false, true})
            for (boolean di5 : new boolean[]{false, true})
                for (boolean platform : new boolean[]{false, true})
                    for (boolean paused : new boolean[]{false, true}) {
                        JSONObject settings = RemoteAccessSettings.defaults();
                        if (on != null) settings.put(RemoteAccessSettings.KEY_FOB_DI5_PROBE_KEY, on);
                        String reason = KeyFobDi5Probe.stopReason(settings, di5, platform, paused);
                        String expected = !Boolean.TRUE.equals(on) ? "disabled" : !di5 ? "mode"
                                : !platform ? "platform" : paused ? "service_mode" : null;
                        assertEquals(on + "/" + di5 + "/" + platform + "/" + paused, expected, reason);
                    }
    }

    @Test public void neverRunsOnTheKeyfobMonitorsOwnHeadUnits() {
        assertFalse("DiLink 3/4 on Android 10", KeyFobDi5Probe.platformAllowed(29, false, "DiLink3"));
        assertFalse("older Android", KeyFobDi5Probe.platformAllowed(28, false, "DiLink3"));
        assertFalse("BYD100F", KeyFobDi5Probe.platformAllowed(33, true, "BYD100F"));
        assertFalse("D50F", KeyFobDi5Probe.platformAllowed(33, false, "D50F_LC"));
        assertFalse("D50F", KeyFobDi5Probe.platformAllowed(33, false, " d50f "));
        assertTrue("DiLink 5 on Android 11", KeyFobDi5Probe.platformAllowed(30, false, "DI5"));
        assertTrue(KeyFobDi5Probe.platformAllowed(33, false, null));
    }

    @Test public void planIsInertUnlessWantedOrAStaleEntryNeedsRemoving() {
        int[] markerReads = {0};
        java.util.function.BooleanSupplier pending = () -> { markerReads[0]++; return true; };
        assertEquals(KeyFobDi5Probe.Plan.KEEP, KeyFobDi5Probe.plan(true, true, true, pending));
        assertEquals(KeyFobDi5Probe.Plan.STOP, KeyFobDi5Probe.plan(false, true, true, pending));
        assertEquals(KeyFobDi5Probe.Plan.START, KeyFobDi5Probe.plan(true, false, true, pending));
        assertEquals("nothing outside DiLink 5", KeyFobDi5Probe.Plan.NOTHING,
                KeyFobDi5Probe.plan(false, false, false, pending));
        assertEquals("the marker is not even read there", 0, markerReads[0]);
        assertEquals(KeyFobDi5Probe.Plan.RECONCILE, KeyFobDi5Probe.plan(false, false, true, pending));
        assertEquals(KeyFobDi5Probe.Plan.NOTHING, KeyFobDi5Probe.plan(false, false, true, () -> false));
    }

    @Test public void applyReturnsBeforeAnyWorkWhenOffAndNotDiLink5() throws Exception {
        String probe = read("app/src/main/java/com/overdrive/app/remoteaccess/KeyFobDi5Probe.java");
        int apply = probe.indexOf("public static synchronized void apply(Context context, JSONObject settings) {");
        int early = probe.indexOf("if (!on && instance == null && !DiLink5Platform.isSelected()) return;", apply);
        assertTrue(apply > 0 && early > apply);
        assertEquals("only the switch is read before it",
                "boolean on = RemoteAccessSettings.keyFobDi5Probe(settings);",
                probe.substring(apply, early).replaceAll("(?s).*try \\{\\s*", "").replaceAll("(?s)\\s*//.*", "").trim());
        assertTrue(probe.contains("if (on) DiLink5Platform.refreshActiveModeFromCommittedMarker();"));
        assertFalse("never the config lock on the main thread", probe.contains("refreshActiveMode()"));
    }

    // ---- Subscription ----------------------------------------------------------------------------

    @Test public void subscribeRegistersListenersThenAddsTheEntryAndLogsEachStep() {
        FakeSdk sdk = new FakeSdk();
        sdk.genericFailure = new NoSuchFieldException("mIBYDAutoListenerMap");
        FakeMarker marker = new FakeMarker();
        List<String> lines = new ArrayList<>();
        KeyFobDi5Probe.Session session = session(sdk, marker, lines);
        session.tick(0L);
        assertTrue(session.subscribed());
        assertEquals(Arrays.asList("open", "typed:2387", "generic", "add"), sdk.calls);
        assertTrue("the marker is written before the ADD", marker.pending);
        assertEquals(Collections.singletonList("subscribe ok sub=1 service=bound ids=2387/2404 typed=ok"
                + " generic=exc:NoSuchFieldException:mIBYDAutoListenerMap table=ok"), bodies(lines));
        session.tick(1_000L);
        assertEquals("subscribed once", 1, sdk.count("add"));
    }

    @Test public void failuresNameTheStepAndExceptionClassAndRetryWithBackoff() {
        FakeSdk sdk = new FakeSdk();
        sdk.openFailure = new SecurityException("Unable to find app for caller");
        List<String> lines = new ArrayList<>();
        KeyFobDi5Probe.Session session = session(sdk, new FakeMarker(), lines);
        session.tick(0L);
        assertFalse(session.subscribed());
        assertEquals(Collections.singletonList("subscribe failed sub=1 step=device device=exc:SecurityException retryInS=10"),
                bodies(lines));
        session.tick(9_999L);
        assertEquals("no retry before 10 s", 1, sdk.count("open"));
        session.tick(10_000L);
        assertEquals(2, sdk.count("open"));
        assertEquals("the same failure is not logged again", 1, lines.size());
        session.tick(39_999L);
        assertEquals(2, sdk.count("open"));
        session.tick(40_000L);
        assertEquals("then 30 s later", 3, sdk.count("open"));
        sdk.openFailure = null;
        sdk.bound = false;
        session.tick(100_000L);
        assertEquals("an unbound OTA service sends nothing", 0, sdk.count("add") + sdk.count("remove"));
        assertEquals("subscribe failed sub=4 step=service service=unbound retryInS=300", body(lines.get(1)));
        sdk.bound = null;
        sdk.typedFailure = new NoSuchMethodException("registerListener");
        sdk.genericFailure = new NoSuchFieldException("mIBYDAutoListenerMap");
        session.tick(400_000L);
        assertEquals("subscribe failed sub=5 step=listener service=unknown ids=2387/2404"
                + " typed=exc:NoSuchMethodException:registerListener"
                + " generic=exc:NoSuchFieldException:mIBYDAutoListenerMap retryInS=300", body(lines.get(2)));
        assertEquals("no listener, no entry", 0, sdk.count("add"));
    }

    @Test public void aRefusedAddAddedNothingSoItIsNotRemovedAndItsListenersClose() {
        FakeSdk sdk = new FakeSdk();
        sdk.addResult = -2147482648;
        FakeMarker marker = new FakeMarker();
        List<String> lines = new ArrayList<>();
        KeyFobDi5Probe.Session session = session(sdk, marker, lines);
        session.tick(0L);
        assertFalse(session.subscribed());
        assertEquals(Arrays.asList("open", "typed:2387", "generic", "add", "typed-close", "generic-close"),
                sdk.calls);
        assertFalse(marker.pending);
        assertEquals("subscribe failed sub=1 step=table service=bound ids=2387/2404 typed=ok generic=ok"
                + " table=rc=-2147482648 remove=none_needed retryInS=10", body(lines.get(0)));
        sdk.typedSink.frame("typed", DETECTED);
        assertEquals("a closed attempt's listener logs nothing", 1, lines.size());
    }

    @Test public void aServiceThatRefusesBothRecordsIsRetriedWithoutAStaleEntryLoop() {
        // #2370, Sealion 7: ADD and REMOVE both answered rc=-1. The marker must not survive, or every
        // later attempt (and every start with the switch off) would retry a REMOVE that never succeeds.
        FakeSdk sdk = new FakeSdk();
        sdk.addResult = -1;
        sdk.removeResult = -1;
        FakeMarker marker = new FakeMarker();
        List<String> lines = new ArrayList<>();
        KeyFobDi5Probe.Session session = session(sdk, marker, lines);
        session.tick(0L);
        assertFalse(marker.pending);
        assertTrue(body(lines.get(0)), body(lines.get(0)).endsWith(" table=rc=-1 remove=none_needed retryInS=10"));
        sdk.calls.clear();
        session.tick(10_000L);
        assertEquals("the retry adds again, no stale-entry removal first",
                Arrays.asList("typed:2387", "generic", "add", "typed-close", "generic-close"), sdk.calls);
        assertEquals(0, sdk.count("remove"));
    }

    @Test public void aLostAddMayHaveLandedSoItIsRemoved() {
        FakeSdk sdk = new FakeSdk();
        sdk.addFailure = new IllegalStateException("binder_died");
        FakeMarker marker = new FakeMarker();
        List<String> lines = new ArrayList<>();
        KeyFobDi5Probe.Session session = session(sdk, marker, lines);
        session.tick(0L);
        assertEquals(Arrays.asList("open", "typed:2387", "generic", "add", "remove", "typed-close", "generic-close"),
                sdk.calls);
        assertFalse(marker.pending);
        assertTrue(body(lines.get(0)), body(lines.get(0)).endsWith(
                " table=exc:IllegalStateException:binder_died remove=removed retryInS=10"));
    }

    @Test public void reconcileEndsWhenTheServiceRefusesTheRemoval() {
        // A marker left by an earlier build on a service that refuses REMOVE: cleared once, not retried forever.
        FakeSdk sdk = new FakeSdk();
        sdk.removeResult = -1;
        FakeMarker marker = new FakeMarker();
        marker.pending = true;
        List<String> lines = new ArrayList<>();
        session(sdk, marker, lines).reconcile();
        assertFalse(marker.pending);
        assertEquals(Collections.singletonList(
                "stale table entry: removal refused (rc=-1), nothing left to remove (test off)"), bodies(lines));
        FakeSdk idle = new FakeSdk();
        session(idle, marker, lines).reconcile();
        assertTrue(idle.calls.isEmpty());
    }

    @Test public void aStaleEntryFromACrashIsRemovedBeforeTheNextAdd() {
        FakeSdk sdk = new FakeSdk();
        sdk.removeResult = -1;
        FakeMarker marker = new FakeMarker();
        marker.pending = true;
        List<String> lines = new ArrayList<>();
        KeyFobDi5Probe.Session session = session(sdk, marker, lines);
        session.tick(0L);
        assertEquals("no second ADD while the old entry stays", Arrays.asList("open", "remove"), sdk.calls);
        assertTrue(marker.pending);
        assertEquals("subscribe failed sub=1 step=stale_entry service=bound remove=rc=-1 retryInS=10", body(lines.get(0)));
        sdk.removeResult = 0;
        session.tick(10_000L);
        assertEquals(Arrays.asList("open", "remove", "remove", "typed:2387", "generic", "add"), sdk.calls);
        assertTrue(body(lines.get(1)), body(lines.get(1)).startsWith("subscribe ok sub=2 ")
                && body(lines.get(1)).endsWith(" table=ok staleEntry=removed"));
    }

    @Test public void disablingRemovesTheEntryFirstThenTheListeners() {
        FakeSdk sdk = new FakeSdk();
        FakeMarker marker = new FakeMarker();
        List<String> lines = new ArrayList<>();
        KeyFobDi5Probe.Session session = session(sdk, marker, lines);
        session.tick(0L);
        sdk.typedSink.frame("typed", DETECTED);
        sdk.calls.clear();
        session.close("disabled");
        assertEquals(Arrays.asList("remove", "typed-close", "generic-close"), sdk.calls);
        assertFalse(marker.pending);
        assertFalse(session.subscribed());
        assertEquals("unsubscribed sub=1 reason=disabled table=removed typed=removed generic=removed frames=1",
                body(lines.get(lines.size() - 1)));
        int logged = lines.size();
        sdk.typedSink.frame("typed", AWAY);
        sdk.genericSink.frame("generic", AWAY);
        assertEquals("frames after cleanup are dropped", logged, lines.size());
        session.close("disabled");
        assertEquals("a second close does nothing", logged, lines.size());
    }

    @Test public void aFailedRemovalKeepsTheMarkerForTheNextRun() {
        FakeSdk sdk = new FakeSdk();
        FakeMarker marker = new FakeMarker();
        List<String> lines = new ArrayList<>();
        KeyFobDi5Probe.Session session = session(sdk, marker, lines);
        session.tick(0L);
        sdk.removeResult = -1;
        session.close("mode");
        assertTrue(marker.pending);
        assertEquals("unsubscribed sub=1 reason=mode table=rc=-1 typed=removed generic=removed frames=0",
                body(lines.get(1)));
        // The process dies here. The next run with the switch off only removes the entry.
        FakeSdk next = new FakeSdk();
        List<String> after = new ArrayList<>();
        session(next, marker, after).reconcile();
        assertEquals(Arrays.asList("open", "remove"), next.calls);
        assertFalse(marker.pending);
        assertEquals(Collections.singletonList("stale table entry removed (test off)"), bodies(after));
        // Nothing left: a further run opens nothing.
        FakeSdk idle = new FakeSdk();
        session(idle, marker, after).reconcile();
        assertTrue(idle.calls.isEmpty());
        assertEquals(1, after.size());
    }

    @Test public void reconcileReportsARemovalThatStillFails() {
        FakeSdk sdk = new FakeSdk();
        sdk.openFailure = new IllegalStateException("device_null");
        FakeMarker marker = new FakeMarker();
        marker.pending = true;
        List<String> lines = new ArrayList<>();
        session(sdk, marker, lines).reconcile();
        assertTrue(marker.pending);
        assertEquals(Collections.singletonList(
                "stale table entry not removed: exc:IllegalStateException:device_null (retried at the next start)"),
                bodies(lines));
    }

    // ---- Frame log -------------------------------------------------------------------------------

    @Test public void frameLogKeepsTwelveRawFramesThenOnlyChangesOfDataBytesZeroAndOne() {
        KeyFobDi5Probe.FrameLog log = new KeyFobDi5Probe.FrameLog(1, 0L);
        assertEquals("raw sub=1 frame=1/12 via=typed len=14 layout=dilink34_14 bytes=0108 mask=8"
                + " meaning=key_detected hex=0000018000000108000000000000", log.frame("typed", DETECTED, 0L));
        for (int i = 2; i < KeyFobDi5Probe.FrameLog.RAW_LIMIT; i++) assertTrue(log.frame("typed", DETECTED, i) != null);
        assertTrue(log.frame("typed", DETECTED, 12L).endsWith(" (limit; later frames only when bytes 0-1 change)"));
        assertNull("same bytes after the limit", log.frame("typed", DETECTED, 13L));
        byte[] otherByte = DETECTED.clone();
        otherByte[11] = 0x55;
        assertNull("other data bytes are not presence", log.frame("typed", otherByte, 14L));
        assertEquals("change sub=1 frame=15 from=0108 via=generic len=14 layout=dilink34_14 bytes=0104 mask=4"
                + " meaning=key_away hex=0000018000000104000000000000", log.frame("generic", AWAY, 15L));
        assertEquals(15, log.total());
    }

    @Test public void eighteenByteReportsUseTheBytesAfterTheClock() {
        byte[] counted = {0, 0, 1, (byte) 0x80, 0, 0, 0x15, 0x03, 0x37, (byte) 0xc2, 0x20, 0x02, 0, 0, 0, 0, 0, 0};
        assertEquals("2002", KeyFobDi5Probe.FrameLog.dataBytes(counted));
        String line = new KeyFobDi5Probe.FrameLog(3, 0L).frame("typed", counted, 0L);
        assertTrue(line, line.startsWith("raw sub=3 frame=1/12 via=typed len=18 layout=byd100f_18 bytes=2002 mask=0"
                + " meaning=no_key_event hex=000001800000150337c22002"));
        byte[] odd = Arrays.copyOf(DETECTED, 16);
        assertTrue(new KeyFobDi5Probe.FrameLog(1, 0L).frame("typed", odd, 0L)
                .contains(" len=16 layout=unknown_16 bytes=0108 mask=-1 meaning=unknown_layout "));
    }

    @Test public void otherIdsEventsAndErrorsShowOnlyTheFirstFew() {
        KeyFobDi5Probe.FrameLog log = new KeyFobDi5Probe.FrameLog(1, 0L);
        byte[] driveMode = {0, 0, 3, 0x42, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8};
        assertEquals("other sub=1 via=generic len=14 hex=0000034200000102030405060708",
                log.frame("generic", driveMode, 0L));
        assertEquals("other sub=1 via=typed len=-1 hex=null", log.frame("typed", null, 0L));
        assertTrue(log.frame("typed", new byte[]{1, 2}, 0L) != null);
        assertNull(log.frame("generic", driveMode, 0L));
        for (int i = 0; i < KeyFobDi5Probe.FrameLog.OTHER_LIMIT; i++) {
            assertEquals("event sub=1 via=typed id=" + i, log.event("typed", i));
            assertTrue(log.error("typed", "frame_shape").startsWith("listener error sub=1 via=typed detail="));
        }
        assertNull(log.event("typed", 9));
        assertNull(log.error("generic", "listener_error"));
        assertEquals("other frames are not CAN 384 frames", 0, log.total());
    }

    @Test public void changeLinesAreBoundedPerMinuteAndPerSubscription() {
        KeyFobDi5Probe.FrameLog log = new KeyFobDi5Probe.FrameLog(1, 0L);
        for (int i = 0; i < KeyFobDi5Probe.FrameLog.RAW_LIMIT; i++) log.frame("typed", DETECTED, 0L);
        int logged = 0;
        long now = 0L;
        for (int minute = 0; minute < 40; minute++) {
            for (int i = 0; i < 50; i++) if (log.frame("typed", i % 2 == 0 ? AWAY : DETECTED, now) != null) logged++;
            now += KeyFobDi5Probe.FrameLog.WINDOW_MS;
            String count = log.tick(now);
            assertTrue(count, count.startsWith("frames sub=1 "));
        }
        assertEquals(KeyFobDi5Probe.FrameLog.CHANGE_LINES_MAX, logged);
        KeyFobDi5Probe.FrameLog fresh = new KeyFobDi5Probe.FrameLog(2, 0L);
        for (int i = 0; i < KeyFobDi5Probe.FrameLog.RAW_LIMIT; i++) fresh.frame("typed", DETECTED, 0L);
        int inOneMinute = 0;
        for (int i = 0; i < 50; i++) if (fresh.frame("typed", i % 2 == 0 ? AWAY : DETECTED, 1L) != null) inOneMinute++;
        assertEquals(KeyFobDi5Probe.FrameLog.CHANGES_PER_MINUTE, inOneMinute);
        assertEquals("frames sub=2 total=62 lastMinute=62 changes=50 suppressed=40 other=0 events=0 errors=0",
                fresh.tick(KeyFobDi5Probe.FrameLog.WINDOW_MS));
    }

    @Test public void countsEachMinuteWithFramesAndNotesListeningWithout() {
        KeyFobDi5Probe.FrameLog quiet = new KeyFobDi5Probe.FrameLog(1, 0L);
        assertNull(quiet.tick(59_999L));
        assertEquals("listening sub=1 no frames for 60s total=0 other=0 events=0 errors=0", quiet.tick(60_000L));
        for (long minute = 120_000L; minute <= 300_000L; minute += 60_000L) assertNull(quiet.tick(minute));
        assertEquals("then every 5 minutes", "listening sub=1 no frames for 360s total=0 other=0 events=0 errors=0",
                quiet.tick(360_000L));

        KeyFobDi5Probe.FrameLog busy = new KeyFobDi5Probe.FrameLog(2, 0L);
        busy.frame("typed", DETECTED, 10_000L);
        busy.frame("typed", AWAY, 20_000L);
        assertEquals("frames sub=2 total=2 lastMinute=2 changes=1 suppressed=0 other=0 events=0 errors=0",
                busy.tick(60_000L));
        assertEquals("a quiet minute after frames", "listening sub=2 no frames for 100s total=2 other=0 events=0 errors=0",
                busy.tick(120_000L));
    }

    // ---- No vehicle command ----------------------------------------------------------------------

    @Test public void theOnlyTableRecordsAreTheCan384AddAndRemove() throws Exception {
        assertArrayEquals(new byte[]{0, 0, 1, (byte) 0x80, 0, 0, 1, 1}, KeyFobDi5Probe.ADD);
        assertArrayEquals(new byte[]{0, 0, 1, (byte) 0x80, 0, 0, 1, 2}, KeyFobDi5Probe.REMOVE);
        // Every path through a session: failures, a stale entry, frames, cleanup and reconciliation.
        FakeSdk sdk = new FakeSdk();
        FakeMarker marker = new FakeMarker();
        marker.pending = true;
        sdk.addResult = 5;
        List<String> lines = new ArrayList<>();
        KeyFobDi5Probe.Session session = session(sdk, marker, lines);
        session.tick(0L);
        sdk.addResult = 0;
        session.tick(10_000L);
        sdk.typedSink.frame("typed", DETECTED);
        sdk.typedSink.event("typed", 1234);
        sdk.typedSink.error("typed", "code_1");
        session.tick(80_000L);
        sdk.removeResult = -1;
        session.close("disabled");
        sdk.removeResult = 0;
        session(sdk, marker, lines).reconcile();
        assertTrue(sdk.records.size() >= 5);
        for (byte[] record : sdk.records)
            assertTrue(Arrays.toString(record), Arrays.equals(record, KeyFobDi5Probe.ADD)
                    || Arrays.equals(record, KeyFobDi5Probe.REMOVE));
    }

    @Test public void theSdkWriterRefusesAnythingButThoseRecords() throws Exception {
        KeyFobDi5Probe.AndroidSdk sdk = new KeyFobDi5Probe.AndroidSdk(null);
        TableDevice device = new TableDevice();
        assertTrue(sdk.tableSupported(device));
        assertFalse(sdk.tableSupported(new Object()));
        assertEquals(0, sdk.sendTable(device, KeyFobDi5Probe.ADD.clone()));
        assertEquals(0, sdk.sendTable(device, KeyFobDi5Probe.REMOVE));
        assertEquals(2, device.sent.size());
        assertArrayEquals(KeyFobDi5Probe.ADD, device.sent.get(0));
        device.sent.get(1)[7] = 9;
        assertArrayEquals("the device gets a copy", new byte[]{0, 0, 1, (byte) 0x80, 0, 0, 1, 2}, KeyFobDi5Probe.REMOVE);
        // A remote-key style frame, another table ID and an empty record never reach the SDK.
        for (byte[] record : new byte[][]{{0, 0, 1, (byte) 0x80, 0, 0, 1, 3}, {0, 0, 3, 0x42, 0, 0, 1, 1},
                {1, 5}, {}}) {
            try {
                sdk.sendTable(device, record);
                fail(Arrays.toString(record));
            } catch (IllegalArgumentException expected) {
                assertEquals("not a CAN 384 table record", expected.getMessage());
            }
        }
        assertEquals(2, device.sent.size());
        try {
            sdk.sendTable(new Object(), KeyFobDi5Probe.ADD);
            fail("a device without the table call gets nothing");
        } catch (UnsupportedOperationException expected) {
            assertEquals("sendMonitorTable", expected.getMessage());
        }
    }

    @Test public void theProbeReachesNoVehicleCommandAndFeedsNoProximityDecision() throws Exception {
        String probe = read("app/src/main/java/com/overdrive/app/remoteaccess/KeyFobDi5Probe.java");
        for (String forbidden : new String[]{"RemoteKeyControl", "DoorLock", "setDoorLock", "AllDoorsLock",
                "FourDoorUnlock", "VehicleCommandRouter", "VehicleActuator", "KeyFobAccessMonitor", "KeyFobEventQueue",
                "KeyFobReceiverRelay", "KeyFobPresence", "OwnerUnlockSignal", "RemoteAccessApiHandler",
                "/api/remote-access", "/api/vehicle/lock", "/api/vehicle/unlock", "setBuffer", "getSystemService",
                "BYDAutoManager", "sendSetCommand", "BydManagerChannel", "Dilink5TelemetryBridge", "CameraDaemon",
                "Automations", "BydEvent"})
            assertFalse(forbidden, probe.contains(forbidden));
        // One daemon route, the existing app-to-daemon diagnostics log; one SDK write, guarded to the two records.
        assertEquals(1, count(probe, "DaemonHttpClient.open("));
        assertEquals("/api/vehicle/di5-diag", KeyFobDi5Probe.LOG_PATH);
        assertEquals(1, count(probe, "getMethod(\"sendMonitorTable\", byte[].class)"));
        assertTrue(probe.contains("if (!Arrays.equals(record, ADD) && !Arrays.equals(record, REMOVE))"));
        assertEquals(2, count(probe, "sdk.sendTable(device, "));
        assertTrue(probe.contains("int rc = sdk.sendTable(device, ADD);"));
        assertTrue(probe.contains("int rc = sdk.sendTable(device, REMOVE);"));
        // The daemon only asks whether to offer the switch; it never starts or stops the probe.
        String handler = read("app/src/main/java/com/overdrive/app/server/RemoteAccessApiHandler.java");
        assertEquals(1, count(handler, "KeyFobDi5Probe."));
        assertTrue(handler.contains("if (com.overdrive.app.remoteaccess.KeyFobDi5Probe.offered())\n"
                + "            result.getJSONObject(\"capabilities\").put(\"keyFobDi5Probe\", true);"));
    }

    // ---- Wiring ----------------------------------------------------------------------------------

    @Test public void lifecycleFollowsTheSavedSwitchTheAppStartAndServiceMode() throws Exception {
        String monitor = read("app/src/main/java/com/overdrive/app/remoteaccess/BluetoothAccessMonitor.java");
        assertTrue(monitor.contains("                KeyFobAccessMonitor.stop();\n"
                + "                KeyFobDi5Probe.stop(\"service_mode\");\n"));
        assertTrue(monitor.contains("            KeyFobAccessMonitor.apply(context, settings);\n"
                + "            // #2370: the DiLink 5 detection test has its own switch; it does not need the master switch.\n"
                + "            KeyFobDi5Probe.apply(context, settings);\n"));
        assertEquals(2, count(monitor, "KeyFobDi5Probe."));
        String application = read("app/src/main/java/com/overdrive/app/OverdriveApplication.kt");
        assertTrue(application.contains("KeyFobAccessMonitor.resumeIfEnabled(this)\n"
                + "            com.overdrive.app.remoteaccess.KeyFobDi5Probe.resumeIfEnabled(this)\n"));
        String bridge = read("app/src/main/java/com/overdrive/app/remote/RemoteDevViewBridgeService.kt");
        assertTrue(bridge.contains("com.overdrive.app.remoteaccess.KeyFobDi5Probe.stop(\"service_mode\")"));
        assertTrue(bridge.contains("com.overdrive.app.remoteaccess.KeyFobDi5Probe.resumeIfEnabled(application)"));
        String probe = read("app/src/main/java/com/overdrive/app/remoteaccess/KeyFobDi5Probe.java");
        // Each 30 s the worker re-reads the switch, the mode and Service Mode, and cleans up when one closes.
        assertTrue(probe.contains("String closed = closedReason();"));
        assertTrue(probe.contains("try { session.close(stopReason); }"));
        String rules = read("app/proguard-rules.pro");
        assertTrue(rules.contains("-keepclassmembers class * extends android.hardware.bydauto.ota.AbsBYDAutoOtaListener { *; }"));
    }

    @Test public void pageOffersTheSwitchOnlyWhereTheServerDoes() throws Exception {
        String html = read("app/src/main/assets/web/local/remote-access.html");
        int rule = html.indexOf("<label class=\"ra-rule ra-keyfob-di5-probe-rule\" id=\"raKeyFobDi5ProbeRule\" hidden>");
        int d50fLock = html.indexOf("id=\"raKeyFobD50fLockRule\"");
        assertTrue("next to the keyfob options", d50fLock > 0 && rule > d50fLock);
        assertTrue(html.contains("<input type=\"checkbox\" id=\"raKeyFobDi5Probe\" aria-label=\"Experimental: keyfob"
                + " detection test (DiLink 5)\" data-i18n-attr=\"aria-label:remote_access.keyfob_di5_probe\""
                + " aria-describedby=\"raKeyFobDi5ProbeDetail\" disabled>"));
        assertTrue(html.contains("remote-access.css?v=25"));
        JSONObject en = new JSONObject(read("app/src/main/assets/web/i18n/en.json")).getJSONObject("remote_access");
        assertEquals("Experimental: keyfob detection test (DiLink 5)", en.getString("keyfob_di5_probe"));
        String detail = en.getString("keyfob_di5_probe_desc");
        assertTrue(detail.startsWith("Detection only, for a test that sends us a Camera log."));
        assertTrue(detail.contains("It never locks or unlocks the car"));
        assertTrue(html.contains("data-i18n=\"remote_access.keyfob_di5_probe_desc\">" + detail + "</span>"));
        String script = read("app/src/main/assets/web/shared/remote-access.js");
        assertTrue(script.contains("state.status.capabilities.keyFobDi5Probe === true"));
        assertTrue(script.contains("if (di5ProbeOffered()) config.keyFobDi5Probe = el('raKeyFobDi5Probe').checked;"));
        assertTrue(script.contains("el('raKeyFobDi5ProbeRule').hidden = !di5ProbeOffered();"));
        assertTrue(script.contains("el('raKeyFobDi5Probe').checked = config.keyFobDi5Probe === true;"));
        String css = read("app/src/main/assets/web/shared/remote-access.css");
        assertTrue(css.contains(".ra-keyfob-di5-probe-rule[hidden]"));
    }

    // ---- Fakes -----------------------------------------------------------------------------------

    private static KeyFobDi5Probe.Session session(FakeSdk sdk, FakeMarker marker, List<String> lines) {
        long[] clock = {0L};
        return new KeyFobDi5Probe.Session(sdk, marker, line -> {
            synchronized (lines) { lines.add(line); }
        }, () -> clock[0], () -> 0L);
    }

    private static String body(String line) {
        assertTrue(line, line.matches("^\\[\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\] .*"));
        return line.substring(line.indexOf("] ") + 2);
    }

    private static List<String> bodies(List<String> lines) {
        List<String> result = new ArrayList<>();
        for (String line : lines) result.add(body(line));
        return result;
    }

    private static byte[] frame14(int byte0, int byte1) {
        return new byte[]{0, 0, 1, (byte) 0x80, 0, 0, (byte) byte0, (byte) byte1, 0, 0, 0, 0, 0, 0};
    }

    static final class FakeMarker implements KeyFobDi5Probe.Marker {
        boolean pending;
        @Override public boolean pending() { return pending; }
        @Override public boolean set() { pending = true; return true; }
        @Override public boolean clear() { pending = false; return true; }
    }

    static final class FakeSdk implements KeyFobDi5Probe.Sdk {
        final List<String> calls = new ArrayList<>();
        final List<byte[]> records = new ArrayList<>();
        Exception openFailure, typedFailure, genericFailure;
        RuntimeException addFailure;
        Boolean bound = Boolean.TRUE;
        int addResult, removeResult;
        KeyFobDi5Probe.Sink typedSink, genericSink;

        int count(String call) { return Collections.frequency(calls, call); }

        @Override public Object open() throws Exception {
            calls.add("open");
            if (openFailure != null) throw openFailure;
            return this;
        }

        @Override public int[] featureIds() { return new int[]{2387, 2404}; }
        @Override public Boolean serviceBound(Object device) { return bound; }
        @Override public boolean tableSupported(Object device) { return true; }

        @Override public AutoCloseable listenTyped(Object device, int reportId, KeyFobDi5Probe.Sink sink) throws Exception {
            calls.add("typed:" + reportId);
            if (typedFailure != null) throw typedFailure;
            typedSink = sink;
            return () -> calls.add("typed-close");
        }

        @Override public AutoCloseable listenGeneric(KeyFobDi5Probe.Sink sink) throws Exception {
            calls.add("generic");
            if (genericFailure != null) throw genericFailure;
            genericSink = sink;
            return () -> calls.add("generic-close");
        }

        @Override public int sendTable(Object device, byte[] record) {
            records.add(record.clone());
            boolean add = Arrays.equals(record, KeyFobDi5Probe.ADD);
            calls.add(add ? "add" : Arrays.equals(record, KeyFobDi5Probe.REMOVE) ? "remove" : "other");
            if (add && addFailure != null) throw addFailure;
            return add ? addResult : removeResult;
        }
    }

    /** Stands in for the DiLink 5 OTA device's table call. */
    public static final class TableDevice {
        final List<byte[]> sent = new ArrayList<>();

        public int sendMonitorTable(byte[] id) {
            sent.add(id);
            return 0;
        }
    }

    private static int count(String haystack, String needle) {
        int count = 0;
        for (int at = haystack.indexOf(needle); at >= 0; at = haystack.indexOf(needle, at + 1)) count++;
        return count;
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            for (Path candidate : new Path[]{current.resolve(relativePath),
                    current.resolve(relativePath.replaceFirst("^app/", ""))})
                if (Files.isRegularFile(candidate))
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            current = current.getParent();
        }
        throw new AssertionError("missing " + relativePath);
    }
}
