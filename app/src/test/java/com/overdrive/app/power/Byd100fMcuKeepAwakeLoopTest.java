package com.overdrive.app.power;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

/** #1911 A/B: MCU keep-awake loop (one wake at start, writes only while due, stops on a reason). */
public class Byd100fMcuKeepAwakeLoopTest {

    private static final int FEATURE = 677470;

    static final class FakeHardware implements Byd100fMcuKeepAwakeLoop.Hardware {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<String> logs = new CopyOnWriteArrayList<>();
        volatile boolean accept = true;

        @Override
        public boolean wakeUpMcu() {
            calls.add("wake");
            return true;
        }

        @Override
        public boolean write(int featureId, int value) {
            calls.add("write:" + featureId + "=" + value);
            return accept;
        }

        @Override
        public void log(String line) {
            logs.add(line);
        }

        int count(String prefix) {
            int n = 0;
            for (String c : calls) if (c.startsWith(prefix)) n++;
            return n;
        }
    }

    static final class FakeConditions implements Byd100fMcuKeepAwakeLoop.Conditions {
        final AtomicReference<String> stop = new AtomicReference<>();
        final AtomicBoolean due = new AtomicBoolean(true);

        @Override
        public String stopReason(long generation) {
            return stop.get();
        }

        @Override
        public boolean writeDue() {
            return due.get();
        }
    }

    private static void waitFor(java.util.function.BooleanSupplier c) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("timed out");
            Thread.sleep(5L);
        }
    }

    @Test
    public void wakesOnceThenWritesTenOnEachTick() throws Exception {
        FakeHardware hw = new FakeHardware();
        FakeConditions cond = new FakeConditions();
        Byd100fMcuKeepAwakeLoop loop = new Byd100fMcuKeepAwakeLoop(hw, cond, null, 10L, 10);
        assertTrue(loop.ensureRunning(1L, FEATURE));
        waitFor(() -> hw.count("write") >= 3);
        loop.stop("test");
        assertEquals("wake", hw.calls.get(0));
        assertEquals(1, hw.count("wake"));
        assertEquals("write:" + FEATURE + "=10", hw.calls.get(1));
        assertFalse(loop.isRunningFor(1L));
    }

    @Test
    public void ensureRunningIsIdempotentForTheSameGenerationAndReplacesAnOlderOne() throws Exception {
        FakeHardware hw = new FakeHardware();
        FakeConditions cond = new FakeConditions();
        Byd100fMcuKeepAwakeLoop loop = new Byd100fMcuKeepAwakeLoop(hw, cond, null, 10L, 10);
        assertTrue(loop.ensureRunning(1L, FEATURE));
        assertFalse(loop.ensureRunning(1L, FEATURE));
        waitFor(() -> hw.count("wake") == 1);
        assertTrue(loop.ensureRunning(2L, FEATURE));
        assertTrue(loop.isRunningFor(2L));
        assertFalse(loop.isRunningFor(1L));
        waitFor(() -> hw.count("wake") == 2);
        loop.stop("test");
    }

    @Test
    public void noWriteWhilePowerLevelIsNotOff() throws Exception {
        FakeHardware hw = new FakeHardware();
        FakeConditions cond = new FakeConditions();
        cond.due.set(false);
        Byd100fMcuKeepAwakeLoop loop = new Byd100fMcuKeepAwakeLoop(hw, cond, null, 5L, 10);
        loop.ensureRunning(1L, FEATURE);
        waitFor(() -> hw.count("wake") == 1);
        Thread.sleep(60L);
        assertEquals(0, hw.count("write"));
        cond.due.set(true);
        waitFor(() -> hw.count("write") >= 1);
        loop.stop("test");
    }

    @Test
    public void stopReasonEndsTheLoopAndCallsTheListenerOnce() throws Exception {
        FakeHardware hw = new FakeHardware();
        FakeConditions cond = new FakeConditions();
        List<String> exits = new CopyOnWriteArrayList<>();
        Byd100fMcuKeepAwakeLoop loop = new Byd100fMcuKeepAwakeLoop(hw, cond,
                (gen, reason) -> exits.add(gen + ":" + reason), 5L, 10);
        loop.ensureRunning(7L, FEATURE);
        waitFor(() -> hw.count("write") >= 1);
        cond.stop.set("opt-in off");
        waitFor(() -> !loop.isRunningFor(7L));
        waitFor(() -> exits.size() == 1);
        int writes = hw.count("write");
        Thread.sleep(40L);
        assertEquals(writes, hw.count("write"));
        assertEquals("[7:opt-in off]", exits.toString());
    }

    @Test
    public void explicitStopDoesNotCallTheListener() throws Exception {
        FakeHardware hw = new FakeHardware();
        FakeConditions cond = new FakeConditions();
        List<String> exits = new CopyOnWriteArrayList<>();
        Byd100fMcuKeepAwakeLoop loop = new Byd100fMcuKeepAwakeLoop(hw, cond,
                (gen, reason) -> exits.add(reason), 5L, 10);
        loop.ensureRunning(3L, FEATURE);
        waitFor(() -> hw.count("write") >= 1);
        loop.stop("parked holds ended");
        waitFor(() -> !loop.isRunningFor(3L));
        Thread.sleep(30L);
        assertTrue(exits.isEmpty());
        assertTrue(hw.logs.toString().contains("MCU keep-awake stopped (parked holds ended)"));
    }

    @Test
    public void rejectedWritesAreLoggedSparingly() throws Exception {
        FakeHardware hw = new FakeHardware();
        hw.accept = false;
        FakeConditions cond = new FakeConditions();
        Byd100fMcuKeepAwakeLoop loop = new Byd100fMcuKeepAwakeLoop(hw, cond, null, 1L, 10);
        loop.ensureRunning(1L, FEATURE);
        waitFor(() -> hw.count("write") >= 30);
        loop.stop("test");
        int rejected = 0;
        for (String l : hw.logs) if (l.contains("write rejected")) rejected++;
        assertTrue("rejected lines " + rejected, rejected >= 1 && rejected <= 2);
    }

    /** On the JVM there is no BYD framework: the id is not found, never guessed. */
    @Test
    public void featureIdIsReadFromTheFrameworkOrNotAtAll() {
        assertNull(Byd100fMcuKeepAwakeLoop.readStaticInt(
                "android.hardware.bydauto.DoesNotExist", "POWER_KEEP_MCU_WAKEUP_SET"));
        assertEquals(Integer.valueOf(Integer.MAX_VALUE),
                Byd100fMcuKeepAwakeLoop.readStaticInt("java.lang.Integer", "MAX_VALUE"));
        assertNull(Byd100fMcuKeepAwakeLoop.readStaticInt("java.lang.Integer", "TYPE"));
        assertEquals("android.hardware.bydauto.BYDAutoFeatureIds$Power",
                Byd100fMcuKeepAwakeLoop.FEATURE_CLASS);
        assertEquals("POWER_KEEP_MCU_WAKEUP_SET", Byd100fMcuKeepAwakeLoop.FEATURE_FIELD);
    }
}
