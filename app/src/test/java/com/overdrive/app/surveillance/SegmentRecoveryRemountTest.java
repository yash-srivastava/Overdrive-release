package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** A recordings volume that is back gets one recovery pass (the startup passes ran without it). */
public class SegmentRecoveryRemountTest {

    private static final long TEN_MINUTES_MS = 10L * 60 * 1000;
    private static final long TWO_HOURS_MS = 2L * 60 * 60 * 1000;
    private static final String STORAGE_MANAGER =
            "app/src/main/java/com/overdrive/app/storage/StorageManager.java";

    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    /** A {@code .mp4.tmp} and its journal, both last written {@code ageMs} ago. */
    private static File orphan(File dir, String name, long ageMs) throws IOException {
        File tmp = new File(dir, name + ".mp4.tmp");
        Files.write(tmp.toPath(), new byte[]{0, 0, 0, 8, 'f', 'r', 'e', 'e'});
        assertTrue(tmp.setLastModified(System.currentTimeMillis() - ageMs));
        journal(tmp, ageMs);
        return tmp;
    }

    /** Not a readable journal: recovery tries it and gives up. */
    private static void journal(File tmp, long ageMs) throws IOException {
        File jnl = SegmentJournal.fileFor(tmp);
        Files.write(jnl.toPath(), "junk".getBytes(StandardCharsets.US_ASCII));
        assertTrue(jnl.setLastModified(System.currentTimeMillis() - ageMs));
    }

    @Test
    public void remountQueuesOnePassOverThatVolumeAndTheSweepSparesItsOrphansMeanwhile()
            throws IOException {
        File dir = temp.newFolder("sd-recordings");
        File tmp = orphan(dir, "cam_old", TWO_HOURS_MS);
        assertFalse("no pass yet: a journal this old is not pending", SegmentRecovery.isPending(tmp));

        List<Runnable> queued = new ArrayList<>();
        AtomicInteger dirReads = new AtomicInteger();
        Supplier<List<File>> dirs = () -> {
            dirReads.incrementAndGet();
            return Collections.singletonList(dir);
        };
        assertTrue(SegmentRecovery.requestVolumePass("SD card (queued test)", dirs, queued::add, 0));
        try {
            assertTrue("the orphan sweep keeps it while the pass is queued", SegmentRecovery.isPending(tmp));
            // A second edge for this volume runs its pass once more; another volume gets its own.
            assertFalse(SegmentRecovery.requestVolumePass("SD card (queued test)", dirs, queued::add, 0));
            assertTrue(SegmentRecovery.requestVolumePass("USB drive (queued test)",
                    Collections::<File>emptyList, queued::add, 0));
            assertEquals(2, queued.size());
            assertEquals("not read before the pass runs", 0, dirReads.get());
        } finally {
            runAll(queued);
        }
        assertEquals("the pass queued one more for the second edge", 3, queued.size());
        assertEquals("read when each pass runs", 2, dirReads.get());
        assertFalse("attempted by the pass", SegmentRecovery.isPending(tmp));
        assertTrue("kept: the journal could not be rebuilt", tmp.exists());
        // The pass is over: the next remount of that volume gets a pass of its own.
        assertTrue(SegmentRecovery.requestVolumePass("SD card (queued test)",
                Collections::<File>emptyList, Runnable::run, 0));
    }

    @Test
    public void remountWhileThatVolumesPassRunsGetsOneMorePassAfterIt() throws Exception {
        File dir = temp.newFolder("usb-recordings");
        CountDownLatch inPass = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger dirReads = new AtomicInteger();
        // The card drops while the first pass rebuilds, and is back before it ends.
        Supplier<List<File>> dirs = () -> {
            if (dirReads.incrementAndGet() == 1) {
                inPass.countDown();
                await(release);
            }
            return Collections.singletonList(dir);
        };
        List<Thread> passes = Collections.synchronizedList(new ArrayList<Thread>());
        Executor threads = r -> {
            Thread t = new Thread(r, "test-volume-pass");
            passes.add(t);
            t.start();
        };
        assertTrue(SegmentRecovery.requestVolumePass("USB drive (running test)", dirs, threads, 0));
        try {
            assertTrue(inPass.await(5, TimeUnit.SECONDS));
            assertFalse("not alongside the running pass",
                    SegmentRecovery.requestVolumePass("USB drive (running test)", dirs, threads, 0));
            assertEquals(1, passes.size());
        } finally {
            release.countDown();
            // Each pass starts the next one before it ends.
            for (int i = 0; i < passes.size() && i < 5; i++) passes.get(i).join(5_000);
        }
        assertEquals("one more pass after the running one", 2, passes.size());
        for (Thread t : passes) assertFalse(t.isAlive());
        assertEquals("which read the folders again", 2, dirReads.get());
        assertTrue(SegmentRecovery.requestVolumePass("USB drive (running test)",
                Collections::<File>emptyList, Runnable::run, 0));
    }

    @Test
    public void severalRemountsDuringOnePassGiveOneMorePass() throws IOException {
        File dir = temp.newFolder("sd-flapping");
        List<Runnable> queued = new ArrayList<>();
        AtomicInteger dirReads = new AtomicInteger();
        Supplier<List<File>> dirs = () -> {
            dirReads.incrementAndGet();
            return Collections.singletonList(dir);
        };
        assertTrue(SegmentRecovery.requestVolumePass("SD card (flapping test)", dirs, queued::add, 0));
        try {
            for (int i = 0; i < 3; i++) {
                assertFalse(SegmentRecovery.requestVolumePass("SD card (flapping test)", dirs, queued::add, 0));
            }
            assertEquals(1, queued.size());
            run(queued, 0);
            assertEquals("three edges, one more pass", 2, queued.size());
            run(queued, 1);
            assertEquals("and none after it", 2, queued.size());
            assertEquals(2, dirReads.get());
        } finally {
            runAll(queued);
        }
        assertTrue(SegmentRecovery.requestVolumePass("SD card (flapping test)",
                Collections::<File>emptyList, Runnable::run, 0));
    }

    @Test
    public void theSweepKeepsSparingOrphansFromAPassToTheNextOne() throws IOException {
        File other = temp.newFolder("sd-other");
        File tmp = orphan(temp.newFolder("sd-handover"), "cam_old", TWO_HOURS_MS);
        List<Runnable> queued = new ArrayList<>();
        // Neither pass scans the orphan's folder: only the pass marker keeps it pending.
        Supplier<List<File>> dirs = () -> Collections.singletonList(other);
        assertTrue(SegmentRecovery.requestVolumePass("SD card (hand-over test)", dirs, queued::add, 0));
        try {
            assertFalse(SegmentRecovery.requestVolumePass("SD card (hand-over test)", dirs, queued::add, 0));
            run(queued, 0);
            assertEquals(2, queued.size());
            assertTrue("still spared while the next pass is queued", SegmentRecovery.isPending(tmp));
            run(queued, 1);
        } finally {
            runAll(queued);
        }
        assertFalse("back to the journal-age window once both passes ended", SegmentRecovery.isPending(tmp));
    }

    @Test
    public void aPassThatCannotStartLeavesNoMarkerBehind() throws IOException {
        File tmp = orphan(temp.newFolder("sd-no-thread"), "cam_old", TWO_HOURS_MS);
        String sd = "SD card (no-thread test)";
        assertFalse(SegmentRecovery.requestVolumePass(sd, Collections::<File>emptyList,
                r -> { throw new IllegalStateException("no thread"); }, 0));
        assertFalse("no marker after a first pass that could not start", SegmentRecovery.isPending(tmp));
        // The first pass starts; its follow-up finds no thread.
        List<Runnable> queued = new ArrayList<>();
        Executor once = r -> {
            if (!queued.isEmpty()) throw new IllegalStateException("no thread");
            queued.add(r);
        };
        assertTrue(SegmentRecovery.requestVolumePass(sd, Collections::<File>emptyList, once, 0));
        assertFalse(SegmentRecovery.requestVolumePass(sd, Collections::<File>emptyList, once, 0));
        run(queued, 0);
        assertFalse("nor after a follow-up that could not start", SegmentRecovery.isPending(tmp));
        assertTrue(SegmentRecovery.requestVolumePass(sd, Collections::<File>emptyList, Runnable::run, 0));
    }

    @Test
    public void aRemountIsNeverLostBetweenThePassAndItsRerunCheck() throws IOException {
        String recovery = read("app/src/main/java/com/overdrive/app/surveillance/SegmentRecovery.java");
        // A request sets its rerun under the marker lock, and a pass ending takes it under that lock.
        assertTrue(recovery.contains("        synchronized (volumePasses) {\n"
                + "            if (!volumePasses.add(volume)) {\n"
                + "                volumeRerun.add(volume);\n"
                + "                return false;\n"
                + "            }\n"
                + "        }\n"));
        assertTrue(recovery.contains("                synchronized (volumePasses) {\n"
                + "                    again = volumeRerun.remove(volume);\n"
                + "                    if (!again) volumePasses.remove(volume);\n"
                + "                }\n"));
    }

    @Test
    public void remountDuringTheStartupPassesWaitsForThemThenReadsItsFolders() throws Exception {
        File dir = temp.newFolder("sd-surveillance");
        File tmp = orphan(dir, "event_1", TWO_HOURS_MS);
        CountDownLatch inStartupPass = new CountDownLatch(1);
        CountDownLatch releaseStartupPass = new CountDownLatch(1);
        List<File> slowDirs = new AbstractList<File>() {
            @Override
            public File get(int index) {
                inStartupPass.countDown();
                await(releaseStartupPass);
                return null;
            }

            @Override
            public int size() {
                return 1;
            }
        };
        // As CameraDaemon runs them.
        SegmentRecovery.beginStartupPasses();
        Thread startup = new Thread(() -> {
            try {
                SegmentRecovery.recoverOrphans(slowDirs);
            } finally {
                SegmentRecovery.endStartupPasses();
            }
        }, "test-startup-pass");
        startup.start();
        Thread[] pass = new Thread[1];
        AtomicInteger dirReads = new AtomicInteger();
        try {
            assertTrue(inStartupPass.await(5, TimeUnit.SECONDS));
            assertTrue("queued, not skipped, while the startup passes run",
                    SegmentRecovery.requestVolumePass("SD card (startup test)", () -> {
                        dirReads.incrementAndGet();
                        return Collections.singletonList(dir);
                    }, r -> {
                        pass[0] = new Thread(r, "test-volume-pass");
                        pass[0].start();
                    }, 0));
            long deadline = System.currentTimeMillis() + 5_000;
            while (pass[0].getState() != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertEquals("waits for the startup pass", Thread.State.BLOCKED, pass[0].getState());
            assertEquals("its folders are read once it holds the lock", 0, dirReads.get());
            assertTrue("not attempted yet, and spared meanwhile", SegmentRecovery.isPending(tmp));
        } finally {
            releaseStartupPass.countDown();
            startup.join(5_000);
            if (pass[0] != null) pass[0].join(5_000);
        }
        assertFalse(pass[0].isAlive());
        assertEquals(1, dirReads.get());
        assertFalse("attempted once the startup pass ended", SegmentRecovery.isPending(tmp));
    }

    @Test
    public void remountPassLeavesTheLiveSegmentAlone() throws IOException {
        File dir = temp.newFolder("sd-live");
        File live = orphan(dir, "cam_live", TEN_MINUTES_MS);
        File dropped = orphan(dir, "cam_dropped", TEN_MINUTES_MS);
        File dead = orphan(dir, "cam_dead", TEN_MINUTES_MS);
        // The recorder's open journal for the segment it is writing now.
        SegmentJournal open = new SegmentJournal(SegmentJournal.fileFor(live),
                new DataOutputStream(new ByteArrayOutputStream()), false);
        // A live segment whose journal a write error dropped (the file stayed): the muxer still writes.
        assertTrue(dropped.setLastModified(System.currentTimeMillis()));
        try {
            assertTrue(SegmentRecovery.requestVolumePass("SD card (live test)",
                    () -> Collections.singletonList(dir), Runnable::run, 0));
            assertFalse("the dead segment was attempted", SegmentRecovery.isPending(dead));
            assertTrue("the live segment was not attempted", SegmentRecovery.isPending(live));
            assertTrue("nor the one whose journal was dropped", SegmentRecovery.isPending(dropped));
            assertTrue(live.exists());
            assertTrue(SegmentJournal.fileFor(live).exists());
            assertTrue(dropped.exists());
        } finally {
            open.abandon();
        }
    }

    @Test
    public void anOrphanGoneWithItsCardDuringTheAttemptIsTriedAgainLater() throws IOException {
        File dir = temp.newFolder("sd-dropped");
        File kept = orphan(dir, "cam_kept", TEN_MINUTES_MS);
        // Listed, then gone with the card: a dangling link stands for that tmp.
        File gone = new File(dir, "cam_gone.mp4.tmp");
        try {
            Files.createSymbolicLink(gone.toPath(), new File(dir, "missing").toPath());
        } catch (IOException | UnsupportedOperationException e) {
            Assume.assumeNoException(e);
        }
        journal(gone, TEN_MINUTES_MS);
        assertTrue(SegmentRecovery.requestVolumePass("SD card (gone test)",
                () -> Collections.singletonList(dir), Runnable::run, 0));
        assertFalse("a tmp still there is tried once", SegmentRecovery.isPending(kept));
        assertTrue("a tmp gone with its card stays pending", SegmentRecovery.isPending(gone));
    }

    @Test
    public void everyEdgeWhereAVolumeIsBackRequestsOnePassOverItsOwnFolders() throws IOException {
        String sm = read(STORAGE_MANAGER);
        // ensureVolumeMounted (watchdogs, ACC remounts, StorageMountInit), discoverVolumes (media
        // events, refreshes) and the write-fault remount all report through this one edge.
        assertEquals(3, count(sm, "notifyIfVolumeCameOnline(sdBeforeLive, usbBeforeLive, sdPathBefore, usbPathBefore,"));
        String edge = body(sm, "private void notifyIfVolumeCameOnline(");
        assertTrue(edge.contains("if (sdCameOnline || sdMoved) {\n"
                + "                maybeMigrateActiveRecordingToExternal(StorageType.SD_CARD, reason);\n"
                + "                requestInterruptedClipRecovery(StorageType.SD_CARD);\n"));
        assertTrue(edge.contains("if (usbCameOnline || usbMoved) {\n"
                + "                maybeMigrateActiveRecordingToExternal(StorageType.USB, reason);\n"
                + "                requestInterruptedClipRecovery(StorageType.USB);\n"));
        // A volume taking writes again after a fault (no remount needed) is back as well.
        assertTrue(body(sm, "private void retestWriteFault(StorageType type)").contains(
                "maybeMigrateActiveRecordingToExternal(type, \"write-fault-cleared\");\n"
                + "                requestInterruptedClipRecovery(type);\n"));
        assertEquals("three calls and the method", 4, count(sm, "requestInterruptedClipRecovery("));

        // Daemon only; that volume's own folders, laid out as initVolumeDirectories does; none
        // while it is gone or refuses writes.
        assertEquals("private void requestInterruptedClipRecovery(StorageType type) {\n"
                + "        if (!daemonMaintenanceStarted.get()) return;\n"
                + "        boolean sd = type == StorageType.SD_CARD;\n"
                + "        com.overdrive.app.surveillance.SegmentRecovery.requestVolumePass(sd ? \"SD card\" : \"USB drive\", () -> {\n"
                + "            String root = sd ? sdCardPath : usbPath;\n"
                + "            if (!(sd ? sdCardAvailable : usbAvailable) || root == null || isWriteFaulted(type)) {\n"
                + "                return java.util.Collections.<File>emptyList();\n"
                + "            }\n"
                + "            File base = new File(root, \"Overdrive\");\n"
                + "            return java.util.Arrays.asList(new File(base, SURVEILLANCE_SUBDIR),\n"
                + "                    new File(base, PROXIMITY_SUBDIR), new File(base, RECORDINGS_SUBDIR));\n"
                + "        });",
                body(sm, "private void requestInterruptedClipRecovery(StorageType type)"));
        String layout = body(sm, "private File[] initVolumeDirectoriesUnbounded(String volumePath, String label)");
        assertTrue(layout.contains("File base = new File(volumePath, \"Overdrive\");"));
        assertTrue(layout.contains("makeChildDir(base, RECORDINGS_SUBDIR,"));
        assertTrue(layout.contains("makeChildDir(base, SURVEILLANCE_SUBDIR,"));
        assertTrue(layout.contains("makeChildDir(base, PROXIMITY_SUBDIR,"));
        assertEquals(1, count(sm, "SegmentRecovery.requestVolumePass("));
    }

    @Test
    public void startupPassesShareTheLockAndTheOrphanSweepIsUnchanged() throws IOException {
        String daemon = read("app/src/main/java/com/overdrive/app/daemon/CameraDaemon.java");
        assertTrue(daemon.contains("int recovered = com.overdrive.app.surveillance.SegmentRecovery.recoverOrphans(dirs);"));
        String recovery = read("app/src/main/java/com/overdrive/app/surveillance/SegmentRecovery.java");
        assertTrue(recovery.contains("private static int recoverOrphans(File dir) {"));
        // The real request starts its pass on a housekeeping thread, after the settle delay.
        assertTrue(recovery.contains(
                "return requestVolumePass(volume, dirs, r -> com.overdrive.app.daemon.DaemonThreads.start(\n"
                + "                \"ClipRecoveryRemount\", com.overdrive.app.daemon.DaemonThreads.Work.HOUSEKEEPING, r),\n"
                + "                VOLUME_PASS_SETTLE_MS);"));

        String sweep = body(read(STORAGE_MANAGER), "private void sweepOrphanTempFiles()");
        assertTrue(sweep.contains("final long graceMs = 10 * 60 * 1000L;"));
        assertTrue(sweep.contains("if (com.overdrive.app.surveillance.SegmentRecovery.isPending(f)) continue;"));
        assertFalse(sweep.contains("requestVolumePass"));
        assertFalse(sweep.contains("requestInterruptedClipRecovery"));
    }

    /** Runs queued pass {@code i}, once. */
    private static void run(List<Runnable> queued, int i) {
        queued.set(i, () -> { }).run();
    }

    /** Runs what is still queued, passes queued meanwhile included (at most 5: one that keeps queuing fails). */
    private static void runAll(List<Runnable> queued) {
        for (int i = 0; i < queued.size() && i < 5; i++) run(queued, i);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) fail("latch timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** From {@code signature} to the first line that closes a member (4-space indent). */
    private static String body(String src, String signature) {
        int start = src.indexOf(signature);
        assertTrue("missing " + signature, start >= 0);
        int end = src.indexOf("\n    }\n", start);
        assertTrue(end > start);
        return src.substring(start, end);
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String read(String relative) throws IOException {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
