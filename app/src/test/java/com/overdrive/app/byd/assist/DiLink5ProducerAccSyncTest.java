package com.overdrive.app.byd.assist;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * Behavioral and wiring tests for daemon-to-app authoritative ACC synchronization on DiLink 5.
 */
public class DiLink5ProducerAccSyncTest {

    /**
     * In-memory model of the app-process DiLink 5 producer + assist-off applier cycle tracker,
     * mirroring {@code BydDataCollector.setAccState} and {@code DiLink5AssistOffApplier}.
     */
    private static final class FakeProducer implements DiLink5ProducerAccSync.ProducerSink {
        boolean active = false;
        boolean accOn = true; // matches BydDataCollector's cold default
        long cycleGeneration = 0L;
        long evaluatedCycle = Long.MIN_VALUE;
        final List<String> events = new ArrayList<>();

        @Override
        public boolean isProducerActive() {
            return active;
        }

        @Override
        public boolean isAccOn() {
            return accOn;
        }

        @Override
        public void setAccState(boolean next) {
            boolean wasOn = this.accOn;
            this.accOn = next;
            if (wasOn != next && active) {
                if (next) {
                    cycleGeneration++;
                    events.add("onAccOn:" + cycleGeneration);
                    runAssistOffIfCycleNotEvaluated("ACC ON");
                } else {
                    cycleGeneration++;
                    events.add("onAccOff:" + cycleGeneration);
                }
            }
        }

        void onProducerStarted() {
            runAssistOffIfCycleNotEvaluated("producer start");
        }

        private void runAssistOffIfCycleNotEvaluated(String trigger) {
            if (evaluatedCycle == cycleGeneration) {
                return;
            }
            evaluatedCycle = cycleGeneration;
            events.add("assistOff:" + trigger + ":cycle=" + cycleGeneration);
        }
    }

    private static final class RecordingTransport implements DiLink5ProducerAccSync.Transport {
        boolean diLink5Selected = true;
        boolean parkedShutdownMode = false;
        boolean appProcessAlive = true;
        final List<Boolean> dispatches = new ArrayList<>();
        final List<Long> sleeps = new ArrayList<>();
        final List<String> failures = new ArrayList<>();
        int failFirstN = 0;
        Runnable onDispatch;

        @Override
        public boolean isDiLink5Selected() {
            return diLink5Selected;
        }

        @Override
        public boolean isParkedShutdownMode() {
            return parkedShutdownMode;
        }

        @Override
        public boolean isAppProcessAlive() {
            return appProcessAlive;
        }

        @Override
        public boolean dispatch(boolean accOn) {
            dispatches.add(accOn);
            if (onDispatch != null) {
                onDispatch.run();
            }
            if (failFirstN > 0) {
                failFirstN--;
                return false;
            }
            return true;
        }

        @Override
        public void sleepMs(long millis) {
            sleeps.add(millis);
        }

        @Override
        public void onDeliveryFailed(boolean accOn, int attempts) {
            failures.add(accOn + ":" + attempts);
        }
    }

    @Test
    public void freshStartUsesCachedAuthoritativeOffWhenAppProbeIsNull() {
        DiLink5ProducerAccSync.AppState state = new DiLink5ProducerAccSync.AppState();
        FakeProducer producer = new FakeProducer();

        // Daemon pushes OFF before producer finishes starting.
        assertFalse(state.onAuthoritativeAccState(false, producer));
        assertEquals(Boolean.FALSE, state.lastAuthoritativeAccOn());

        // Fresh producer start sees null app probe -> seeds false from cached authoritative state.
        assertFalse(state.seedOnFreshStart(null, producer));
        producer.active = true;
        assertFalse(state.finishFreshStart(null, producer));
        assertFalse("Parked producer must remain ACC OFF", producer.isAccOn());
        assertTrue("No assist-off edge may fire while parked", producer.events.isEmpty());
    }

    @Test
    public void freshStartReconcilesAuthoritativeOffThatArrivesDuringInit() {
        DiLink5ProducerAccSync.AppState state = new DiLink5ProducerAccSync.AppState();
        FakeProducer producer = new FakeProducer();

        // Seeded with cached ON (or unknown) before init().
        state.onAuthoritativeAccState(true, producer);
        assertTrue(state.seedOnFreshStart(null, producer));
        assertTrue(producer.isAccOn());

        // Car powers OFF while init() is still running (before producer becomes active).
        assertFalse(state.onAuthoritativeAccState(false, producer));

        // init() completes and marks producer active; finishFreshStart reconciles to OFF.
        producer.active = true;
        assertFalse(state.finishFreshStart(null, producer));
        assertFalse("Post-init reconcile must apply OFF arrived during init", producer.isAccOn());
        assertFalse("Must never run assist-off while parked",
                producer.events.stream().anyMatch(e -> e.startsWith("assistOff:")));
    }

    @Test
    public void coldStartUnknownProbeThenHelloOnRunsStartupPassOnceAndAdvancesAcrossCycles() {
        DiLink5ProducerAccSync.AppState state = new DiLink5ProducerAccSync.AppState();
        FakeProducer producer = new FakeProducer();

        // Cold boot: neither app probe nor daemon HELLO has arrived yet -> defaults accOn=true,
        // does not fire startup assist-off until confirmed.
        assertTrue(state.seedOnFreshStart(null, producer));
        producer.active = true;
        assertFalse(state.finishFreshStart(null, producer));
        assertTrue(producer.events.isEmpty());

        // DILINK5_HELLO confirms ACC ON while accOn is already true -> offers startup pass once.
        if (state.onAuthoritativeAccState(true, producer)) {
            producer.onProducerStarted();
        }
        assertEquals(1, producer.events.size());
        assertEquals("assistOff:producer start:cycle=0", producer.events.get(0));

        // Duplicate ON push mid-drive is idempotent for the same cycle.
        if (state.onAuthoritativeAccState(true, producer)) {
            producer.onProducerStarted();
        }
        assertEquals(1, producer.events.size());

        // Cycle 1 OFF -> Cycle 2 ON -> Cycle 2 OFF -> Cycle 3 ON.
        assertFalse(state.onAuthoritativeAccState(false, producer));
        assertFalse(producer.isAccOn());
        assertFalse(state.onAuthoritativeAccState(true, producer));
        assertTrue(producer.isAccOn());
        assertFalse(state.onAuthoritativeAccState(false, producer));
        assertFalse(producer.isAccOn());
        assertFalse(state.onAuthoritativeAccState(true, producer));
        assertTrue(producer.isAccOn());

        assertEquals(
                java.util.Arrays.asList(
                        "assistOff:producer start:cycle=0",
                        "onAccOff:1",
                        "onAccOn:2",
                        "assistOff:ACC ON:cycle=2",
                        "onAccOff:3",
                        "onAccOn:4",
                        "assistOff:ACC ON:cycle=4"),
                producer.events);

        state.reset();
        assertNull(state.lastAuthoritativeAccOn());
    }

    @Test
    public void onOnlyModeDeliversOffWhenAppIsAliveAndSkipsWhenAppIsDead() {
        RecordingTransport transport = new RecordingTransport();
        transport.parkedShutdownMode = true;
        DiLink5ProducerAccSync.DaemonDispatcher dispatcher =
                new DiLink5ProducerAccSync.DaemonDispatcher(transport, Runnable::run, 2, 0L);

        // App alive at park in Vehicle-ON-only mode -> OFF must be delivered.
        transport.appProcessAlive = true;
        dispatcher.notifyAccState(false);
        assertEquals(java.util.Collections.singletonList(false), transport.dispatches);

        // App already dead while parked in Vehicle-ON-only mode -> skip so we don't wake it.
        transport.appProcessAlive = false;
        dispatcher.notifyAccState(false);
        assertEquals(java.util.Collections.singletonList(false), transport.dispatches);

        // Next ACC ON is always delivered even if app was dead.
        dispatcher.notifyAccState(true);
        assertEquals(java.util.Arrays.asList(false, true), transport.dispatches);
    }

    @Test
    public void survivingAppInOnOnlyModeRunsAssistOffAcrossTwoIgnitionCycles() {
        DiLink5ProducerAccSync.AppState appState = new DiLink5ProducerAccSync.AppState();
        FakeProducer producer = new FakeProducer();
        producer.active = true;
        producer.accOn = true;

        RecordingTransport transport = new RecordingTransport();
        transport.parkedShutdownMode = true;
        transport.appProcessAlive = true;
        transport.onDispatch = () -> {
            boolean pushed = transport.dispatches.get(transport.dispatches.size() - 1);
            if (appState.onAuthoritativeAccState(pushed, producer)) {
                producer.onProducerStarted();
            }
        };
        DiLink5ProducerAccSync.DaemonDispatcher dispatcher =
                new DiLink5ProducerAccSync.DaemonDispatcher(transport, Runnable::run, 2, 0L);

        // Drive 1 confirmed ON, then Park 1 OFF, Drive 2 ON, Park 2 OFF, Drive 3 ON.
        dispatcher.notifyAccState(true);
        dispatcher.notifyAccState(false);
        assertFalse("App must see OFF in onOnly while alive", producer.isAccOn());
        dispatcher.notifyAccState(true);
        assertTrue(producer.isAccOn());
        dispatcher.notifyAccState(false);
        assertFalse(producer.isAccOn());
        dispatcher.notifyAccState(true);
        assertTrue(producer.isAccOn());

        assertEquals(
                java.util.Arrays.asList(
                        "assistOff:producer start:cycle=0",
                        "onAccOff:1",
                        "onAccOn:2",
                        "assistOff:ACC ON:cycle=2",
                        "onAccOff:3",
                        "onAccOn:4",
                        "assistOff:ACC ON:cycle=4"),
                producer.events);
    }

    @Test
    public void dispatcherRetriesOnceOnFailureAndSucceedsOnSecondAttempt() {
        RecordingTransport transport = new RecordingTransport();
        transport.failFirstN = 1;
        DiLink5ProducerAccSync.DaemonDispatcher dispatcher =
                new DiLink5ProducerAccSync.DaemonDispatcher(transport, Runnable::run, 2, 250L);

        dispatcher.notifyAccState(false);

        assertEquals(java.util.Arrays.asList(false, false), transport.dispatches);
        assertEquals(java.util.Collections.singletonList(250L), transport.sleeps);
        assertTrue("Second attempt succeeded so no failure callback expected",
                transport.failures.isEmpty());
    }

    @Test
    public void dispatcherStopsAfterSingleRetryWhenBothAttemptsFail() {
        RecordingTransport transport = new RecordingTransport();
        transport.failFirstN = 5;
        DiLink5ProducerAccSync.DaemonDispatcher dispatcher =
                new DiLink5ProducerAccSync.DaemonDispatcher(transport, Runnable::run, 2, 250L);

        dispatcher.notifyAccState(true);

        assertEquals(java.util.Arrays.asList(true, true), transport.dispatches);
        assertEquals(java.util.Collections.singletonList(250L), transport.sleeps);
        assertEquals(java.util.Collections.singletonList("true:2"), transport.failures);
    }

    @Test
    public void newerFlipSupersedesStaleRetryImmediately() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch firstAttemptStarted = new CountDownLatch(1);
            CountDownLatch releaseFirstAttempt = new CountDownLatch(1);
            AtomicInteger dispatchCount = new AtomicInteger();
            List<Boolean> seen = java.util.Collections.synchronizedList(new ArrayList<>());
            AtomicInteger sleepCount = new AtomicInteger();

            DiLink5ProducerAccSync.Transport transport = new DiLink5ProducerAccSync.Transport() {
                @Override
                public boolean isDiLink5Selected() { return true; }
                @Override
                public boolean isParkedShutdownMode() { return false; }
                @Override
                public boolean isAppProcessAlive() { return true; }
                @Override
                public boolean dispatch(boolean accOn) {
                    seen.add(accOn);
                    if (dispatchCount.incrementAndGet() == 1) {
                        firstAttemptStarted.countDown();
                        try {
                            releaseFirstAttempt.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return false; // attempt 1 for OFF fails
                    }
                    return true;
                }
                @Override
                public void sleepMs(long millis) { sleepCount.incrementAndGet(); }
                @Override
                public void onDeliveryFailed(boolean accOn, int attempts) { }
            };

            DiLink5ProducerAccSync.DaemonDispatcher dispatcher =
                    new DiLink5ProducerAccSync.DaemonDispatcher(transport, exec, 2, 500L);

            dispatcher.notifyAccState(false);
            assertTrue(firstAttemptStarted.await(5, TimeUnit.SECONDS));
            // Flip back to ON while OFF attempt 1 is in flight.
            dispatcher.notifyAccState(true);
            releaseFirstAttempt.countDown();

            assertTrue(dispatcher.awaitIdle(5_000L));
            assertEquals("Stale OFF retry must be skipped once ON is pending",
                    java.util.Arrays.asList(false, true), seen);
            assertEquals(0, sleepCount.get());
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    public void keepaliveServiceAccSyncPathDropsSyncVehicleTelemetryAndHandlesOnOnlyStanddown()
            throws IOException {
        String service = read(
                "app/src/main/java/com/overdrive/app/services/DaemonKeepaliveService.kt");
        int handler = service.indexOf("if (di5AccSync)");
        assertTrue(handler > 0);
        int nextSync = service.indexOf("syncVehicleTelemetry()", handler);
        assertTrue(nextSync > handler);
        String handlerBody = service.substring(handler, nextSync);
        assertTrue(handlerBody.contains("di5AccSyncExecutor.execute"));
        assertTrue(handlerBody.contains("syncDiLink5ProducerAuthoritativeAccState(di5AccOn)"));
        assertFalse("ACTION_DI5_ACC_SYNC must not call syncVehicleTelemetry()",
                handlerBody.contains("syncVehicleTelemetry()"));
        assertTrue("onOnly authoritative ACC_OFF must stand down the keepalive service",
                handlerBody.contains("parkStanddown(applicationContext)"));
        assertTrue(handlerBody.contains("START_NOT_STICKY"));

        // Even when the parked-shutdown marker already exists, OFF must still reach the producer.
        int markerGate = service.indexOf("ParkedShutdown.MARKER_PATH");
        assertTrue(markerGate > 0 && markerGate < handler);
        String markerBody = service.substring(markerGate, handler);
        assertTrue(markerBody.contains("if (di5AccSync && !di5AccOn)"));
        assertTrue(markerBody.contains("syncDiLink5ProducerAuthoritativeAccState(false)"));
    }

    @Test
    public void productionWiringConnectsHelloDaemonAndCollectorToAccSync() throws IOException {
        String ipc = read("app/src/main/java/com/overdrive/app/server/SurveillanceIpcServer.java");
        assertTrue(ipc.contains("case \"DILINK5_HELLO\":"));
        assertTrue(ipc.contains("AccMonitor.isAccStateAuthoritative()"));
        assertTrue(ipc.contains("di5AccSyncDispatcher.notifyAccState(accOn)"));
        assertTrue(ipc.contains("di5AccSyncDispatcher.awaitIdle(timeoutMs)"));
        assertTrue(ipc.contains("\"pidof\", \"com.overdrive.app\""));

        String daemon = read("app/src/main/java/com/overdrive/app/daemon/CameraDaemon.java");
        assertTrue(daemon.contains("notifyDiLink5ProducerAccState(!accIsOff)"));
        assertTrue(daemon.contains("awaitPendingDiLink5AccSync("));

        String bridge = read(
                "app/src/main/java/com/overdrive/app/byd/dilink5/Dilink5TelemetryBridge.java");
        assertTrue(bridge.contains("accAuthoritative"));
        assertTrue(bridge.contains("syncDiLink5ProducerAuthoritativeAccState("));

        String collector = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        assertTrue(collector.contains("boolean needsAccSeed = !collector.diLink5ProducerActive;"));
        assertTrue(collector.contains("diLink5ProducerAccSync.seedOnFreshStart("));
        assertTrue(collector.contains("diLink5ProducerAccSync.finishFreshStart("));
        assertTrue(collector.contains("diLink5ProducerAccSync.onAuthoritativeAccState("));
    }

    private static String read(String repoRelativePath) throws IOException {
        Path p = Paths.get(repoRelativePath);
        if (!Files.exists(p)) {
            p = Paths.get("..", repoRelativePath);
        }
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
