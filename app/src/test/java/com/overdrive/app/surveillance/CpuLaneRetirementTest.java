package com.overdrive.app.surveillance;

import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/** Drive the actual lane handoff without starting a camera thread or opening a codec. */
public class CpuLaneRetirementTest {
    private final GpuMosaicRecorder recorder = new GpuMosaicRecorder();
    private final Field lane = field(GpuMosaicRecorder.class, "cpuLane");

    @Test
    public void admissionChecksTheOriginalLaneInsideTheInputFence() throws Exception {
        BooleanSupplier old = installLane();
        assertTrue(old.getAsBoolean());
        retireLane();
        assertFalse(old.getAsBoolean());
        BooleanSupplier current = installLane();

        HardwareEventRecorderGpu encoder = uninitialized(HardwareEventRecorderGpu.class);
        // A live lane reaches the fallback without calling an Android method. A null
        // codec would also return BUSY if the guard were called but its result ignored.
        field(HardwareEventRecorderGpu.class, "encoder").set(encoder, uninitialized(android.media.MediaCodec.class));
        field(HardwareEventRecorderGpu.class, "imageWriter").set(encoder, uninitialized(android.media.ImageWriter.class));
        field(HardwareEventRecorderGpu.class, "writerFailed").setBoolean(encoder, true);
        ReentrantLock lock = new ReentrantLock();
        field(HardwareEventRecorderGpu.class, "cpuInputLock").set(encoder, lock);
        field(HardwareEventRecorderGpu.class, "cpuInputOpen").setBoolean(encoder, true);
        AtomicBoolean checked = new AtomicBoolean();
        HardwareEventRecorderGpu.CpuFrameWriter writer = image -> {
            throw new AssertionError("writer ran");
        };
        int result = encoder.queueCpuFrame(writer, 42L, false, () -> {
            assertTrue(lock.isHeldByCurrentThread());
            checked.set(true);
            return old.getAsBoolean();
        });
        assertTrue(checked.get());
        assertFalse(lock.isLocked());
        assertEquals(HardwareEventRecorderGpu.CPU_FRAME_BUSY, result);
        assertFalse(old.getAsBoolean());
        assertTrue(current.getAsBoolean());
        assertEquals(HardwareEventRecorderGpu.CPU_FRAME_INPUT_FALLBACK,
                encoder.queueCpuFrame(writer, 42L, false, current));
        assertFalse(lock.isLocked());
    }

    // JVM Android stubs throw from constructors, including MediaCodec.BufferInfo.
    private static <T> T uninitialized(Class<T> target) throws ReflectiveOperationException {
        Class<?> type = Class.forName("sun.misc.Unsafe");
        Object unsafe = field(type, "theUnsafe").get(null);
        return target.cast(type.getMethod("allocateInstance", Class.class).invoke(unsafe, target));
    }

    @Test
    public void interruptedCloseStillWaitsForTheActiveInput() throws Exception {
        HardwareEventRecorderGpu encoder = uninitialized(HardwareEventRecorderGpu.class);
        CountDownLatch waiting = new CountDownLatch(1);
        ReentrantLock lock = new ReentrantLock() {
            @Override
            public boolean tryLock(long time, TimeUnit unit) throws InterruptedException {
                if (!Thread.currentThread().isInterrupted()) waiting.countDown();
                return super.tryLock(time, unit);
            }
        };
        field(HardwareEventRecorderGpu.class, "cpuInputLock").set(encoder, lock);
        Field open = field(HardwareEventRecorderGpu.class, "cpuInputOpen");
        open.setBoolean(encoder, true);
        Method close = HardwareEventRecorderGpu.class.getDeclaredMethod("closeCpuInput");
        close.setAccessible(true);
        FutureTask<Boolean> release = new FutureTask<>(() -> {
            Thread.currentThread().interrupt();
            close.invoke(encoder);
            return Thread.currentThread().isInterrupted();
        });
        Thread closer = new Thread(release);
        closer.setDaemon(true);
        lock.lock();
        try {
            closer.start();
            assertTrue(waiting.await(2, TimeUnit.SECONDS));
            assertFalse(release.isDone());
            assertFalse(open.getBoolean(encoder));
        } finally {
            lock.unlock();
        }
        assertTrue(release.get(5, TimeUnit.SECONDS));
        assertFalse(lock.isLocked());
    }

    @Test
    public void lateResultsCannotChangeTheReplacementTimestampOrRequestRecovery() throws Exception {
        BooleanSupplier old = installLane();
        retireLane();
        BooleanSupplier current = installLane();
        Method commit = GpuMosaicRecorder.class.getDeclaredMethod("commitCpuFrame",
                lane.getType(), HardwareEventRecorderGpu.class, int.class, long.class, long.class);
        commit.setAccessible(true);
        assertEquals(true, commit.invoke(recorder, current, null,
                HardwareEventRecorderGpu.CPU_FRAME_QUEUED, 500L, 1L));
        for (int result : new int[]{HardwareEventRecorderGpu.CPU_FRAME_QUEUED,
                HardwareEventRecorderGpu.CPU_FRAME_BUSY, HardwareEventRecorderGpu.CPU_FRAME_NO_BUFFER,
                HardwareEventRecorderGpu.CPU_FRAME_WRITE_FAILED, HardwareEventRecorderGpu.CPU_FRAME_INPUT_FALLBACK,
                HardwareEventRecorderGpu.CPU_FRAME_CODEC_ERROR}) {
            assertEquals(false, commit.invoke(recorder, old, null, result, 100L, Long.MAX_VALUE));
        }
        assertEquals(500L, field(GpuMosaicRecorder.class, "lastSwappedPtsNs").getLong(recorder));
        assertEquals(0, field(GpuMosaicRecorder.class, "cpuCodecErrors").getInt(recorder));
        assertEquals(0, recorder.consecutiveSlowFrames());
        assertFalse(recorder.needsReinit());
        assertEquals(false, commit.invoke(recorder, current, null,
                HardwareEventRecorderGpu.CPU_FRAME_INPUT_FALLBACK, 600L, 1L));
        assertTrue(recorder.needsReinit());
    }

    @Test
    public void onlyTheCurrentLaneCanReportAnUnreadableFrame() throws Exception {
        BooleanSupplier old = installLane();
        retireLane();
        BooleanSupplier current = installLane();
        Object lock = field(GpuMosaicRecorder.class, "cpuLaneLock").get(recorder);
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean held = new AtomicBoolean();
        recorder.setCpuEngineFailureListener(reason -> {
            held.set(Thread.holdsLock(lock));
            calls.incrementAndGet();
        });
        Method fail = GpuMosaicRecorder.class.getDeclaredMethod("failCpuEngine",
                lane.getType(), String.class, String.class);
        fail.setAccessible(true);
        fail.invoke(recorder, old, "unreadable", "old frame");
        assertEquals(0, calls.get());
        assertFalse(field(GpuMosaicRecorder.class, "cpuEngineFailed").getBoolean(recorder));
        fail.invoke(recorder, current, "unreadable", "new frame");
        fail.invoke(recorder, current, "unreadable", "next frame");
        assertEquals(1, calls.get());
        assertFalse(held.get());
    }

    private BooleanSupplier installLane() throws Exception {
        Constructor<?> ctor = lane.getType().getDeclaredConstructor(GpuMosaicRecorder.class);
        ctor.setAccessible(true);
        BooleanSupplier owner = (BooleanSupplier) ctor.newInstance(recorder);
        lane.set(recorder, owner);
        return owner;
    }

    private void retireLane() throws Exception {
        Method stop = GpuMosaicRecorder.class.getDeclaredMethod("stopCpuLane");
        stop.setAccessible(true);
        stop.invoke(recorder);
    }

    private static Field field(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
