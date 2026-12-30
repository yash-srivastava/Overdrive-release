package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.remoteaccess.ParkedPhoneAudioGuard.Link;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Guard behaviour against a fake Bluetooth stack and store; no device access. */
public class ParkedPhoneAudioGuardTest {
    private static final String PHONE = "AA:BB:CC:DD:EE:FF";

    private final FakePlatform platform = new FakePlatform();
    private final FakeStore store = new FakeStore();
    private final long[] now = {100_000L};
    private final List<String> log = new ArrayList<>();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
    private ParkedPhoneAudioGuard guard = newGuard();

    private ParkedPhoneAudioGuard newGuard() {
        return new ParkedPhoneAudioGuard(platform, store, () -> now[0], log::add, executor);
    }

    @After public void shutdown() { executor.shutdownNow(); }

    private void tick(boolean setting, int power, boolean connected) {
        guard.tick(PHONE, setting, true, () -> power, connected, Link.NONE);
    }

    /** One collector tick with the option on, for a phone whose plain link is {@code link}. */
    private void tick(int power, boolean connected, Link link) {
        advance(ParkedPhoneAudioPolicy.HOLD_INTERVAL_MS);
        guard.tick(PHONE, true, true, () -> power, connected, link);
    }

    private String state() { return guard.snapshot(PHONE).optString("state"); }

    private void advance(long ms) { now[0] += ms; }

    @Test public void parkRefusesCallAudioAndDropsMediaThenPowerOnRestoresBoth() {
        platform.mediaConnected = true;
        tick(true, 0, true);
        assertFalse(platform.callAudioAllowed);
        assertFalse(platform.mediaConnected);
        assertEquals(1, platform.mediaDisconnects);
        assertTrue(store.records.containsKey(PHONE));
        assertEquals("blocked", guard.snapshot(PHONE).optString("state"));
        assertTrue(guard.snapshot(PHONE).optBoolean("callAudioRefused"));

        tick(true, 1, true);
        assertTrue(platform.callAudioAllowed);
        assertTrue(platform.mediaConnected);
        assertTrue(store.records.isEmpty());
        assertEquals("restored", guard.snapshot(PHONE).optString("state"));
        assertTrue(platform.released);
    }

    @Test public void recordIsWrittenBeforeTheChange() {
        platform.onSetAllowed = allowed -> {
            if (!allowed) assertTrue("record must exist first", store.records.containsKey(PHONE));
        };
        tick(true, 0, true);
        assertFalse(platform.callAudioAllowed);
    }

    @Test public void unsavableRecordChangesNothing() {
        store.failSaves = true;
        tick(true, 0, true);
        assertTrue(platform.callAudioAllowed);
        assertEquals(0, platform.setCalls);
        assertEquals("failed", guard.snapshot(PHONE).optString("state"));
    }

    @Test public void crashWhileParkedRestoresOnTheNextProcessAndKeepsTheOriginalPrior() {
        tick(true, 0, true);
        assertFalse(platform.callAudioAllowed);
        // New process: in-memory state is gone, the persisted record is not.
        guard = newGuard();
        // Parked again: re-apply must not overwrite the prior with the refused value.
        tick(true, 0, true);
        assertEquals(Boolean.TRUE, store.records.get(PHONE).priorAllowed);
        guard = newGuard();
        assertTrue(guard.restoreAll(address -> false));
        assertTrue(platform.callAudioAllowed);
        assertTrue(store.records.isEmpty());
    }

    @Test public void restoreReturnsAPriorRefusalUnchanged() {
        platform.callAudioAllowed = false;
        tick(true, 0, true);
        tick(true, 1, true);
        assertFalse(platform.callAudioAllowed);
        assertTrue(store.records.isEmpty());
    }

    @Test public void permissionRefusalMarksUnsupportedAndLeavesNoRecord() {
        platform.setFailure = new SecurityException("privileged");
        tick(true, 0, true);
        assertTrue(platform.callAudioAllowed);
        assertTrue(store.records.isEmpty());
        assertEquals("unsupported", guard.snapshot(PHONE).optString("state"));
        int calls = platform.setCalls;
        advance(ParkedPhoneAudioPolicy.RETRY_INTERVAL_MS);
        tick(true, 0, true);
        assertEquals("no retry this park", calls, platform.setCalls);
    }

    @Test public void transientFailureKeepsTheRecordAndRetriesUpToTheBudget() {
        platform.setFailure = new IllegalStateException("binder");
        tick(true, 0, true);
        assertTrue(store.records.containsKey(PHONE));
        advance(ParkedPhoneAudioPolicy.RETRY_INTERVAL_MS);
        tick(true, 0, true);
        int calls = platform.setCalls;
        assertEquals(ParkedPhoneAudioPolicy.MAX_APPLY_FAILURES, calls);
        advance(ParkedPhoneAudioPolicy.RETRY_INTERVAL_MS);
        tick(true, 0, true);
        assertEquals(calls, platform.setCalls);
        // Power-on still restores the record.
        platform.setFailure = null;
        tick(true, 1, true);
        assertTrue(store.records.isEmpty());
        assertTrue(platform.callAudioAllowed);
    }

    @Test public void ignoredRequestIsReportedAndNeedsNoRestore() {
        platform.ignoreSet = true;
        tick(true, 0, true);
        assertTrue(platform.callAudioAllowed);
        assertTrue(store.records.isEmpty());
        assertEquals("call_audio_not_honoured", guard.snapshot(PHONE).optString("detail"));
    }

    @Test public void reconnectedPhoneIsRefusedAgain() {
        tick(true, 0, true);
        tick(true, 0, false);
        // A new HFP state machine comes back with audio allowed.
        platform.callAudioAllowed = true;
        tick(true, 0, true);
        assertFalse(platform.callAudioAllowed);
    }

    @Test public void mediaThatKeepsComingBackIsLeftAloneAfterTheBudget() {
        platform.mediaConnected = true;
        tick(true, 0, true);
        for (int i = 0; i < 5; i++) {
            platform.mediaConnected = true;
            advance(ParkedPhoneAudioPolicy.MAINTAIN_INTERVAL_MS);
            tick(true, 0, true);
        }
        assertEquals(ParkedPhoneAudioPolicy.MAX_MEDIA_DISCONNECTS, platform.mediaDisconnects);
        assertEquals("media_keeps_reconnecting", guard.snapshot(PHONE).optString("detail"));
    }

    @Test public void mediaPermissionRefusalDoesNotReconnectMediaAtRestore() {
        platform.mediaConnected = true;
        platform.mediaFailure = new SecurityException("privileged");
        tick(true, 0, true);
        assertFalse(store.records.get(PHONE).mediaDisconnected);
        tick(true, 1, true);
        assertEquals(0, platform.mediaConnects);
    }

    @Test public void transientMediaFailureDoesNotReconnectMediaTheUserDroppedThemselves() {
        platform.mediaConnected = true;
        platform.mediaFailure = new IllegalStateException("busy");
        for (int i = 0; i < ParkedPhoneAudioPolicy.MAX_MEDIA_DISCONNECTS; i++) {
            tick(true, 0, true);
        }
        assertFalse(store.records.get(PHONE).mediaDisconnected);
        platform.mediaConnected = false; // dropped outside OverDrive
        tick(true, 1, true);
        assertEquals(0, platform.mediaConnects);
    }

    @Test public void failedRestoreStaysPendingAndRetries() {
        tick(true, 0, true);
        platform.setFailure = new IllegalStateException("radio");
        tick(true, 1, true);
        assertTrue(store.records.containsKey(PHONE));
        assertEquals("restore_pending", guard.snapshot(PHONE).optString("state"));
        platform.setFailure = null;
        advance(ParkedPhoneAudioPolicy.RETRY_INTERVAL_MS);
        tick(true, 1, true);
        assertTrue(store.records.isEmpty());
        assertTrue(platform.callAudioAllowed);
    }

    @Test public void restoreAllSkipsWhileStillWanted() {
        tick(true, 0, true);
        guard.restoreAll(PHONE::equals);
        assertFalse(platform.callAudioAllowed);
        assertTrue(guard.restoreAll(address -> false));
        assertTrue(platform.callAudioAllowed);
    }

    @Test public void disabledFeatureWithNothingPendingNeverReadsPowerOrBluetooth() {
        AtomicBoolean powerRead = new AtomicBoolean();
        guard.tick(PHONE, false, true, () -> { powerRead.set(true); return 0; }, true, Link.NONE);
        assertFalse(powerRead.get());
        assertEquals(0, platform.calls);
        assertEquals("off", guard.snapshot(PHONE).optString("state"));
    }

    @Test public void queuedTickAfterTheCollectorStopsRestoresInsteadOfApplying() throws Exception {
        tick(true, 0, true);
        AtomicBoolean active = new AtomicBoolean(true);
        active.set(false); // stop() happens after the worker queued its tick
        guard.submit(PHONE, true, active::get, () -> 0, true, Link.HELD);
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertTrue(platform.callAudioAllowed);
        assertTrue(store.records.isEmpty());
    }

    @Test public void asyncRestoreRetriesUntilItSucceeds() throws Exception {
        tick(true, 0, true);
        platform.setFailure = new IllegalStateException("radio");
        guard.restoreAllAsync(address -> false);
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertTrue(store.records.containsKey(PHONE));
        platform.setFailure = null;
        assertTrue(guard.restoreAll(address -> false));
        assertTrue(platform.callAudioAllowed);
    }

    @Test public void heldByThePlainLinkCallsAreSwitchedOffAndComeBackAtPowerOn() {
        platform.calls(1000, true);
        platform.mediaConnected = true;
        platform.onPriority = () -> assertTrue("record must exist first", store.records.containsKey(PHONE));
        tick(0, true, Link.HELD);
        assertEquals(0, platform.callsPriority);
        assertFalse(platform.callsConnected);
        assertFalse(platform.mediaConnected);
        assertEquals("switched_off", state());
        assertEquals("hands-free only goes, its audio is never refused", 0, platform.setCalls);

        platform.carOn = true;
        assertTrue(guard.handBack(PHONE));
        assertEquals("BYD keeps more than on and off here", 1000, platform.callsPriority);
        assertTrue(platform.callsConnected);
        assertTrue(platform.mediaConnected);
        assertTrue(store.records.isEmpty());
        assertEquals("restored", state());
    }

    @Test public void switchedOffCallsStayOffWhileThePhoneIsAwayAndGoAgainIfTheyReturn() {
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        int writes = platform.priorityWrites;
        for (int i = 0; i < 5; i++) tick(0, false, Link.AWAY);
        tick(0, true, Link.AWAY);
        assertEquals("nothing to do while it is away", writes, platform.priorityWrites);
        assertEquals(0, platform.callsPriority);

        // Back, and something on the car switched its hands-free on again.
        platform.calls(100, true);
        platform.mediaConnected = true;
        tick(0, true, Link.HELD);
        assertEquals(0, platform.callsPriority);
        assertFalse(platform.callsConnected);
        assertFalse(platform.mediaConnected);
        assertEquals(1, guard.snapshot(PHONE).optInt("callsReturned"));
    }

    @Test public void phoneKnownToReturnThroughThePlainLinkHasItsCallsOffBeforeItDoes() {
        platform.calls(100, false);
        tick(0, false, Link.AWAY);
        assertEquals("a phone that never held it needs hands-free to find out", 100, platform.callsPriority);
        tick(0, false, Link.KNOWN);
        assertEquals(0, platform.callsPriority);
        assertEquals("switched_off", state());
        int reads = platform.priorityReads;
        for (int i = 0; i < 100; i++) tick(0, false, Link.KNOWN);
        assertEquals("nothing left to look at while it is away", reads, platform.priorityReads);

        tick(0, true, Link.AWAY); // the link is being made
        tick(0, true, Link.HELD);
        assertEquals(0, platform.callsPriority);
        platform.carOn = true;
        assertTrue(guard.handBack(PHONE));
        assertEquals(100, platform.callsPriority);
        assertTrue(platform.callsConnected);
        assertTrue(store.records.isEmpty());
    }

    @Test public void phoneThatIsNotHereLetsTheDriversPhoneGoFirstAtPowerOn() {
        String partner = "AA:BB:CC:DD:EE:00";
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        platform.callsPriority = 100; // the fake car has one switch for both
        guard.tick(partner, true, true, () -> 0, false, Link.KNOWN);
        platform.carOn = true;
        advance(1_000);
        guard.tick(partner, true, true, () -> 2, false, Link.KNOWN);
        assertEquals(0, platform.callRequests);
        assertTrue(guard.handBack(PHONE));
        assertEquals(1, platform.callRequests);
        assertTrue(platform.callsConnected);
        tick(2, true, Link.AWAY);
        advance(ParkedPhoneAudioPolicy.RETRY_INTERVAL_MS);
        guard.tick(partner, true, true, () -> 2, false, Link.AWAY);
        assertEquals("and has nothing left to ask for once it is connected", 1, platform.callRequests);
    }

    @Test public void phoneThatNeverCameBackGetsItsCallsSwitchedOnAtPowerOn() {
        platform.calls(1000, false);
        tick(0, false, Link.KNOWN);
        assertEquals(0, platform.callsPriority);
        platform.carOn = true;
        tick(2, false, Link.KNOWN);
        assertEquals(1000, platform.callsPriority);
        assertTrue(store.records.isEmpty());
    }

    @Test public void knownPhoneThatRefusesTheLinkThisTimeGetsHandsFreeBack() {
        platform.calls(100, false);
        tick(0, false, Link.KNOWN);
        tick(0, true, Link.AWAY);
        tick(0, true, Link.NONE);
        assertEquals(100, platform.callsPriority);
        assertTrue(platform.callsConnected);
    }

    @Test public void withoutThePlainLinkHandsFreeIsBackAtOnceAndMusicAtPowerOn() {
        platform.calls(100, true);
        platform.mediaConnected = true;
        tick(0, true, Link.HELD);
        tick(0, false, Link.NONE);
        assertEquals(100, platform.callsPriority);
        assertTrue("asked for in the same tick, or the gap looks like the phone leaving", platform.callsConnected);
        assertFalse("still parked", platform.mediaConnected);
        // From here on it is an ordinary hands-free link, as without a plain one.
        tick(0, true, Link.NONE);
        assertEquals("blocked", state());
        platform.carOn = true;
        tick(2, true, Link.NONE);
        assertTrue(platform.mediaConnected);
        assertTrue(store.records.isEmpty());
    }

    @Test public void switchTheDriverTurnedOffStaysOff() {
        platform.calls(0, false);
        tick(0, true, Link.HELD);
        assertTrue(store.records.isEmpty());
        platform.carOn = true;
        assertTrue(guard.handBack(PHONE));
        for (int i = 0; i < 10; i++) tick(2, false, Link.AWAY);
        assertEquals(0, platform.callsPriority);
        assertEquals(0, platform.priorityWrites);
        assertEquals("and hands-free is not asked for", 0, platform.callRequests);
    }

    @Test public void crashWithCallsOffRestoresThemInTheNextProcess() {
        platform.calls(1000, true);
        tick(0, true, Link.HELD);
        store.records = AndroidParkedPhoneAudio.decode(AndroidParkedPhoneAudio.encode(store.records));
        guard = newGuard();
        // Still parked: the next process keeps them off and keeps the earlier value.
        tick(0, true, Link.HELD);
        assertEquals(Integer.valueOf(1000), store.records.get(PHONE).callsPriority);
        guard = newGuard();
        platform.carOn = true;
        assertTrue(guard.restoreAll(address -> false));
        assertEquals(1000, platform.callsPriority);
        assertTrue("the car asks for hands-free only when a door opens", platform.callsConnected);
    }

    @Test public void unsavableRecordSwitchesNothingOff() {
        platform.calls(100, true);
        store.failSaves = true;
        tick(0, true, Link.HELD);
        assertEquals(0, platform.priorityWrites);
        assertTrue(platform.callsConnected);
        assertEquals("failed", state());
        assertEquals("record_unavailable:IllegalStateException", guard.snapshot(PHONE).optString("detail"));
    }

    @Test public void refusedSwitchIsUndoneAndGivenUpForThisPark() {
        platform.calls(100, true);
        platform.disconnectFailure = new SecurityException("vehicle permission");
        for (int i = 0; i < 9; i++) tick(0, true, Link.HELD);
        assertEquals(1, platform.callsDisconnects);
        assertEquals(100, platform.callsPriority);
        assertEquals("then hands-free is handled as before", "blocked", state());
        // The next park tries again.
        tick(2, true, Link.AWAY);
        tick(2, true, Link.AWAY);
        platform.disconnectFailure = null;
        tick(0, true, Link.HELD);
        assertEquals("switched_off", state());
    }

    @Test public void bluetoothThatOnlyJustCameOnGetsMoreTries() {
        platform.calls(100, true);
        platform.disconnectFailure = new IllegalStateException("did not bind");
        for (int i = 0; i < 8; i++) tick(0, true, Link.HELD);
        assertEquals("ten seconds apart", 2, platform.callsDisconnects);
        assertEquals("on again between the tries", 100, platform.callsPriority);
        platform.disconnectFailure = null;
        for (int i = 0; i < 4; i++) tick(0, true, Link.HELD);
        assertEquals("switched_off", state());
        assertFalse(platform.callsConnected);
    }

    @Test public void oneFailedCheckDoesNotSwitchCallsOnAgain() {
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        platform.callsConnected = true;
        platform.disconnectFailure = new IllegalStateException("Bluetooth restarting");
        tick(0, true, Link.HELD);
        assertEquals(0, platform.callsPriority);
        assertEquals("switched_off", state());
        assertEquals("calls_disconnect_failed:IllegalStateException", guard.snapshot(PHONE).optString("detail"));
        platform.disconnectFailure = null;
        tick(0, true, Link.HELD);
        assertFalse(platform.callsConnected);
        assertFalse(guard.snapshot(PHONE).has("detail"));
    }

    @Test public void switchThatIsIgnoredIsNotTakenForOff() {
        platform.calls(100, true);
        platform.ignorePriority = true;
        tick(0, true, Link.HELD);
        assertTrue(platform.callsConnected);
        assertEquals("switch_off_failed:IllegalStateException", guard.snapshot(PHONE).optString("detail"));
        assertTrue(store.records.isEmpty());
    }

    @Test public void bluetoothThatIsNotReadyAtPowerOnIsAskedAgainSoon() {
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        platform.carOn = true;
        platform.notReady = true;
        assertFalse("the plain link must stay until calls are on", guard.handBack(PHONE));
        assertEquals("restore_pending", state());
        assertTrue(store.records.containsKey(PHONE));
        platform.notReady = false;
        tick(2, false, Link.AWAY);
        assertEquals(100, platform.callsPriority);
        assertTrue(platform.callsConnected);
        assertTrue(store.records.isEmpty());
    }

    @Test public void valueTheCarWillNotTakeBackEndsAsOn() {
        platform.calls(1000, true);
        tick(0, true, Link.HELD);
        platform.refusedPriority = 1000;
        assertTrue(guard.handBack(PHONE));
        assertEquals(ParkedPhoneAudioGuard.PRIORITY_ON, platform.callsPriority);
    }

    @Test public void unpairedPhoneLeavesNothingToRestore() {
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        platform.unpaired = true;
        assertTrue(guard.restoreAll(address -> false));
        assertTrue(store.records.isEmpty());
        assertEquals(0, platform.callsPriority);
    }

    @Test public void handBackWithNothingSwitchedOffStillAsksForHandsFree() {
        platform.carOn = true;
        assertTrue(guard.handBack(PHONE));
        assertTrue(platform.callsConnected);
    }

    @Test public void handsFreeIsAskedForAFewTimesUntilItIsThere() {
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        platform.carOn = true;
        platform.requestFailure = new IllegalStateException("binder");
        assertTrue(guard.handBack(PHONE));
        assertEquals("restored", state());
        for (int i = 0; i < 20; i++) tick(2, false, Link.AWAY);
        assertEquals(ParkedPhoneAudioGuard.CALL_REQUESTS, platform.callRequests);

        // The next time the second request works, and that ends it.
        tick(0, true, Link.HELD);
        assertTrue(guard.handBack(PHONE));
        platform.requestFailure = null;
        for (int i = 0; i < 20; i++) tick(2, false, Link.AWAY);
        assertTrue(platform.callsConnected);
        assertEquals(ParkedPhoneAudioGuard.CALL_REQUESTS + 2, platform.callRequests);
    }

    @Test public void bluetoothThatGoesOffAgainAfterPowerOnUsesNoRequestUp() {
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        platform.carOn = true;
        platform.otherPhoneTried = true;
        assertTrue(guard.handBack(PHONE));
        platform.notReady = true;
        for (int i = 0; i < 15; i++) tick(2, false, Link.AWAY);
        platform.notReady = false;
        platform.otherPhoneTried = false;
        tick(2, false, Link.AWAY);
        assertTrue(platform.callsConnected);
    }

    @Test public void phoneThatIsAwayAtPowerOnIsAskedForOnlyOnce() {
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        platform.carOn = true;
        platform.requestFailure = new IllegalStateException("page timeout");
        for (int i = 0; i < 20; i++) tick(2, false, Link.AWAY);
        assertEquals(100, platform.callsPriority);
        assertEquals(1, platform.callRequests);
    }

    @Test public void requestThatHadToWaitIsNotUsedUp() {
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        platform.carOn = true;
        platform.otherPhoneTried = true;
        for (int i = 0; i < 8; i++) tick(2, false, Link.AWAY);
        assertFalse(platform.callsConnected);
        platform.otherPhoneTried = false;
        tick(2, false, Link.AWAY);
        assertTrue(platform.callsConnected);

        // But not for the whole drive.
        tick(0, true, Link.HELD);
        platform.otherPhoneTried = true;
        assertTrue(guard.handBack(PHONE));
        advance(ParkedPhoneAudioGuard.CALL_REQUEST_WINDOW_MS);
        tick(2, false, Link.AWAY);
        platform.otherPhoneTried = false;
        for (int i = 0; i < 20; i++) tick(2, false, Link.AWAY);
        assertFalse(platform.callsConnected);
    }

    @Test public void phoneTakenOffTheListIsRestoredWhileAnotherIsStillWanted() {
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        guard.restoreAll(PHONE::equals);
        assertEquals("still looked after", 0, platform.callsPriority);
        assertTrue(guard.restoreAll("11:22:33:44:55:66"::equals));
        assertEquals(100, platform.callsPriority);
        assertTrue(store.records.isEmpty());
    }

    @Test public void restoreWithoutACollectorNeverGivesUpOnCalls() {
        platform.calls(100, true);
        tick(0, true, Link.HELD);
        platform.notReady = true;
        List<Long> delays = new ArrayList<>();
        java.util.ArrayDeque<Runnable> due = new java.util.ArrayDeque<>();
        guard = recorded(delays, due);
        guard.restoreAllAsync(address -> false);
        for (int i = 0; i < 9; i++) due.remove().run();
        assertEquals(java.util.Arrays.asList(0L, 10_000L, 10_000L, 10_000L, 10_000L, 10_000L,
                60_000L, 60_000L, 60_000L, 60_000L), delays);
        platform.notReady = false;
        due.remove().run();
        assertEquals(100, platform.callsPriority);
        assertTrue("done", due.isEmpty());
    }

    @Test public void restoreOfRefusedCallAudioStillStopsAfterSixTries() {
        tick(true, 0, true);
        platform.setFailure = new IllegalStateException("radio");
        java.util.ArrayDeque<Runnable> due = new java.util.ArrayDeque<>();
        guard = recorded(new ArrayList<>(), due);
        guard.restoreAllAsync(address -> false);
        for (int i = 0; i < ParkedPhoneAudioGuard.RESTORE_ATTEMPTS; i++) due.remove().run();
        assertTrue(due.isEmpty());
    }

    private ParkedPhoneAudioGuard recorded(List<Long> delays, java.util.ArrayDeque<Runnable> due) {
        return new ParkedPhoneAudioGuard(platform, store, () -> now[0], log::add,
                (ScheduledExecutorService) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{ScheduledExecutorService.class}, (proxy, method, args) -> {
                            assertEquals("schedule", method.getName());
                            due.add((Runnable) args[0]);
                            delays.add((Long) args[1]);
                            return null;
                        }));
    }

    @Test public void permanentClassification() {
        assertTrue(ParkedPhoneAudioGuard.permanent(new SecurityException()));
        assertTrue(ParkedPhoneAudioGuard.permanent(new RuntimeException(new NoSuchMethodException())));
        assertTrue(ParkedPhoneAudioGuard.permanent(new UnsupportedOperationException()));
        assertFalse(ParkedPhoneAudioGuard.permanent(new IllegalStateException()));
    }

    @Test public void recordsRoundTripAndMalformedPriorMeansAllowed() {
        Map<String, ParkedPhoneAudioGuard.Record> records = new LinkedHashMap<>();
        records.put(PHONE, new ParkedPhoneAudioGuard.Record(false, true));
        records.put("11:22:33:44:55:66", new ParkedPhoneAudioGuard.Record(null, false));
        records.put("22:22:33:44:55:66", new ParkedPhoneAudioGuard.Record(null, true, 1000));
        Map<String, ParkedPhoneAudioGuard.Record> decoded =
                AndroidParkedPhoneAudio.decode(AndroidParkedPhoneAudio.encode(records));
        assertEquals(Boolean.FALSE, decoded.get(PHONE).priorAllowed);
        assertTrue(decoded.get(PHONE).mediaDisconnected);
        assertNull(decoded.get("11:22:33:44:55:66").priorAllowed);
        assertNull(decoded.get("11:22:33:44:55:66").callsPriority);
        assertEquals(Integer.valueOf(1000), decoded.get("22:22:33:44:55:66").callsPriority);
        assertTrue(AndroidParkedPhoneAudio.decode("not json").isEmpty());
        ParkedPhoneAudioGuard.Record odd = AndroidParkedPhoneAudio.decode("{\"" + PHONE + "\":1}").get(PHONE);
        assertNull(odd.priorAllowed);
        assertTrue(odd.mediaDisconnected);
    }

    private static final class FakePlatform implements ParkedPhoneAudioGuard.Platform {
        interface SetHook { void on(boolean allowed); }

        boolean callAudioAllowed = true;
        boolean mediaConnected;
        boolean ignoreSet;
        boolean released;
        int setCalls, mediaDisconnects, mediaConnects, calls;
        Exception setFailure, mediaFailure;
        SetHook onSetAllowed;
        boolean callsConnected, carOn, notReady, ignorePriority, unpaired, otherPhoneTried;
        int callsPriority = -1, priorityReads, priorityWrites, callsDisconnects, callRequests;
        Integer refusedPriority;
        Exception disconnectFailure, requestFailure;
        Runnable onPriority;

        void calls(int priority, boolean connected) {
            callsPriority = priority;
            callsConnected = connected;
        }

        @Override public int callsPriority(String address) {
            priorityReads++;
            if (notReady) throw new IllegalStateException();
            return callsPriority;
        }

        @Override public boolean setCallsPriority(String address, int priority) {
            if (notReady) return false;
            priorityWrites++;
            if (onPriority != null) onPriority.run();
            if (!ignorePriority && (refusedPriority == null || refusedPriority != priority)) callsPriority = priority;
            return true;
        }

        @Override public boolean callsConnected(String address) { return callsConnected; }

        @Override public void disconnectCalls(String address) throws Exception {
            callsDisconnects++;
            if (disconnectFailure != null) throw disconnectFailure;
            callsConnected = false;
        }

        @Override public boolean connectCalls(String address) throws Exception {
            if (otherPhoneTried) return false;
            callRequests++;
            if (requestFailure != null) throw requestFailure;
            return callsConnected = callsPriority != 0;
        }

        @Override public int power() { return carOn ? 2 : 0; }

        @Override public boolean unpaired(String address) { return unpaired; }

        @Override public boolean callAudioAllowed(String address) { calls++; return callAudioAllowed; }

        @Override public void setCallAudioAllowed(String address, boolean allowed) throws Exception {
            calls++;
            setCalls++;
            if (setFailure != null) throw setFailure;
            if (onSetAllowed != null) onSetAllowed.on(allowed);
            if (!ignoreSet) callAudioAllowed = allowed;
        }

        @Override public boolean mediaConnected(String address) { calls++; return mediaConnected; }

        @Override public boolean disconnectMedia(String address) throws Exception {
            calls++;
            mediaDisconnects++;
            if (mediaFailure != null) throw mediaFailure;
            mediaConnected = false;
            return true;
        }

        @Override public boolean connectMedia(String address) {
            calls++;
            mediaConnects++;
            mediaConnected = true;
            return true;
        }

        @Override public void release() { released = true; }
    }

    private static final class FakeStore implements ParkedPhoneAudioGuard.Store {
        Map<String, ParkedPhoneAudioGuard.Record> records = new HashMap<>();
        boolean failSaves;

        @Override public Map<String, ParkedPhoneAudioGuard.Record> load() { return new HashMap<>(records); }

        @Override public boolean save(Map<String, ParkedPhoneAudioGuard.Record> next) {
            if (failSaves) return false;
            records = new HashMap<>(next);
            return true;
        }
    }
}
