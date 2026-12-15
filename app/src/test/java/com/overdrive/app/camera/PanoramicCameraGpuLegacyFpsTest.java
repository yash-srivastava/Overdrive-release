package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.surveillance.HardwareEventRecorderGpu;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

public class PanoramicCameraGpuLegacyFpsTest {
    private static final long WAIT_SECONDS = 5;

    public static final class FakeCamera {
        final List<Integer> requests = Collections.synchronizedList(new ArrayList<>());
        volatile IntConsumer onRate = fps -> {};
        volatile boolean accepted = true;

        public boolean setCameraFps(int fps) {
            requests.add(fps);
            onRate.accept(fps);
            return accepted;
        }
    }

    @Test
    public void halAsksTheTargetWhileNothingRecordsAndNativeAgainForRecording() throws Exception {
        PanoramicCameraGpu pipeline = pipeline();
        FakeCamera camera = new FakeCamera();
        attach(pipeline, camera);
        List<Runnable> queued = new ArrayList<>();
        field("legacyFpsExecutor").set(pipeline, (Executor) queued::add);
        pipeline.setTargetFps(15);
        // The recorder lane draws (the default): even cadence, the HAL at its native rate.
        assertEquals(Integer.valueOf(30), camera.requests.get(camera.requests.size() - 1));
        // The blind spot kept warm on its own: nothing records, so the HAL is asked for the target.
        pipeline.setRecorderLaneEnabled(false);
        call(pipeline, "maybeReapplyHalFps", new Class<?>[] {});
        runAll(queued);
        assertEquals(Integer.valueOf(15), camera.requests.get(camera.requests.size() - 1));
        // Asked once: the next frames don't ask again.
        int asks = camera.requests.size();
        call(pipeline, "maybeReapplyHalFps", new Class<?>[] {});
        runAll(queued);
        assertEquals(asks, camera.requests.size());
        // Recording again: native, so the recording keeps its even grid.
        pipeline.setRecorderLaneEnabled(true);
        field("halReaskAtMs").set(pipeline, 0L);
        call(pipeline, "maybeReapplyHalFps", new Class<?>[] {});
        runAll(queued);
        assertEquals(Integer.valueOf(30), camera.requests.get(camera.requests.size() - 1));
    }

    private static void runAll(List<Runnable> queued) {
        while (!queued.isEmpty()) queued.remove(0).run();
    }

    @Test
    public void busyInitialAndDeferredCallsCoalesceToTheFinalRate() throws Exception {
        PanoramicCameraGpu pipeline = pipeline();
        FakeCamera camera = new FakeCamera();
        attach(pipeline, camera);
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch deferred = new CountDownLatch(1);
        CountDownLatch releaseDeferred = new CountDownLatch(1);
        CountDownLatch last = new CountDownLatch(1);
        camera.onRate = fps -> {
            if (fps == 5) {
                first.countDown();
                await(releaseFirst);
            } else if (fps == 30) {
                deferred.countDown();
                await(releaseDeferred);
            } else if (fps == 7) {
                last.countDown();
            }
        };
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<?> initial = callers.submit(() -> pipeline.setTargetFps(5));
            await(first);
            callers.submit(() -> pipeline.setTargetFps(15)).get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(List.of(30, 5), camera.requests);
            releaseFirst.countDown();
            initial.get(WAIT_SECONDS, TimeUnit.SECONDS);
            await(deferred);
            callers.submit(() -> {
                pipeline.setTargetFps(6);
                pipeline.setTargetFps(7);
            }).get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(List.of(30, 5, 30), camera.requests);
            releaseDeferred.countDown();
            await(last);
            assertEquals(List.of(30, 5, 30, 7), camera.requests);
            assertEquals(7, pipeline.getTargetFps());
        } finally {
            releaseFirst.countDown();
            releaseDeferred.countDown();
            callers.shutdownNow();
        }
    }

    @Test
    public void reentrantDuplicateDoesNotCallHalAgainAndAbaConverges() throws Exception {
        PanoramicCameraGpu pipeline = pipeline();
        FakeCamera camera = new FakeCamera();
        attach(pipeline, camera);
        List<Runnable> queued = new ArrayList<>();
        field("legacyFpsExecutor").set(pipeline, (Executor) queued::add);
        camera.onRate = fps -> {
            pipeline.setTargetFps(5);
            pipeline.setTargetFps(15);
            pipeline.setTargetFps(5);
        };
        pipeline.setTargetFps(5);
        assertTrue(queued.isEmpty());
        assertEquals(List.of(30, 5), camera.requests);
        assertEquals(5, pipeline.getTargetFps());
    }

    @Test
    public void retiredHandleCannotConsumePendingOrReplacementUpdate() throws Exception {
        PanoramicCameraGpu pipeline = pipeline();
        FakeCamera old = new FakeCamera();
        attach(pipeline, old);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        old.onRate = fps -> {
            entered.countDown();
            await(release);
        };
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<?> inFlight = caller.submit(() -> pipeline.setTargetFps(5));
            await(entered);
            pipeline.setTargetFps(15);
            // Exercising the real close path with a host-only camera makes the
            // vendor close unavailable, but must still retire pending FPS work.
            assertFalse((Boolean) call(pipeline, "closeCameraForPath",
                    new Class<?>[] {Object.class}, old));
            assertNull(field("legacyFpsOwner").get(pipeline));
            assertEquals(0, field("halFpsAsked").getInt(pipeline));
            pipeline.setTargetFps(7);
            FakeCamera next = new FakeCamera();
            attach(pipeline, next);
            release.countDown();
            inFlight.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(List.of(30, 5), old.requests);
            assertEquals(List.of(7), next.requests);
            assertEquals(7, field("halFpsAsked").getInt(pipeline));
        } finally {
            release.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    public void openingAppliesTheLatestPendingRevisionBeforeAttach() throws Exception {
        PanoramicCameraGpu pipeline = pipeline();
        FakeCamera camera = new FakeCamera();
        Object owner = beginOpening(pipeline, camera);
        camera.onRate = fps -> {
            if (fps == 30) pipeline.setTargetFps(5);
        };
        applyOpening(pipeline, owner);
        assertEquals(List.of(30), camera.requests);
        applyOpening(pipeline, owner);
        activate(pipeline, owner);
        assertEquals(List.of(30, 5), camera.requests);
    }

    @Test
    public void openingRechecksTheCadenceBeforeAttaching() throws Exception {
        for (boolean initiallyDrawing : new boolean[] {false, true}) {
            for (boolean accepted : new boolean[] {false, true}) {
                checkCadenceFlip(true, initiallyDrawing, accepted, false);
            }
        }
    }

    @Test
    public void liveCadenceFlipReasksWithTheLatestCadence() throws Exception {
        for (boolean initiallyDrawing : new boolean[] {false, true}) {
            for (boolean accepted : new boolean[] {false, true}) {
                checkCadenceFlip(false, initiallyDrawing, accepted, false);
                checkCadenceFlip(false, initiallyDrawing, accepted, true);
            }
        }
    }

    private static void checkCadenceFlip(boolean opening, boolean initiallyDrawing, boolean accepted,
            boolean reaskInFlight) throws Exception {
        PanoramicCameraGpu pipeline = pipeline();
        FakeCamera camera = new FakeCamera();
        List<Runnable> queued = new ArrayList<>();
        field("legacyFpsExecutor").set(pipeline, (Executor) queued::add);
        pipeline.setTargetFps(opening ? 15 : 16);
        pipeline.setRecorderLaneEnabled(initiallyDrawing);
        Object owner = beginOpening(pipeline, camera);
        if (!opening) {
            applyOpening(pipeline, owner);
            activate(pipeline, owner);
            camera.requests.clear();
        }
        camera.accepted = accepted;
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        camera.onRate = fps -> {
            entered.countDown();
            await(release);
        };
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<?> inFlight = caller.submit(() -> {
                if (opening) applyOpening(pipeline, owner);
                else pipeline.setTargetFps(15);
                return null;
            });
            await(entered);
            pipeline.setRecorderLaneEnabled(!initiallyDrawing);
            if (reaskInFlight) call(pipeline, "maybeReapplyHalFps", new Class<?>[] {});
            release.countDown();
            inFlight.get(WAIT_SECONDS, TimeUnit.SECONDS);
            int sent = initiallyDrawing ? 30 : 15;
            int desired = initiallyDrawing ? 15 : 30;
            assertEquals(List.of(sent), camera.requests);
            assertEquals(sent, field("halFpsAsked").getInt(pipeline));
            if (opening) {
                applyOpening(pipeline, owner);
                activate(pipeline, owner);
            } else if (!reaskInFlight) {
                call(pipeline, "maybeReapplyHalFps", new Class<?>[] {});
            }
            runAll(queued);
            assertEquals(List.of(sent, desired), camera.requests);
            // Even a vendor refusal is an attempt and does not cause repeated calls.
            field("halReaskAtMs").setLong(pipeline, 0L);
            call(pipeline, "maybeReapplyHalFps", new Class<?>[] {});
            runAll(queued);
            assertEquals(List.of(sent, desired), camera.requests);
            assertEquals(desired, field("halFpsAsked").getInt(pipeline));
        } finally {
            release.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    public void rejectedOrThrowingVendorCallDoesNotBlockLaterRates() throws Exception {
        PanoramicCameraGpu pipeline = pipeline();
        FakeCamera camera = new FakeCamera();
        attach(pipeline, camera);
        camera.accepted = false;
        pipeline.setTargetFps(5);
        pipeline.setTargetFps(5);
        camera.onRate = fps -> { throw new IllegalStateException("Vendor failure"); };
        pipeline.setTargetFps(15);
        pipeline.setTargetFps(15);
        camera.onRate = fps -> {};
        pipeline.setTargetFps(7);
        assertEquals(List.of(30, 5, 30, 7), camera.requests);
    }

    @Test
    public void aQueuedUpdateCannotRunAgainstAReopenedHandle() throws Exception {
        PanoramicCameraGpu pipeline = pipeline();
        FakeCamera camera = new FakeCamera();
        attach(pipeline, camera);
        List<Runnable> queued = new ArrayList<>();
        field("legacyFpsExecutor").set(pipeline, (Executor) queued::add);
        camera.onRate = fps -> pipeline.setTargetFps(15);
        pipeline.setTargetFps(5);
        assertEquals(1, queued.size());
        call(pipeline, "retireLegacyFpsOwner", new Class<?>[] {Object.class}, camera);
        FakeCamera reopened = new FakeCamera();
        attach(pipeline, reopened);
        queued.get(0).run();
        assertEquals(List.of(30, 5), camera.requests);
        assertEquals(List.of(30), reopened.requests);
        assertEquals(1, queued.size());
    }

    @Test
    public void rejectedExecutorReleasesSlotForTheNextControlUpdate() throws Exception {
        PanoramicCameraGpu pipeline = pipeline();
        FakeCamera camera = new FakeCamera();
        attach(pipeline, camera);
        field("legacyFpsExecutor").set(pipeline, (Executor) task -> {
            throw new RejectedExecutionException("Unavailable worker");
        });
        camera.onRate = fps -> pipeline.setTargetFps(15);
        pipeline.setTargetFps(5);
        assertEquals(15, pipeline.getTargetFps());
        assertEquals(List.of(30, 5), camera.requests);
        pipeline.setTargetFps(15);
        assertEquals(List.of(30, 5, 30), camera.requests);
    }

    @Test
    public void strideTracksTheLatestProfileWhileVendorCallIsBusy() throws Exception {
        PanoramicCameraGpu pipeline = pipeline();
        FakeCamera camera = new FakeCamera();
        attach(pipeline, camera);
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafe.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        HardwareEventRecorderGpu stream = (HardwareEventRecorderGpu) unsafe
            .getMethod("allocateInstance", Class.class)
            .invoke(singleton.get(null), HardwareEventRecorderGpu.class);
        Field fps = HardwareEventRecorderGpu.class.getDeclaredField("fps");
        fps.setAccessible(true);
        fps.setInt(stream, 10);
        pipeline.setStreamingComponents(null, stream);
        pipeline.updateStreamFrameStride();
        assertEquals(1, field("streamFrameStride").getInt(pipeline));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        camera.onRate = rate -> {
            if (rate == 30) {
                entered.countDown();
                await(release);
            }
        };
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<?> inFlight = callers.submit(() -> pipeline.setTargetFps(25));
            await(entered);
            assertEquals(2, field("streamFrameStride").getInt(pipeline));
            callers.submit(() -> pipeline.setTargetFps(5)).get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(1, field("streamFrameStride").getInt(pipeline));
            pipeline.clearStreamingComponents();
            release.countDown();
            inFlight.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(5, pipeline.getTargetFps());
            assertEquals(1, field("streamFrameStride").getInt(pipeline));
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    private static Object beginOpening(PanoramicCameraGpu pipeline, FakeCamera camera)
            throws Exception {
        field("cameraObj").set(pipeline, camera);
        return call(pipeline, "beginLegacyFpsOwner", new Class<?>[] {Object.class}, camera);
    }

    private static void applyOpening(PanoramicCameraGpu pipeline, Object owner) throws Exception {
        call(pipeline, "applyLatestLegacyFps", new Class<?>[] {owner.getClass(), boolean.class,
                boolean.class}, owner, true, false);
    }

    private static void activate(PanoramicCameraGpu pipeline, Object owner) throws Exception {
        call(pipeline, "makeLegacyFpsOwnerLive", new Class<?>[] {owner.getClass()}, owner);
    }

    private static void attach(PanoramicCameraGpu pipeline, FakeCamera camera) throws Exception {
        Object owner = beginOpening(pipeline, camera);
        applyOpening(pipeline, owner);
        activate(pipeline, owner);
    }

    private static PanoramicCameraGpu pipeline() throws Exception {
        PanoramicCameraGpu pipeline = new PanoramicCameraGpu(5120, 960);
        field("EVEN_CADENCE").set(pipeline, true);
        assertTrue(pipeline.isLegacyAvmPath());
        return pipeline;
    }

    private static Field field(String name) throws ReflectiveOperationException {
        Field field = PanoramicCameraGpu.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Object call(PanoramicCameraGpu pipeline, String name, Class<?>[] arguments,
                               Object... values) throws Exception {
        Method method = PanoramicCameraGpu.class.getDeclaredMethod(name, arguments);
        method.setAccessible(true);
        return method.invoke(pipeline, values);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue("Timed out waiting for vendor call", latch.await(WAIT_SECONDS, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
