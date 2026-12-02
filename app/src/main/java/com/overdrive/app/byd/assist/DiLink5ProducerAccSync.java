package com.overdrive.app.byd.assist;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-Java coordination primitives for synchronizing the daemon's authoritative ACC state to the
 * app-process DiLink 5 telemetry producer ({@code BydDataCollector}).
 *
 * <p>Separated from Android/process wrappers so the race-sensitive state transitions, coalescing,
 * Vehicle-ON-only liveness gating, and single-retry delivery can be exercised directly by JVM
 * behavioral tests.
 */
public final class DiLink5ProducerAccSync {

    public static final int DEFAULT_MAX_ATTEMPTS = 2;
    public static final long DEFAULT_RETRY_DELAY_MS = 500L;

    private DiLink5ProducerAccSync() {
    }

    /** Minimal view of the app-process DiLink 5 producer needed by {@link AppState}. */
    public interface ProducerSink {
        boolean isProducerActive();
        boolean isAccOn();
        void setAccState(boolean accOn);
    }

    /**
     * Serializes fresh-producer ACC seeding, post-init reconciliation, and daemon-pushed
     * authoritative ACC updates under one lock so a concurrent telemetry sync can never overwrite a
     * newer authoritative {@code ACC OFF} with a stale cached {@code ON}.
     */
    public static final class AppState {
        private final Object lock = new Object();
        private volatile Boolean lastAuthoritativeAccOn;

        /**
         * Seed {@code setAccState} ONLY on a fresh producer start (before {@code init()}).
         * Callers must skip this method when the producer is already active so routine telemetry
         * syncs never synthesize a false ACC edge while parked.
         */
        public boolean seedOnFreshStart(Boolean probedAccOn, ProducerSink sink) {
            synchronized (lock) {
                Boolean resolved = probedAccOn != null ? probedAccOn : lastAuthoritativeAccOn;
                boolean initialAccOn = resolved == null || resolved;
                if (sink != null) {
                    sink.setAccState(initialAccOn);
                }
                return initialAccOn;
            }
        }

        /**
         * Reconcile after a fresh {@code init()} completes, catching any authoritative ACC push
         * that landed while {@code init()} was executing.
         *
         * @return {@code true} when the producer is active with confirmed ACC ON and should offer
         *     its idempotent startup assist-off pass.
         */
        public boolean finishFreshStart(Boolean probedAccOn, ProducerSink sink) {
            synchronized (lock) {
                if (sink == null || !sink.isProducerActive()) {
                    return false;
                }
                Boolean authoritative = lastAuthoritativeAccOn;
                if (authoritative != null && sink.isAccOn() != authoritative) {
                    sink.setAccState(authoritative);
                }
                return sink.isAccOn()
                        && (Boolean.TRUE.equals(probedAccOn)
                                || Boolean.TRUE.equals(authoritative));
            }
        }

        /**
         * Apply an authoritative ACC state pushed by the daemon (via {@code DILINK5_HELLO} or
         * {@code DaemonKeepaliveService.ACTION_DI5_ACC_SYNC}).
         *
         * @return {@code true} when the producer was already active and already held
         *     {@code accOn=true} (for example after a cold start with an unknown app-process ACC
         *     probe), signalling that the caller should offer the idempotent per-cycle
         *     {@code onProducerStarted} pass.
         */
        public boolean onAuthoritativeAccState(boolean accOn, ProducerSink sink) {
            synchronized (lock) {
                lastAuthoritativeAccOn = accOn;
                if (sink == null || !sink.isProducerActive()) {
                    return false;
                }
                boolean wasOn = sink.isAccOn();
                sink.setAccState(accOn);
                return accOn && wasOn;
            }
        }

        /** Clear cached authoritative ACC state when the DiLink 5 producer is stopped. */
        public void reset() {
            synchronized (lock) {
                lastAuthoritativeAccOn = null;
            }
        }

        /** Latest cached authoritative ACC state, or {@code null} if none has been received. */
        public Boolean lastAuthoritativeAccOn() {
            return lastAuthoritativeAccOn;
        }
    }

    /** External environment hooks for {@link DaemonDispatcher}. */
    public interface Transport {
        boolean isDiLink5Selected();
        boolean isParkedShutdownMode();
        boolean isAppProcessAlive();
        boolean dispatch(boolean accOn);
        void sleepMs(long millis);
        void onDeliveryFailed(boolean accOn, int attempts);
    }

    /**
     * Coalescing, single-retry daemon-to-app ACC state dispatcher.
     *
     * <p>In Vehicle-ON-only parked-shutdown mode, an {@code ACC OFF} push is delivered whenever
     * the app process is alive (so the producer advances its ignition cycle and stands down even on
     * firmwares that never broadcast {@code com.byd.action.ACC_OFF}), and skipped only when the app
     * process is already dead so parking never cold-wakes the app.
     */
    public static final class DaemonDispatcher {
        private final Transport transport;
        private final Executor executor;
        private final int maxAttempts;
        private final long retryDelayMs;
        private final AtomicReference<Boolean> pending = new AtomicReference<>();
        private final AtomicBoolean scheduled = new AtomicBoolean();
        private final Object idleLock = new Object();

        public DaemonDispatcher(Transport transport, Executor executor) {
            this(transport, executor, DEFAULT_MAX_ATTEMPTS, DEFAULT_RETRY_DELAY_MS);
        }

        public DaemonDispatcher(
                Transport transport, Executor executor, int maxAttempts, long retryDelayMs) {
            this.transport = transport;
            this.executor = executor;
            this.maxAttempts = Math.max(1, maxAttempts);
            this.retryDelayMs = Math.max(0L, retryDelayMs);
        }

        public void notifyAccState(boolean accOn) {
            if (!transport.isDiLink5Selected()) {
                return;
            }
            pending.set(accOn);
            if (scheduled.compareAndSet(false, true)) {
                executor.execute(this::drain);
            }
        }

        /** Wait up to {@code timeoutMs} for any in-flight ACC sync push to finish. */
        public boolean awaitIdle(long timeoutMs) {
            long deadline = System.nanoTime()
                    + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
            synchronized (idleLock) {
                while (scheduled.get() || pending.get() != null) {
                    long remainingNanos = deadline - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        return false;
                    }
                    long waitMs = remainingNanos / 1_000_000L;
                    int waitNanos = (int) (remainingNanos % 1_000_000L);
                    try {
                        idleLock.wait(waitMs, waitNanos);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return true;
            }
        }

        private void drain() {
            try {
                Boolean target;
                while ((target = pending.getAndSet(null)) != null) {
                    if (!transport.isDiLink5Selected()) {
                        return;
                    }
                    if (!target
                            && transport.isParkedShutdownMode()
                            && !transport.isAppProcessAlive()) {
                        continue;
                    }
                    boolean delivered = false;
                    int attemptsRun = 0;
                    for (int attempt = 0; attempt < maxAttempts; attempt++) {
                        if (attempt > 0) {
                            if (pending.get() != null) {
                                break;
                            }
                            if (retryDelayMs > 0L) {
                                transport.sleepMs(retryDelayMs);
                            }
                            if (!transport.isDiLink5Selected() || pending.get() != null) {
                                break;
                            }
                            if (!target
                                    && transport.isParkedShutdownMode()
                                    && !transport.isAppProcessAlive()) {
                                delivered = true;
                                break;
                            }
                        }
                        attemptsRun++;
                        if (transport.dispatch(target)) {
                            delivered = true;
                            break;
                        }
                    }
                    if (!delivered && pending.get() == null && transport.isDiLink5Selected()) {
                        transport.onDeliveryFailed(target, attemptsRun);
                    }
                }
            } finally {
                synchronized (idleLock) {
                    scheduled.set(false);
                    if (pending.get() != null && scheduled.compareAndSet(false, true)) {
                        executor.execute(this::drain);
                    } else {
                        idleLock.notifyAll();
                    }
                }
            }
        }
    }
}
