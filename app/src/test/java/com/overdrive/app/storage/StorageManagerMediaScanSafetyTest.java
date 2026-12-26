package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Regression tests for serialized/bounded MediaScanner indexing in StorageManager. */
public class StorageManagerMediaScanSafetyTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Before
    @After
    public void clearInterruptFlagAndUnboundCalls() {
        Thread.interrupted();
        StorageManager.resetInProcessIndexForTest();
    }

    @Test
    public void boundedScanCommandDrainsOutputAndKillsHungProcess() {
        FakeProcess ok = FakeProcess.completed("Broadcast completed: result=0\n");
        assertTrue(StorageManager.runBoundedScanCommand(cmd -> ok, new String[]{"am"}, 1_000L, "ok"));
        assertFalse(ok.destroyed);

        FakeProcess hung = FakeProcess.hung();
        long t0 = System.currentTimeMillis();
        assertFalse(StorageManager.runBoundedScanCommand(cmd -> hung, new String[]{"am"}, 100L, "hung"));
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue(hung.destroyed);
        assertTrue("Expected fast timeout under 2s, was " + elapsed + "ms", elapsed < 2_000L);

        FakeProcess interrupted = FakeProcess.interrupted();
        assertFalse(StorageManager.runBoundedScanCommand(
                cmd -> interrupted, new String[]{"am"}, 1_000L, "int"));
        assertTrue(interrupted.destroyed);
        assertTrue(Thread.currentThread().isInterrupted());
    }

    @Test
    public void boundedScanCommandRejectsNonzeroExit() {
        FakeProcess failed = FakeProcess.completed("", 1);
        assertFalse(StorageManager.runBoundedScanCommand(
                cmd -> failed, new String[]{"content", "insert"}, 1_000L, "failed"));
        assertFalse(failed.destroyed);
    }

    @Test
    public void broadcastFileApi30UsesSingleBoundedAmBroadcastOnly() throws IOException {
        File mp4 = tempFolder.newFile("cam_test.mp4");
        List<List<String>> invocations = new ArrayList<>();

        boolean ok = StorageManager.broadcastFile(
                mp4,
                30,
                cmd -> {
                    invocations.add(Arrays.asList(cmd));
                    return FakeProcess.completed("");
                });

        assertTrue(ok);
        assertEquals(1, invocations.size());
        assertEquals("am", invocations.get(0).get(0));
        assertEquals("broadcast", invocations.get(0).get(1));
        assertTrue(invocations.get(0).contains("android.intent.action.MEDIA_SCANNER_SCAN_FILE"));
    }

    @Test
    public void broadcastFileApi29RunsSerializedBroadcastThenContentInsert() throws IOException {
        File mp4 = tempFolder.newFile("cam_api29.mp4");
        List<List<String>> invocations = new ArrayList<>();
        AtomicInteger inFlight = new AtomicInteger(0);
        AtomicInteger maxInFlight = new AtomicInteger(0);

        boolean ok = StorageManager.broadcastFile(
                mp4,
                29,
                cmd -> {
                    int now = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(now, Math::max);
                    invocations.add(Arrays.asList(cmd));
                    return FakeProcess.onWaitRelease(inFlight);
                });

        assertTrue(ok);
        assertEquals(1, maxInFlight.get());
        assertEquals(2, invocations.size());
        assertEquals("am", invocations.get(0).get(0));
        assertEquals("content", invocations.get(1).get(0));

        // If am broadcast times out, do not spawn content insert.
        invocations.clear();
        boolean timedOut = StorageManager.broadcastFile(
                mp4,
                29,
                cmd -> {
                    invocations.add(Arrays.asList(cmd));
                    return FakeProcess.hung();
                });
        assertFalse(timedOut);
        assertEquals(1, invocations.size());
        assertEquals("am", invocations.get(0).get(0));
    }

    @Test
    public void android10IndexesRemovableClipsOnTheirOwnVolume() {
        String path = "/storage/ABCD-1234/Overdrive/recordings/cam_test.mp4";
        String cardUri = "content://media/abcd-1234/video/media";
        assertEquals(cardUri, InProcessMediaIndex.videoUri(path, 29));
        assertEquals(Arrays.asList("content", "insert", "--uri", cardUri, "--bind", "_data:s:" + path),
                Arrays.asList(StorageManager.videoInsertCommand(path, 29)));
        assertEquals("content://media/01234567-89ab-cdef-0123-456789abcdef/video/media",
                InProcessMediaIndex.videoUri("/storage/01234567-89AB-CDEF-0123-456789ABCDEF/a.mp4", 29));

        String legacy = "content://media/external/video/media";
        assertEquals(legacy, InProcessMediaIndex.videoUri(path, 28));
        assertEquals(legacy, InProcessMediaIndex.videoUri("/storage/emulated/0/Overdrive/a.mp4", 29));
        assertEquals(legacy, InProcessMediaIndex.videoUri("/storage/self/primary/a.mp4", 29));
        assertEquals(legacy, InProcessMediaIndex.videoUri("/storage/not-a-volume/a.mp4", 29));
        assertEquals(legacy, InProcessMediaIndex.videoUri("/storage/ABCD-1234", 29));
        assertEquals(legacy, InProcessMediaIndex.videoUri("/data/local/tmp/a.mp4", 29));
        assertEquals(legacy, StorageManager.videoInsertCommand(path, 28)[3]);
    }

    @Test
    public void inProcessIndexingSpawnsNothing() throws IOException {
        File mp4 = tempFolder.newFile("cam_inproc.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();

        assertTrue(StorageManager.broadcastFile(mp4, 29, recording(spawned), index));

        assertEquals(0, spawned.size());
        assertEquals(Arrays.asList("broadcast " + mp4.getAbsolutePath(), "insert " + mp4.getAbsolutePath()),
                index.calls);
        assertEquals(5_000L, index.broadcastTimeoutMs);
        assertEquals(5_000L, index.insertScanWaitMs);
    }

    @Test
    public void inProcessOnApi30SendsOnlyTheBroadcast() throws IOException {
        File mp4 = tempFolder.newFile("cam_inproc30.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();

        assertTrue(StorageManager.broadcastFile(mp4, 30, recording(spawned), index));

        assertEquals(0, spawned.size());
        assertEquals(Arrays.asList("broadcast " + mp4.getAbsolutePath()), index.calls);
    }

    @Test
    public void inProcessInsertThrowRunsContentInsert() throws IOException {
        File mp4 = tempFolder.newFile("cam_insert_throws.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();
        index.insertFailure = new SecurityException("denied");

        assertTrue(StorageManager.broadcastFile(mp4, 29, recording(spawned), index));

        assertEquals(1, spawned.size());
        assertEquals(shellOnlyCommands(mp4, 29).get(1), spawned.get(0));
    }

    @Test
    public void inProcessBroadcastThrowRunsAmBroadcastThenInsertsInProcess() throws IOException {
        File mp4 = tempFolder.newFile("cam_broadcast_throws.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();
        index.broadcastFailure = new NoSuchMethodException("broadcastIntent");

        assertTrue(StorageManager.broadcastFile(mp4, 29, recording(spawned), index));

        assertEquals(1, spawned.size());
        assertEquals(shellOnlyCommands(mp4, 29).get(0), spawned.get(0));
        assertEquals(Arrays.asList("broadcast " + mp4.getAbsolutePath(), "insert " + mp4.getAbsolutePath()),
                index.calls);
    }

    @Test
    public void bothInProcessCallsThrowingRunTheShellCommandsUnchanged() throws IOException {
        File mp4 = tempFolder.newFile("cam_all_throw.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();
        index.broadcastFailure = new LinkageError("hidden api blocked");
        index.insertFailure = new IllegalStateException("media provider not found");

        assertTrue(StorageManager.broadcastFile(mp4, 29, recording(spawned), index));

        assertEquals(shellOnlyCommands(mp4, 29), spawned);
    }

    @Test
    public void shellFallbackKeepsItsBound() throws IOException {
        File mp4 = tempFolder.newFile("cam_fallback_hangs.mp4");
        FakeIndexer index = new FakeIndexer();
        index.insertFailure = new IllegalStateException("media provider not found");
        List<FakeProcess> started = new ArrayList<>();

        boolean ok = StorageManager.broadcastFile(mp4, 29, cmd -> {
            FakeProcess hung = FakeProcess.hung();
            started.add(hung);
            return hung;
        }, index);

        assertFalse(ok);
        assertEquals(1, started.size());
        assertTrue(started.get(0).destroyed);
    }

    @Test
    public void unfinishedInProcessBroadcastFailsWithoutInsertOrSpawn() throws IOException {
        File mp4 = tempFolder.newFile("cam_broadcast_slow.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();
        index.broadcastFinishes = false;

        assertFalse(StorageManager.broadcastFile(mp4, 29, recording(spawned), index));

        // As when `am broadcast` times out: no insert, nothing spawned.
        assertEquals(0, spawned.size());
        assertEquals(Arrays.asList("broadcast " + mp4.getAbsolutePath()), index.calls);
    }

    @Test
    public void interruptedInProcessBroadcastStopsWithoutSpawning() throws IOException {
        File mp4 = tempFolder.newFile("cam_broadcast_interrupted.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();
        index.broadcastFailure = new InterruptedException("shutdown");

        assertFalse(StorageManager.broadcastFile(mp4, 29, recording(spawned), index));

        assertEquals(0, spawned.size());
        assertTrue(Thread.currentThread().isInterrupted());
    }

    @Test
    public void interruptedInProcessInsertStopsWithoutSpawning() throws IOException {
        File mp4 = tempFolder.newFile("cam_insert_interrupted.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();
        index.insertFailure = new InterruptedException("shutdown");

        assertFalse(StorageManager.broadcastFile(mp4, 29, recording(spawned), index));

        assertEquals(0, spawned.size());
        assertEquals(Arrays.asList("broadcast " + mp4.getAbsolutePath(), "insert " + mp4.getAbsolutePath()),
                index.calls);
        assertTrue(Thread.currentThread().isInterrupted());
    }

    @Test
    public void aCallTheFirmwareLacksRunsAsItsCommandForLaterClips() throws IOException {
        // Android 9: neither binds. Each is tried in-process once, then every clip spawns its command at once.
        File first = tempFolder.newFile("cam_unbound_1.mp4");
        File second = tempFolder.newFile("cam_unbound_2.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();
        index.broadcastFailure = new NoSuchMethodException("IActivityManager.broadcastIntent");
        index.insertFailure = new ClassNotFoundException("android.content.IContentProvider");

        assertTrue(StorageManager.broadcastFile(first, 29, recording(spawned), index));
        assertTrue(StorageManager.broadcastFile(second, 29, recording(spawned), index));

        assertEquals(Arrays.asList("broadcast " + first.getAbsolutePath(), "insert " + first.getAbsolutePath()),
                index.calls);
        List<List<String>> expected = new ArrayList<>(shellOnlyCommands(first, 29));
        expected.addAll(shellOnlyCommands(second, 29));
        assertEquals(expected, spawned);
    }

    @Test
    public void aLackingBroadcastLeavesTheInProcessInsertInUse() throws IOException {
        File first = tempFolder.newFile("cam_unbound_broadcast_1.mp4");
        File second = tempFolder.newFile("cam_unbound_broadcast_2.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();
        index.broadcastFailure = new NoSuchMethodException("IActivityManager.broadcastIntent");

        assertTrue(StorageManager.broadcastFile(first, 29, recording(spawned), index));
        assertTrue(StorageManager.broadcastFile(second, 29, recording(spawned), index));

        assertEquals(Arrays.asList("broadcast " + first.getAbsolutePath(), "insert " + first.getAbsolutePath(),
                "insert " + second.getAbsolutePath()), index.calls);
        assertEquals(Arrays.asList(shellOnlyCommands(first, 29).get(0), shellOnlyCommands(second, 29).get(0)),
                spawned);
    }

    @Test
    public void anyOtherInProcessFailureIsTriedAgainOnTheNextClip() throws IOException {
        File first = tempFolder.newFile("cam_denied_1.mp4");
        File second = tempFolder.newFile("cam_denied_2.mp4");
        List<List<String>> spawned = new ArrayList<>();
        FakeIndexer index = new FakeIndexer();
        index.insertFailure = new java.lang.reflect.InvocationTargetException(new SecurityException("denied"));

        assertTrue(StorageManager.broadcastFile(first, 29, recording(spawned), index));
        assertTrue(StorageManager.broadcastFile(second, 29, recording(spawned), index));

        assertEquals(Arrays.asList("broadcast " + first.getAbsolutePath(), "insert " + first.getAbsolutePath(),
                "broadcast " + second.getAbsolutePath(), "insert " + second.getAbsolutePath()), index.calls);
        assertEquals(Arrays.asList(shellOnlyCommands(first, 29).get(1), shellOnlyCommands(second, 29).get(1)),
                spawned);
    }

    @Test
    public void warningsNameTheExceptionAReflectiveCallThrew() {
        assertEquals("SecurityException: denied", StorageManager.describeThrowable(
                new java.lang.reflect.InvocationTargetException(new SecurityException("denied"))));
        assertEquals("IllegalStateException: media provider not found",
                StorageManager.describeThrowable(new IllegalStateException("media provider not found")));
    }

    @Test
    public void mediaIndexSwitchIsOnByDefaultAndGatesTheInProcessPath() throws IOException {
        // Off the device there is no system property: the saving is on.
        assertEquals("media_index", com.overdrive.app.util.OptSwitch.MEDIA_INDEX);
        assertTrue(com.overdrive.app.util.OptSwitch.on(com.overdrive.app.util.OptSwitch.MEDIA_INDEX));

        // Read once per clip, before its two calls; "0" passes no in-process indexer (shell only).
        String perClip = methodBody(readRepositoryFile(
                "app/src/main/java/com/overdrive/app/storage/StorageManager.java"),
                "private boolean broadcastFile(File file)");
        assertTrue(perClip.contains("OptSwitch.on(com.overdrive.app.util.OptSwitch.MEDIA_INDEX)"));
        assertTrue(perClip.contains("? InProcessMediaIndex.INSTANCE : null"));
    }

    @Test
    public void inProcessInsertCallsAsTheShellPackage() {
        assertEquals("com.android.shell", InProcessMediaIndex.callingPackageFor(2000));
        assertNull(InProcessMediaIndex.callingPackageFor(10_123));
    }

    @Test
    public void scanWaitEndsAsSoonAsTheScanRowIsThere() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        assertTrue(InProcessMediaIndex.scannedWithin(() -> checks.incrementAndGet() >= 3, 5_000L, 5L));
        assertEquals(3, checks.get());

        // Already indexed (e.g. a startup catch-up of a known clip): one check, no wait.
        checks.set(0);
        long t0 = System.nanoTime();
        assertTrue(InProcessMediaIndex.scannedWithin(() -> checks.incrementAndGet() > 0, 5_000L, 1_000L));
        assertEquals(1, checks.get());
        assertTrue(System.nanoTime() - t0 < TimeUnit.MILLISECONDS.toNanos(500));
    }

    @Test
    public void scanWaitGivesUpAtItsBoundSoTheInsertRuns() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        long t0 = System.nanoTime();
        assertFalse(InProcessMediaIndex.scannedWithin(() -> {
            checks.incrementAndGet();
            return false;
        }, 60L, 10L));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertTrue("waited " + elapsedMs + "ms", elapsedMs >= 50L && elapsedMs < 2_000L);
        assertTrue("checks " + checks.get(), checks.get() >= 2);
    }

    @Test
    public void selectStartupMediaScanBatchCapsMissingMarkerAndSortsOldestToNewest()
            throws IOException {
        File recDir = tempFolder.newFolder("recordings");
        File survDir = tempFolder.newFolder("surveillance");
        long now = 1_795_200_000_000L;
        long oneHour = 60L * 60L * 1000L;

        // 5 stale clips older than the 24h missing-marker window
        for (int i = 0; i < 5; i++) {
            File stale = new File(recDir, "stale_" + i + ".mp4");
            assertTrue(stale.createNewFile());
            assertTrue(stale.setLastModified(now - (48L * oneHour) + (i * 1000L)));
        }

        // 70 recent clips split across recordings and surveillance
        for (int i = 0; i < 70; i++) {
            File targetDir = (i % 2 == 0) ? recDir : survDir;
            File recent = new File(targetDir, String.format("clip_%02d.mp4", i));
            assertTrue(recent.createNewFile());
            assertTrue(recent.setLastModified(now - ((70L - i) * 10_000L)));
        }

        List<File> batch = StorageManager.selectStartupMediaScanBatch(
                Arrays.asList(recDir, survDir),
                0L,
                now,
                50,
                24L * oneHour);

        assertEquals(50, batch.size());
        // Picks newest 50 (clip_20..clip_69), ordered oldest-to-newest.
        assertEquals("clip_20.mp4", batch.get(0).getName());
        assertEquals("clip_69.mp4", batch.get(49).getName());
        for (int i = 1; i < batch.size(); i++) {
            assertTrue(batch.get(i - 1).lastModified() <= batch.get(i).lastModified());
        }

        // With an explicit recent watermark, only newer clips are selected.
        long watermark = now - (10L * 10_000L);
        List<File> incremental = StorageManager.selectStartupMediaScanBatch(
                Arrays.asList(recDir, survDir),
                watermark,
                now,
                50,
                24L * oneHour);
        assertEquals(9, incremental.size());
        assertEquals("clip_61.mp4", incremental.get(0).getName());
        assertEquals("clip_69.mp4", incremental.get(8).getName());
    }

    @Test
    public void startupBatchCheckpointsPeriodicallyAndAbortsOnConsecutiveFailures()
            throws IOException {
        File dir = tempFolder.newFolder("batch");
        List<File> files = new ArrayList<>();
        long base = 1_795_200_000_000L;
        for (int i = 0; i < 12; i++) {
            File f = new File(dir, String.format("vid_%02d.mp4", i));
            assertTrue(f.createNewFile());
            assertTrue(f.setLastModified(base + (i * 1_000L)));
            files.add(f);
        }

        List<Long> checkpoints = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger(0);
        int result = StorageManager.broadcastStartupBatch(
                files,
                file -> {
                    int idx = calls.getAndIncrement();
                    return idx != 5 && idx != 6;
                },
                checkpoints::add,
                0L,
                2);

        assertEquals(-1, result);
        // Stopped immediately after 2 consecutive failures at index 5 & 6.
        assertEquals(7, calls.get());
        // Checkpoint recorded at the 5th successful scan (vid_04).
        assertEquals(1, checkpoints.size());
        assertEquals(Long.valueOf(base + 4_000L), checkpoints.get(0));
    }

    @Test
    public void watermarkWriteIsStrictlyMonotonic() throws IOException {
        File marker = new File(tempFolder.getRoot(), "overdrive_last_mediascan");

        assertTrue(StorageManager.writeTimestampMarkerIfNewer(marker, 2_000L));
        assertEquals(2_000L, StorageManager.readTimestampMarker(marker));

        assertFalse(StorageManager.writeTimestampMarkerIfNewer(marker, 1_500L));
        assertEquals(2_000L, StorageManager.readTimestampMarker(marker));

        assertTrue(StorageManager.writeTimestampMarkerIfNewer(marker, 2_500L));
        assertEquals(2_500L, StorageManager.readTimestampMarker(marker));
    }

    private static StorageManager.ScanProcessStarter recording(List<List<String>> spawned) {
        return cmd -> {
            spawned.add(Arrays.asList(cmd));
            return FakeProcess.completed("");
        };
    }

    /** The commands the shell-only path (switch "0") runs for {@code file}. */
    private static List<List<String>> shellOnlyCommands(File file, int sdkInt) {
        List<List<String>> spawned = new ArrayList<>();
        assertTrue(StorageManager.broadcastFile(file, sdkInt, recording(spawned)));
        return spawned;
    }

    private static String methodBody(String source, String signature) {
        int start = source.indexOf(signature);
        if (start < 0) throw new AssertionError("Could not locate " + signature);
        int openingBrace = source.indexOf('{', start);
        int depth = 0;
        for (int i = openingBrace; i < source.length(); i++) {
            char current = source.charAt(i);
            if (current == '{') depth++;
            if (current == '}' && --depth == 0) {
                return source.substring(openingBrace, i + 1);
            }
        }
        throw new AssertionError("Unbalanced method body for " + signature);
    }

    private static String readRepositoryFile(String relativePath) throws IOException {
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

    /** Stands in for the in-process calls; records them in order. */
    private static final class FakeIndexer implements StorageManager.MediaIndexer {
        final List<String> calls = new ArrayList<>();
        long broadcastTimeoutMs = -1L;
        long insertScanWaitMs = -1L;
        boolean broadcastFinishes = true;
        Throwable broadcastFailure;
        Throwable insertFailure;

        @Override
        public boolean scanBroadcast(String path, long timeoutMs) throws Exception {
            calls.add("broadcast " + path);
            broadcastTimeoutMs = timeoutMs;
            raise(broadcastFailure);
            return broadcastFinishes;
        }

        @Override
        public void insertVideo(String path, long scanWaitMs) throws Exception {
            calls.add("insert " + path);
            insertScanWaitMs = scanWaitMs;
            raise(insertFailure);
        }

        private static void raise(Throwable failure) throws Exception {
            if (failure instanceof Exception) throw (Exception) failure;
            if (failure instanceof Error) throw (Error) failure;
        }
    }

    private static final class FakeProcess extends Process {
        private final byte[] stdout;
        private final boolean complete;
        private final boolean interruptOnWait;
        private final AtomicInteger releaseCounter;
        private final int exitCode;
        boolean destroyed;

        private FakeProcess(
                String stdout,
                boolean complete,
                boolean interruptOnWait,
                AtomicInteger releaseCounter,
                int exitCode) {
            this.stdout = stdout.getBytes(StandardCharsets.UTF_8);
            this.complete = complete;
            this.interruptOnWait = interruptOnWait;
            this.releaseCounter = releaseCounter;
            this.exitCode = exitCode;
        }

        static FakeProcess completed(String stdout) {
            return completed(stdout, 0);
        }

        static FakeProcess completed(String stdout, int exitCode) {
            return new FakeProcess(stdout, true, false, null, exitCode);
        }

        static FakeProcess onWaitRelease(AtomicInteger inFlight) {
            return new FakeProcess("", true, false, inFlight, 0);
        }

        static FakeProcess hung() {
            return new FakeProcess("", false, false, null, 0);
        }

        static FakeProcess interrupted() {
            return new FakeProcess("", false, true, null, 0);
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            if (releaseCounter != null) {
                releaseCounter.decrementAndGet();
            }
            if (interruptOnWait) throw new InterruptedException("test interrupt");
            return complete || destroyed;
        }

        @Override
        public int waitFor() throws InterruptedException {
            if (interruptOnWait) throw new InterruptedException("test interrupt");
            return 0;
        }

        @Override
        public int exitValue() {
            if (!complete && !destroyed) throw new IllegalThreadStateException("still running");
            return destroyed ? -1 : exitCode;
        }

        @Override
        public void destroy() {
            destroyed = true;
        }

        @Override
        public Process destroyForcibly() {
            destroyed = true;
            return this;
        }

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(stdout);
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }
    }
}
