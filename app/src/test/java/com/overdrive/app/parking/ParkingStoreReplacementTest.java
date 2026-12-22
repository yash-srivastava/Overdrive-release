package com.overdrive.app.parking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.storage.H2StoreSalvage;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A parking store file that no longer opens is replaced, wherever it is opened, and the sessions it forgot
 * keep their stills: a folder without a row goes once its session was deleted or is past retention.
 */
public class ParkingStoreReplacementTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final long DAY = 86_400_000L;

    private static String url(File dir) {
        return "jdbc:h2:file:" + new File(dir, "parking").getAbsolutePath()
                + ";FILE_LOCK=FS;TRACE_LEVEL_FILE=0;DB_CLOSE_ON_EXIT=FALSE";
    }

    /** Both header copies gone: H2 answers 90030 "File corrupted while reading record". */
    private static void destroyHeader(File dir) throws Exception {
        try (RandomAccessFile f = new RandomAccessFile(new File(dir, "parking.mv.db"), "rw")) {
            f.write(new byte[8192]);
        }
    }

    private static File folder(File base, String id) throws Exception {
        File d = new File(base, id);
        assertTrue(d.mkdirs());
        Files.write(new File(d, "arrived_front.jpg").toPath(), new byte[] {1, 2, 3});
        return d;
    }

    private static ParkingSession closed(String id, long startedMs) {
        ParkingSession s = ParkingStoreTest.session(id, startedMs);
        s.endedMs = startedMs + 3_600_000L;
        return s;
    }

    private static ParkingController started(ParkingControllerLifecycleTest.FakeSource source,
                                             ParkingControllerLifecycleTest.FakeEnv env, String url) throws Exception {
        ParkingController c = new ParkingController(source, env, () -> new ParkingStore(url));
        source.set("enabled", true);
        c.attach();
        long until = System.currentTimeMillis() + 3000;
        while (!c.isStarted() && System.currentTimeMillis() < until) Thread.sleep(10);
        assertTrue(c.isStarted());
        return c;
    }

    @Test
    public void aStoreFileThatNoLongerOpensIsReplaced() throws Exception {
        File dir = temp.newFolder("db");
        ParkingStore seed = new ParkingStore(url(dir));
        assertTrue(seed.open());
        assertTrue(seed.insertSession(closed("park_20231110_090000", 1_699_606_800_000L)));
        seed.close();
        destroyHeader(dir);

        ParkingStore st = new ParkingStore(url(dir));
        assertTrue(st.open());
        assertTrue(st.insertSession(closed("park_20231111_090000", 1_699_693_200_000L)));
        assertNotNull(st.getSession("park_20231111_090000"));
        st.close();
    }

    @Test
    public void foldersWhoseRowsWentWithTheStoreAreKeptUntilRetention() throws Exception {
        File dir = temp.newFolder("db");
        File base = temp.newFolder("assets");
        ParkingControllerLifecycleTest.FakeEnv env = new ParkingControllerLifecycleTest.FakeEnv(base);
        ParkingSession recent = closed("park_20231110_090000", env.now - 4 * DAY);
        ParkingSession old = closed("park_20220101_090000", env.now - 682 * DAY);
        ParkingStore seed = new ParkingStore(url(dir));
        assertTrue(seed.open());
        assertTrue(seed.insertSession(recent));
        assertTrue(seed.insertSession(old));
        seed.close();
        File recentDir = folder(base, recent.sessionId);
        File oldDir = folder(base, old.sessionId);
        destroyHeader(dir);
        // Replaced by another store instance first, not by the controller's own.
        ParkingStore transientStore = new ParkingStore(url(dir));
        assertTrue(transientStore.open());
        transientStore.close();

        ParkingControllerLifecycleTest.FakeSource source = new ParkingControllerLifecycleTest.FakeSource();
        ParkingController c = started(source, env, url(dir));
        try {
            File rowless = folder(base, "park_20231114_080000");

            c.prune();

            assertTrue("its row went with the store; its stills stay", recentDir.exists());
            assertTrue("a folder without a row waits for retention", rowless.exists());
            assertFalse("older than the retention", oldDir.exists());
        } finally {
            c.detach();
        }
    }

    @Test
    public void aDeletedSessionsFolderGoesEvenWhenALateWriteBringsItBack() throws Exception {
        File dir = temp.newFolder("db");
        File base = temp.newFolder("assets");
        ParkingControllerLifecycleTest.FakeEnv env = new ParkingControllerLifecycleTest.FakeEnv(base);
        ParkingControllerLifecycleTest.FakeSource source = new ParkingControllerLifecycleTest.FakeSource();
        ParkingController c = started(source, env, url(dir));
        try {
            ParkingSession s = closed("park_20231112_090000", env.now - 2 * DAY);
            assertTrue(c.store().insertSession(s));
            folder(base, s.sessionId);
            assertTrue(c.deleteSession(s.sessionId));
            File late = folder(base, s.sessionId);

            c.prune();

            assertFalse("the user deleted it", late.exists());
        } finally {
            c.detach();
        }
    }

    private static String[] incidents(File dir) {
        String[] found = dir.list((d, n) -> n.startsWith("parking.corrupt-"));
        return found == null ? new String[0] : found;
    }

    @Test
    public void twoStoresOpeningOneCorruptFileRepairItOnceAndShareIt() throws Exception {
        File dir = temp.newFolder("db");
        ParkingStore seed = new ParkingStore(url(dir));
        assertTrue(seed.open());
        assertTrue(seed.insertSession(closed("park_20231110_090000", 1_699_606_800_000L)));
        seed.close();
        destroyHeader(dir);

        ParkingStore a = new ParkingStore(url(dir));
        ParkingStore b = new ParkingStore(url(dir));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> openA = pool.submit(a::open);
            Future<Boolean> openB = pool.submit(b::open);
            assertTrue(openA.get(60, TimeUnit.SECONDS));
            assertTrue(openB.get(60, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, incidents(dir).length);
        assertTrue(a.insertSession(closed("park_20231111_090000", 1_699_693_200_000L)));
        a.close();
        b.close();
        ParkingStore again = new ParkingStore(url(dir));
        assertTrue(again.open());
        assertNotNull("a write after the repair survives a reopen", again.getSession("park_20231111_090000"));
        again.close();
    }

    @Test
    public void aOneCallStoreNeverRepairsTheFile() throws Exception {
        File dir = temp.newFolder("db");
        ParkingStore seed = new ParkingStore(url(dir));
        assertTrue(seed.open());
        seed.close();
        destroyHeader(dir);

        ParkingStore once = ParkingStore.forOneCall(url(dir));
        assertFalse(once.open());
        once.close();
        assertEquals(0, incidents(dir).length);
    }

    @Test
    public void aOneCallStoreStaysAwayWhileTheFileIsBeingRepaired() throws Exception {
        File dir = temp.newFolder("db");
        ParkingStore seed = new ParkingStore(url(dir));
        assertTrue(seed.open());
        seed.close();
        ReentrantReadWriteLock.WriteLock repair =
                H2StoreSalvage.pathLock(new File(dir, "parking").getAbsolutePath()).writeLock();
        repair.lock();
        try {
            Boolean[] opened = {null};
            Thread request = new Thread(() -> {
                ParkingStore once = ParkingStore.forOneCall(url(dir));
                opened[0] = once.open();
                once.close();
            });
            request.start();
            request.join(5000);
            assertEquals(Boolean.FALSE, opened[0]);
        } finally {
            repair.unlock();
        }
    }

    @Test
    public void oneCallStoresShareTheFile() throws Exception {
        File dir = temp.newFolder("db");
        ParkingStore seed = new ParkingStore(url(dir));
        assertTrue(seed.open());
        seed.close();
        CountDownLatch firstOpen = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        Boolean[] opened = {null, null};
        Thread first = new Thread(() -> {
            ParkingStore once = ParkingStore.forOneCall(url(dir));
            opened[0] = once.open();
            firstOpen.countDown();
            try { secondDone.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            once.close();
        });
        Thread second = new Thread(() -> {
            try { firstOpen.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            ParkingStore once = ParkingStore.forOneCall(url(dir));
            opened[1] = once.open();
            once.close();
            secondDone.countDown();
        });
        first.start();
        second.start();
        first.join(10000);
        second.join(10000);
        assertEquals(Boolean.TRUE, opened[0]);
        assertEquals("a read while another read is open", Boolean.TRUE, opened[1]);
    }

    @Test
    public void aNewSessionNeverReusesADeletedSessionsId() throws Exception {
        File dir = temp.newFolder("db");
        File base = temp.newFolder("assets");
        ParkingControllerLifecycleTest.FakeEnv env = new ParkingControllerLifecycleTest.FakeEnv(base);
        ParkingControllerLifecycleTest.FakeSource source = new ParkingControllerLifecycleTest.FakeSource();
        ParkingController c = started(source, env, url(dir));
        try {
            String id = ParkingController.sessionIdFor(env.now);
            assertTrue(c.store().insertSession(closed(id, env.now - 3_600_000L)));
            assertTrue(c.deleteSession(id));
            ParkingHooks.onAccOff(43);
            long until = System.currentTimeMillis() + 3000;
            while (c.currentSession() == null && System.currentTimeMillis() < until) Thread.sleep(10);
            assertNotNull(c.currentSession());
            assertEquals(id + "_2", c.currentSession().sessionId);
        } finally {
            c.detach();
            ParkingHooks.setListener(null);
        }
    }

    @Test
    public void aNewSessionNeverReusesAFolderThatIsStillThere() throws Exception {
        File dir = temp.newFolder("db");
        File base = temp.newFolder("assets");
        ParkingControllerLifecycleTest.FakeEnv env = new ParkingControllerLifecycleTest.FakeEnv(base);
        ParkingControllerLifecycleTest.FakeSource source = new ParkingControllerLifecycleTest.FakeSource();
        ParkingController c = started(source, env, url(dir));
        try {
            File kept = folder(base, ParkingController.sessionIdFor(env.now));
            ParkingHooks.onAccOff(41);
            long until = System.currentTimeMillis() + 3000;
            while (c.currentSession() == null && System.currentTimeMillis() < until) Thread.sleep(10);
            assertNotNull(c.currentSession());
            assertEquals(ParkingController.sessionIdFor(env.now) + "_2", c.currentSession().sessionId);
            assertTrue(new File(kept, "arrived_front.jpg").exists());
        } finally {
            c.detach();
            ParkingHooks.setListener(null);
        }
    }
}
