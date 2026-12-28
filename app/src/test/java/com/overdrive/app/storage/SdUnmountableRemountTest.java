package com.overdrive.app.storage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/** An SD card that vold marked unmountable (its row has no filesystem UUID) gets `sm mount` again. */
public class SdUnmountableRemountTest {

    /** `sm list-volumes all` after blkid failed on the card: the UUID column is empty. */
    private static final List<String> UNREADABLE_CARD = Arrays.asList(
            "public:8,97 unmountable", "private mounted null", "emulated mounted null");

    private static Map<String, String> framework(String id, String klass) {
        Map<String, String> m = new HashMap<>();
        m.put(id, klass);
        return m;
    }

    @Test
    public void unmountableSdRowWithoutUuidIsPicked() {
        assertArrayEquals(new String[]{"public:8,97", "unmountable"},
                StorageManager.pickUuidlessSdVolume(UNREADABLE_CARD, framework("public:8,97", "SD")));
    }

    @Test
    public void rowIsNotClaimedWhenTheFrameworkSaysUsb() {
        assertNull(StorageManager.pickUuidlessSdVolume(UNREADABLE_CARD, framework("public:8,97", "USB")));
    }

    @Test
    public void rowIsNotClaimedWithoutFrameworkInfo() {
        assertNull(StorageManager.pickUuidlessSdVolume(UNREADABLE_CARD, null));
        assertNull(StorageManager.pickUuidlessSdVolume(UNREADABLE_CARD, Collections.<String, String>emptyMap()));
        assertNull(StorageManager.pickUuidlessSdVolume(UNREADABLE_CARD, framework("public:8,97", null)));
    }

    @Test
    public void nullUuidTokenCountsAsNoUuid() {
        assertArrayEquals(new String[]{"public:8,97", "unmounted"},
                StorageManager.pickUuidlessSdVolume(Arrays.asList("public:8,97 unmounted null"),
                        framework("public:8,97", "SD")));
    }

    @Test
    public void rowsWithAUuidAreLeftToTheMainMatcher() {
        assertNull(StorageManager.pickUuidlessSdVolume(Arrays.asList("public:8,97 unmountable 3634-3562"),
                framework("public:8,97", "SD")));
    }

    @Test
    public void busyMountedOrGoneRowsAreNotPicked() {
        for (String state : new String[]{"checking", "mounted", "mounted_ro", "ejecting", "removed", "bad_removal"}) {
            assertNull(state, StorageManager.pickUuidlessSdVolume(Arrays.asList("public:8,97 " + state),
                    framework("public:8,97", "SD")));
        }
    }

    @Test
    public void bareVolumeIdsAreSupported() {
        assertArrayEquals(new String[]{"8:97", "unmountable"},
                StorageManager.pickUuidlessSdVolume(Arrays.asList("8:97 unmountable"), framework("8:97", "SD")));
    }

    @Test
    public void nonPublicAndBlankRowsAreIgnored() {
        assertNull(StorageManager.pickUuidlessSdVolume(Arrays.asList("", "   ", "private unmountable"),
                framework("private", "SD")));
    }

    @Test
    public void frameworkDiskFlagsMapToAClass() {
        assertEquals("SD", StorageManager.frameworkVolumeClass(true, false));
        assertEquals("SD", StorageManager.frameworkVolumeClass(true, true));
        assertEquals("USB", StorageManager.frameworkVolumeClass(false, true));
        assertNull(StorageManager.frameworkVolumeClass(false, false));
    }

    @Test
    public void retriesBackOffFromThirtySecondsToHalfAnHour() {
        assertEquals(0L, StorageManager.uuidlessSdRetryDelayMs(0));
        assertEquals(30_000L, StorageManager.uuidlessSdRetryDelayMs(1));
        assertEquals(60_000L, StorageManager.uuidlessSdRetryDelayMs(2));
        assertEquals(120_000L, StorageManager.uuidlessSdRetryDelayMs(3));
        assertEquals(960_000L, StorageManager.uuidlessSdRetryDelayMs(6));
        assertEquals(30 * 60_000L, StorageManager.uuidlessSdRetryDelayMs(7));
        assertEquals(30 * 60_000L, StorageManager.uuidlessSdRetryDelayMs(Integer.MAX_VALUE));
    }

    @Test
    public void listingRowGivesStateAndUuid() {
        List<String> mounted = Arrays.asList("public:8,97 mounted 3634-3562", "private mounted null");
        assertArrayEquals(new String[]{"mounted", "3634-3562"}, StorageManager.smVolumeRow(mounted, "public:8,97"));
        assertArrayEquals(new String[]{"unmountable", ""}, StorageManager.smVolumeRow(UNREADABLE_CARD, "public:8,97"));
        assertNull(StorageManager.smVolumeRow(mounted, "public:8,1"));
    }

    @Test
    public void uuidTokens() {
        assertTrue(StorageManager.hasFsUuid("3634-3562"));
        assertFalse(StorageManager.hasFsUuid(""));
        assertFalse(StorageManager.hasFsUuid("null"));
        assertFalse(StorageManager.hasFsUuid(null));
    }

    @Test
    public void watchdogSaysAnUnreadableCardIsInTheReader() {
        String unreadable = StorageManager.sdAbsentWatchdogMessage(5, "public:8,97");
        assertTrue(unreadable, unreadable.contains("public:8,97"));
        assertFalse(unreadable, unreadable.contains("not on the bus"));
        String gone = StorageManager.sdAbsentWatchdogMessage(5, null);
        assertTrue(gone, gone.contains("not on the bus (attempt #5)"));
    }

    @Test
    public void retryStateBacksOffAfterEachFailure() {
        StorageManager.UnreadableSdRetry retry = new StorageManager.UnreadableSdRetry();
        assertTrue(retry.mayTry(1_000L));
        assertEquals(1, retry.startTry());
        assertEquals(30_000L, retry.onFailure(1_000L));
        assertFalse(retry.mayTry(30_999L));
        assertTrue(retry.mayTry(31_000L));
        assertEquals(2, retry.startTry());
        assertEquals(60_000L, retry.onFailure(31_000L));
        assertFalse(retry.mayTry(90_999L));
    }

    @Test
    public void tryNowRequestOverridesTheBackOffOnce() {
        StorageManager.UnreadableSdRetry retry = new StorageManager.UnreadableSdRetry();
        retry.startTry();
        retry.onFailure(0L);
        assertFalse(retry.mayTry(1_000L));
        retry.requestNow();
        assertTrue(retry.mayTry(1_000L));
        retry.startTry();
        assertFalse(retry.mayTry(1_000L));
    }

    @Test
    public void requestMadeDuringARunningTrySurvivesItsFailure() {
        StorageManager.UnreadableSdRetry retry = new StorageManager.UnreadableSdRetry();
        retry.startTry();          // a watchdog try is running
        retry.requestNow();        // ACC ON arrives meanwhile
        retry.onFailure(0L);       // the running try fails
        assertTrue(retry.mayTry(1_000L));
    }

    @Test
    public void noSdCandidateQuietsTheFrameworkQueryForAMinute() {
        StorageManager.UnreadableSdRetry retry = new StorageManager.UnreadableSdRetry();
        retry.onNoCandidate(0L);
        assertFalse(retry.mayTry(59_999L));
        assertTrue(retry.mayTry(60_000L));
        retry.onNoCandidate(60_000L);
        retry.requestNow();
        assertTrue(retry.mayTry(60_001L));
    }

    @Test
    public void noSdCandidateAlsoEndsAPendingTryNowRequest() {
        StorageManager.UnreadableSdRetry retry = new StorageManager.UnreadableSdRetry();
        retry.requestNow();
        retry.onNoCandidate(0L);
        assertFalse(retry.mayTry(1_000L));
    }

    @Test
    public void resetStartsTheScheduleOver() {
        StorageManager.UnreadableSdRetry retry = new StorageManager.UnreadableSdRetry();
        for (int i = 0; i < 7; i++) {
            retry.startTry();
            retry.onFailure(0L);
        }
        assertFalse(retry.mayTry(60_000L));
        retry.reset();
        assertTrue(retry.mayTry(0L));
        assertEquals(1, retry.startTry());
        assertEquals(30_000L, retry.onFailure(0L));
    }

    @Test
    public void readBackAcceptsAMountedOrCheckingVolumeWithAUuid() {
        assertEquals(StorageManager.MountReadBack.MOUNTED,
                StorageManager.mountReadBack(new String[]{"mounted", "3634-3562"}, true, false, false));
        assertEquals(StorageManager.MountReadBack.MOUNTED,
                StorageManager.mountReadBack(new String[]{"checking", "3634-3562"}, true, true, false));
    }

    @Test
    public void readBackWaitsWhileVoldHasNotAnsweredYet() {
        assertEquals(StorageManager.MountReadBack.PENDING, StorageManager.mountReadBack(null, false, false, true));
        assertEquals(StorageManager.MountReadBack.PENDING,
                StorageManager.mountReadBack(new String[]{"checking", ""}, true, true, false));
        assertEquals(StorageManager.MountReadBack.PENDING,
                StorageManager.mountReadBack(new String[]{"unmounted", ""}, true, false, true));
        // The row still shows the state it was picked in: not proof that vold failed again.
        assertEquals(StorageManager.MountReadBack.PENDING,
                StorageManager.mountReadBack(new String[]{"unmountable", ""}, true, false, false));
    }

    @Test
    public void readBackFailsWhenACompleteListingNoLongerHasTheVolume() {
        assertEquals(StorageManager.MountReadBack.FAILED, StorageManager.mountReadBack(null, true, false, false));
    }

    @Test
    public void readBackFailsOnceUnmountableIsConfirmed() {
        assertEquals(StorageManager.MountReadBack.FAILED,
                StorageManager.mountReadBack(new String[]{"unmountable", ""}, true, true, false));
        assertEquals(StorageManager.MountReadBack.FAILED,
                StorageManager.mountReadBack(new String[]{"unmountable", ""}, true, false, true));
    }

    @Test
    public void onlyBackgroundCallersRetryAnUnreadableCard() throws Exception {
        String sm = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        assertTrue(sm.contains("} else if (ensureSdCardMounted(true, true)) {"));          // watchdog
        assertTrue(sm.contains("? ensureSdCardMounted(true, true) : ensureUsbMounted(true);"));  // remountInBackground
        assertTrue(read("app/src/main/java/com/overdrive/app/daemon/CameraDaemon.java")
                .contains("if (storage.ensureSdCardMounted(true, true)) {"));            // ACC OFF worker
        // Clip starts must not wait for vold to re-read a card.
        assertFalse(read("app/src/main/java/com/overdrive/app/proximity/ProximityRecordingHandler.java")
                .contains("ensureSdCardMounted(true, true)"));
        assertFalse(read("app/src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java")
                .contains("ensureSdCardMounted(true, true)"));
    }

    @Test
    public void onDemandWaitStopsWhenABackgroundRetryStarts() throws Exception {
        java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        java.util.concurrent.atomic.AtomicBoolean retryRunning = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            lock.lock();
            held.countDown();
            try { release.await(); } catch (InterruptedException ignored) { }
            lock.unlock();
        });
        holder.start();
        held.await();
        new Thread(() -> {
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            retryRunning.set(true);  // the lock holder starts a retry mid-wait
        }).start();
        long t0 = System.nanoTime();
        int outcome = StorageManager.lockUnlessSdRetryStarts(lock, retryRunning::get, 10_000L, 50L);
        long waitedMs = (System.nanoTime() - t0) / 1_000_000L;
        release.countDown();
        holder.join();
        assertEquals(StorageManager.LOCK_SKIPPED_FOR_RETRY, outcome);
        assertTrue("waited " + waitedMs + " ms", waitedMs >= 250 && waitedMs < 2_000);
        assertFalse(lock.isHeldByCurrentThread());
    }

    @Test
    public void onDemandWaitAcquiresAFreeLockAndTimesOutLikeBefore() throws Exception {
        java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        assertEquals(StorageManager.LOCK_ACQUIRED, StorageManager.lockUnlessSdRetryStarts(lock, () -> false, 1_000L, 50L));
        assertTrue(lock.isHeldByCurrentThread());
        lock.unlock();
        assertEquals(StorageManager.LOCK_SKIPPED_FOR_RETRY,
                StorageManager.lockUnlessSdRetryStarts(lock, () -> true, 1_000L, 50L));
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            lock.lock();
            held.countDown();
            try { release.await(); } catch (InterruptedException ignored) { }
            lock.unlock();
        });
        holder.start();
        held.await();
        long t0 = System.nanoTime();
        int outcome = StorageManager.lockUnlessSdRetryStarts(lock, () -> false, 300L, 50L);
        long waitedMs = (System.nanoTime() - t0) / 1_000_000L;
        release.countDown();
        holder.join();
        assertEquals(StorageManager.LOCK_TIMED_OUT, outcome);
        assertTrue("waited " + waitedMs + " ms", waitedMs >= 290);
    }

    @Test
    public void onlySmOwnRefusalSkipsTheReadBack() {
        assertTrue(StorageManager.smRefusedMount(1));
        assertFalse(StorageManager.smRefusedMount(0));
        assertFalse(StorageManager.smRefusedMount(-1));   // our drain timeout: vold may still be at it
        assertFalse(StorageManager.smRefusedMount(137));  // killed by a signal
    }

    @Test
    public void wrapperUsesTheSlicedWaitOnlyForOnDemandSdPasses() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        assertTrue(src.contains("if (\"SD\".equals(targetClass) && !retryUnreadableSd) {"));
        assertTrue(src.contains("lockUnlessSdRetryStarts(mountLock, () -> unreadableSdRetryRunning,"));
    }

    @Test
    public void accOnAsksForAnImmediateTry() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        int accOn = src.indexOf("public boolean remountExternalOnAccOn()");
        int request = src.indexOf("unreadableSdRetry.requestNow();", accOn);
        int mount = src.indexOf("boolean sdOk = ensureSdCardMounted(true, true);", accOn);
        assertTrue(accOn > 0 && request > accOn && mount > request);
    }

    /** #2551: a mounted card can refuse every write; ACC ON finds out before the drive's first clip. */
    @Test
    public void accOnWriteTestsAMountedVolumeBeforeCallingItRemounted() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        int accOn = src.indexOf("public boolean remountExternalOnAccOn()");
        String[][] volumes = {
                {"boolean sdOk = ensureSdCardMounted(true, true);", "reportWriteFault(sdCardRecordingsDir, false)",
                        "ACC ON: SD card remounted ("},
                {"boolean usbOk = ensureUsbMounted(true);", "reportWriteFault(usbRecordingsDir, false)",
                        "ACC ON: USB drive remounted ("}};
        for (String[] v : volumes) {
            int mount = src.indexOf(v[0], accOn);
            int test = src.indexOf("} else if (!" + v[1] + ") {", mount);
            int remounted = src.indexOf(v[2], mount);
            assertTrue(v[1], accOn > 0 && mount > accOn && test > mount && remounted > test);
        }
    }

    @Test
    public void sdComingOnlineByAnyPathResetsTheRetry() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        int hook = src.indexOf("private void notifyIfVolumeCameOnline(");
        int reset = src.indexOf("unreadableSdRetry.reset();", hook);
        assertTrue(hook > 0 && reset > hook && reset < src.indexOf("notifyRecordingsIndexOfStorageChange", hook));
    }

    @Test
    public void watchdogUsesTheMessageHelper() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        assertTrue(src.contains("logWarn(sdAbsentWatchdogMessage(sdWatchdogConsecutiveFailures, sdUnreadableVolumeId));"));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
