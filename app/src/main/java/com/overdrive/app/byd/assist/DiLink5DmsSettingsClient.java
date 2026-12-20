package com.overdrive.app.byd.assist;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Raw-Parcel client for the DiLink 5 vendor settings service's driver-monitoring (DMS, "Cabin
 * Perception") adapter: the DMS switch (monitoring), the fatigue alert and the attention alert.
 *
 * <p>Car-tested {@code IDmsSettingsService} protocol: tx 2 / 4 / 5 set monitoring / fatigue /
 * attention (0 off, 1 on); tx 6 / 7 / 8 query them, answered through a subscribed
 * {@code IDmsSettingsCallback} (tx 11 subscribe, 12 unsubscribe; callback codes 1 / 2 / 3). The
 * DiPilot device's own DMS getter/setter do not track the real Settings toggle on the target car.
 * Reached only behind {@link DiLink5AssistOffGate}.
 *
 * <p>{@link #apply} reports what the callback read back: {@link Outcome#MATCHED} or
 * {@link Outcome#MISMATCH}. Without a full answer, a fully acknowledged request is only
 * {@link Outcome#REQUEST_SENT}. Delivery is tracked per transaction ({@link Delivery}).
 *
 * <p>Call only from the applier's worker thread. No exception but an interrupt propagates.
 */
public final class DiLink5DmsSettingsClient {

    private static final String SETTINGS_PACKAGE = "com.ts.appservice.settings";
    private static final String SETTINGS_SERVICE = "com.ts.appservice.settings.SettingsService";
    /** Interface token of the root adapter service; also the bind action the service filters on. */
    private static final String ADAPTER_DESCRIPTOR = "com.ts.lib.settings.ISettingsAdapterService";
    /** {@code ISettingsAdapterService}: {@code IBinder getAdapter(String name)}. */
    private static final int TX_GET_ADAPTER = 2;
    private static final String ADAPTER_DMS = "dms";

    private static final String DMS_DESCRIPTOR = "com.ts.lib.settings.dms.IDmsSettingsService";
    private static final String CALLBACK_DESCRIPTOR = "com.ts.lib.settings.dms.IDmsSettingsCallback";
    /** {@code IDmsSettingsService} setters, each {@code void set*(int)}; no return value. */
    private static final int DMS_TX_SWITCH = 2;
    private static final int DMS_TX_FATIGUE = 4;
    private static final int DMS_TX_ATTENTION = 5;
    /** Queries 6 / 7 / 8 in {@link Setting} order; oneway subscribe / unsubscribe. */
    private static final int DMS_TX_QUERY_SWITCH = 6;
    private static final int DMS_TX_SUBSCRIBE = 11;
    private static final int DMS_TX_UNSUBSCRIBE = 12;
    private static final int DMS_OFF = 0;
    private static final int DMS_ON = 1;
    private static final int UNKNOWN = -1;
    /** First readback wait and re-query interval while waiting. */
    private static final long ANSWER_MS = 2_000L;
    private static final long REQUERY_MS = 1_500L;

    private DiLink5DmsSettingsClient() {}

    /** The three {@code IDmsSettingsService} switches; callback code is {@code ordinal() + 1}. */
    public enum Setting {
        MONITORING("monitoring", DMS_TX_SWITCH),
        FATIGUE("fatigue", DMS_TX_FATIGUE),
        ATTENTION("attention", DMS_TX_ATTENTION);

        /** Name used in the {@code partial: ...} detail. */
        public final String label;
        final int transactionCode;

        Setting(String label, int transactionCode) {
            this.label = label;
            this.transactionCode = transactionCode;
        }

        int queryCode() {
            return DMS_TX_QUERY_SWITCH + ordinal();
        }
    }

    /** What the DMS control turns off. */
    public enum Mode {
        ALL("off", DMS_OFF, DMS_OFF, DMS_OFF),
        /** Car-tested: monitoring and fatigue stay on, attention (distraction) alerts off. */
        DISTRACTION_ONLY("distraction alerts only", DMS_ON, DMS_ON, DMS_OFF);

        public final String label;
        private final int[] target;

        Mode(String label, int... target) {
            this.label = label;
            this.target = target;
        }

        public int target(Setting setting) {
            return target[setting.ordinal()];
        }

        /** Whether {@code value} is on for a switch this mode keeps off. */
        public boolean unwanted(Setting setting, int value) {
            return value == DMS_ON && target(setting) == DMS_OFF;
        }

        /** Sub-switches before the master when it goes off, after it when it stays on. */
        Setting[] writeOrder() {
            return target(Setting.MONITORING) == DMS_ON
                    ? new Setting[] {Setting.MONITORING, Setting.FATIGUE, Setting.ATTENTION}
                    : new Setting[] {Setting.FATIGUE, Setting.ATTENTION, Setting.MONITORING};
        }
    }

    /**
     * Pure per-cycle delivery record: the best outcome of every {@link Setting} across attempts.
     * A setting once acknowledged stays acknowledged (a later failed retry cannot demote it);
     * one never attempted or always failed reads {@code failed}. Shared by the client (records)
     * and the applier (final state after the attempt budget).
     */
    public static final class Delivery {
        private final Map<Setting, Boolean> outcomes = new EnumMap<>(Setting.class);

        /** Records one transaction's outcome; {@code true} is sticky. */
        public void record(Setting setting, boolean acknowledged) {
            if (setting == null) return;
            if (acknowledged || !Boolean.TRUE.equals(outcomes.get(setting))) {
                outcomes.put(setting, acknowledged);
            }
        }

        public boolean isAcknowledged(Setting setting) {
            return Boolean.TRUE.equals(outcomes.get(setting));
        }

        /** Settings still to send: everything not yet acknowledged, in report order. */
        public Set<Setting> pending() {
            Set<Setting> pending = EnumSet.noneOf(Setting.class);
            for (Setting s : Setting.values()) {
                if (!isAcknowledged(s)) pending.add(s);
            }
            return pending;
        }

        public boolean allAcknowledged() {
            return pending().isEmpty();
        }

        public boolean anyAcknowledged() {
            for (Setting s : Setting.values()) {
                if (isAcknowledged(s)) return true;
            }
            return false;
        }

        /** {@code "monitoring=ok, fatigue=failed, attention=ok"}, always all three in report order. */
        public String summary() {
            StringBuilder sb = new StringBuilder();
            for (Setting s : Setting.values()) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(s.label).append('=').append(isAcknowledged(s) ? "ok" : "failed");
            }
            return sb.toString();
        }

        /**
         * Detail of one attempt that did not acknowledge everything: {@code "partial: <summary>"}
         * once at least one setting is acknowledged (cumulatively, across attempts), {@code "none
         * acknowledged: <summary>"} while nothing is, followed by {@code "; <firstError>"} when an
         * error is known. The applier records it as the {@code pending} detail and, after the last
         * attempt, as the {@code failed} detail.
         */
        public String attemptDetail(String firstError) {
            return (anyAcknowledged() ? "partial: " : "none acknowledged: ") + summary()
                    + (firstError == null || firstError.isEmpty() ? "" : "; " + firstError);
        }

        /**
         * Final state when the service never answered a readback: all three acknowledged →
         * {@link Outcome#REQUEST_SENT} with the summary; some → {@link Outcome#REQUEST_SENT} with
         * {@code "partial: <summary>"}; none → {@link Outcome#FAILED} with {@code lastDetail}.
         */
        public Result finalResult(String lastDetail) {
            if (allAcknowledged()) return new Result(Outcome.REQUEST_SENT, summary());
            if (anyAcknowledged()) return new Result(Outcome.REQUEST_SENT, "partial: " + summary());
            return new Result(Outcome.FAILED, lastDetail);
        }
    }

    public enum Outcome {
        /** The callback read all three switches back at the mode's target. */
        MATCHED,
        /** A switch read back other than the target after the writes. */
        MISMATCH,
        /** Every write acknowledged; no full readback came. */
        REQUEST_SENT,
        /** The caller's write gate refused just before the first write; nothing was written. */
        BLOCKED,
        UNAVAILABLE,
        TIMEOUT,
        FAILED
    }

    /** An outcome plus a short (≤120 chars) detail for the status surface and the log. */
    public static final class Result {
        public final Outcome outcome;
        public final String detail;
        /** At least one write went out in this attempt. */
        public final boolean wrote;

        Result(Outcome outcome, String detail) {
            this(outcome, detail, false);
        }

        Result(Outcome outcome, String detail, boolean wrote) {
            this.outcome = outcome;
            this.wrote = wrote;
            if (detail == null) {
                this.detail = "";
            } else if (detail.length() > 120) {
                this.detail = detail.substring(0, 120);
            } else {
                this.detail = detail;
            }
        }

        @Override
        public String toString() {
            return detail.isEmpty() ? outcome.name() : outcome.name() + ": " + detail;
        }
    }

    /**
     * One attempt: reads the three switches back afresh, writes those not at {@code mode}'s target
     * (an unanswered one unless already acknowledged; all three, sub-switches first, when the
     * master goes off), then reads back until they match or {@code readbackMs} passes.
     * {@code writeGate} runs just before the first write; false ends the attempt unwritten
     * ({@link Outcome#BLOCKED}). Binds and subscribes {@code session} first when needed.
     */
    public static Result apply(Session session, Mode mode, Delivery delivery, long bindTimeoutMs,
            long readbackMs, BooleanSupplier writeGate) throws InterruptedException {
        if (session == null || mode == null || delivery == null || writeGate == null) {
            return new Result(Outcome.FAILED, "no session");
        }
        Result unusable = session.connect(bindTimeoutMs);
        if (unusable != null) return unusable;
        try {
            session.forget();   // a reused session holds older answers
            session.query();
            session.await(null, ANSWER_MS);
            if (session.matches(mode)) return new Result(Outcome.MATCHED, session.summary());
            boolean masterOff = mode.target(Setting.MONITORING) == DMS_OFF;
            boolean gated = false;
            // Each setting is its own transaction: one failure must not stop the others.
            String firstError = null;
            boolean wrote = false;
            for (Setting setting : mode.writeOrder()) {
                int known = session.state(setting);
                if (!masterOff && (known == UNKNOWN ? delivery.isAcknowledged(setting)
                        : known == mode.target(setting))) {
                    continue;
                }
                if (!gated) {
                    gated = true;
                    if (!writeGate.getAsBoolean()) {
                        return new Result(Outcome.BLOCKED, session.summary());
                    }
                }
                try {
                    send(session.dms, setting.transactionCode, mode.target(setting));
                    delivery.record(setting, true);
                    wrote = true;
                } catch (RemoteException | RuntimeException failure) {
                    delivery.record(setting, false);
                    if (firstError == null) {
                        firstError = setting.label + ": " + failure.getClass().getSimpleName()
                                + (failure.getMessage() == null ? "" : " " + failure.getMessage());
                    }
                }
            }
            if (firstError != null) {
                // "partial: ..." once something is acknowledged, "none acknowledged: ..." before that.
                return new Result(Outcome.FAILED, delivery.attemptDetail(firstError));
            }
            session.forget();
            session.query();
            if (session.await(mode, readbackMs)) {
                return new Result(Outcome.MATCHED, session.summary(), wrote);
            }
            if (session.contradicts(mode)) {
                return new Result(Outcome.MISMATCH, session.summary(), wrote);
            }
            return delivery.allAcknowledged()
                    ? new Result(Outcome.REQUEST_SENT,
                            delivery.summary() + "; readback " + session.summary(), wrote)
                    : new Result(Outcome.FAILED, delivery.attemptDetail(null), wrote);
        } catch (RemoteException | RuntimeException failure) {
            session.close();   // the next attempt binds again
            return new Result(Outcome.FAILED, "remote: " + failure.getMessage());
        }
    }

    /**
     * One binding to the {@code dms} adapter with the switch callback subscribed, kept for the
     * applier's run (the pass and its watch). The callback fills {@link #state} on a Binder thread.
     */
    public static final class Session {
        private final Context context;
        private final int[] state = {UNKNOWN, UNKNOWN, UNKNOWN};   // guarded by this
        private long changes;                                      // guarded by this
        private volatile IBinder dms;
        private ServiceConnection connection;

        private final Binder callback = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code == INTERFACE_TRANSACTION) {
                    if (reply != null) reply.writeString(CALLBACK_DESCRIPTOR);
                    return true;
                }
                if (code < 1 || code > Setting.values().length) return true;   // other callbacks
                try {
                    data.enforceInterface(CALLBACK_DESCRIPTOR);
                    onState(Setting.values()[code - 1], data.readInt());
                    return true;
                } catch (RuntimeException malformed) {
                    return false;
                }
            }
        };

        public Session(Context context) {
            this.context = context;
        }

        /** Null when bound and subscribed (now or before), else why not. */
        Result connect(long timeoutMs) throws InterruptedException {
            IBinder current = dms;
            if (current != null && current.isBinderAlive()) return null;
            close();
            if (context == null) return new Result(Outcome.UNAVAILABLE, "no context");
            Intent intent = new Intent(ADAPTER_DESCRIPTOR)
                    .setComponent(new ComponentName(SETTINGS_PACKAGE, SETTINGS_SERVICE));
            try {
                if (context.getPackageManager().resolveService(intent, 0) == null) {
                    return new Result(Outcome.UNAVAILABLE, "unresolved: " + SETTINGS_SERVICE);
                }
            } catch (Throwable t) {
                return new Result(Outcome.UNAVAILABLE, "resolve failed: " + t.getMessage());
            }
            final CountDownLatch connected = new CountDownLatch(1);
            final AtomicReference<IBinder> binderRef = new AtomicReference<>();
            connection = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                    binderRef.set(binder);
                    connected.countDown();
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    dms = null;
                }
            };
            boolean bindRequested;
            try {
                bindRequested = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
            } catch (SecurityException denied) {
                close();
                return new Result(Outcome.FAILED, "bind denied: " + denied.getMessage());
            }
            if (!bindRequested) {
                close();
                return new Result(Outcome.UNAVAILABLE, "bindService returned false");
            }
            try {
                if (!connected.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                    close();
                    return new Result(Outcome.TIMEOUT, "timed out binding " + SETTINGS_SERVICE);
                }
                IBinder root = binderRef.get();
                IBinder adapter = root == null ? null : adapter(root);
                if (adapter == null) {
                    close();
                    return new Result(Outcome.FAILED, root == null
                            ? "null service binder" : "null dms adapter");
                }
                subscription(adapter, DMS_TX_SUBSCRIBE);
                forget();
                dms = adapter;
                return null;
            } catch (RemoteException | RuntimeException failure) {
                close();
                return new Result(Outcome.FAILED,
                        failure.getClass().getSimpleName() + ": " + failure.getMessage());
            }
        }

        /** Unsubscribes and unbinds; safe to call repeatedly. */
        public void close() {
            IBinder current = dms;
            dms = null;
            if (current != null) {
                try {
                    subscription(current, DMS_TX_UNSUBSCRIBE);
                } catch (Throwable ignored) {
                    // The service may already be gone.
                }
            }
            if (connection != null) {
                safeUnbind(context, connection);
                connection = null;
            }
        }

        /** Bound to a live adapter. */
        public boolean usable() {
            IBinder current = dms;
            return current != null && current.isBinderAlive();
        }

        /** Asks for the three switches; the answers arrive through the callback. */
        void query() throws RemoteException {
            for (Setting s : Setting.values()) send(dms, s.queryCode(), null);
        }

        /** Re-queries, binding again first when the service went away. False when unusable. */
        public boolean refresh(long bindTimeoutMs) throws InterruptedException {
            if (connect(bindTimeoutMs) != null) return false;
            try {
                query();
                return true;
            } catch (RemoteException | RuntimeException failure) {
                close();
                return false;
            }
        }

        private synchronized void onState(Setting setting, int value) {
            state[setting.ordinal()] = value;
            changes++;
            notifyAll();
        }

        synchronized int state(Setting setting) {
            return state[setting.ordinal()];
        }

        synchronized void forget() {
            for (int i = 0; i < state.length; i++) state[i] = UNKNOWN;
        }

        /** A switch answered with a value other than {@code mode}'s target. */
        synchronized boolean contradicts(Mode mode) {
            for (Setting s : Setting.values()) {
                int v = state[s.ordinal()];
                if (v != UNKNOWN && v != mode.target(s)) return true;
            }
            return false;
        }

        /** All three answered ({@code mode} null) or answered at {@code mode}'s target. */
        synchronized boolean matches(Mode mode) {
            for (Setting s : Setting.values()) {
                int v = state[s.ordinal()];
                if (v == UNKNOWN || (mode != null && v != mode.target(s))) return false;
            }
            return true;
        }

        /** A switch {@code mode} keeps off is reported on. */
        public synchronized boolean unwanted(Mode mode) {
            for (Setting s : Setting.values()) {
                if (mode.unwanted(s, state[s.ordinal()])) return true;
            }
            return false;
        }

        /** Number of callback answers so far. */
        public synchronized long changes() {
            return changes;
        }

        /** Waits up to {@code timeoutMs} for an answer after {@code seen}; the new count. */
        public synchronized long awaitChange(long seen, long timeoutMs) throws InterruptedException {
            long deadline = SystemClock.elapsedRealtime() + timeoutMs;
            while (changes == seen) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0L) break;
                wait(left);
            }
            return changes;
        }

        /** Waits for {@link #matches}, re-querying every {@link #REQUERY_MS}. */
        boolean await(Mode mode, long timeoutMs) throws InterruptedException, RemoteException {
            long deadline = SystemClock.elapsedRealtime() + timeoutMs;
            long requeryAt = SystemClock.elapsedRealtime() + REQUERY_MS;
            while (true) {
                synchronized (this) {
                    if (matches(mode)) return true;
                    long now = SystemClock.elapsedRealtime();
                    if (now >= deadline) return false;
                    wait(Math.max(1L, Math.min(deadline, requeryAt) - now));
                }
                if (SystemClock.elapsedRealtime() >= requeryAt) {
                    requeryAt += REQUERY_MS;
                    query();
                }
            }
        }

        /** {@code "monitoring=0, fatigue=0, attention=?"} in report order. */
        public synchronized String summary() {
            StringBuilder sb = new StringBuilder();
            for (Setting s : Setting.values()) {
                if (sb.length() > 0) sb.append(", ");
                int v = state[s.ordinal()];
                sb.append(s.label).append('=').append(v == UNKNOWN ? "?" : Integer.toString(v));
            }
            return sb.toString();
        }

        private void subscription(IBinder adapter, int transactionCode) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(DMS_DESCRIPTOR);
                data.writeStrongBinder(callback);
                adapter.transact(transactionCode, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }
    }

    /** Root adapter service: {@code getAdapter("dms")} returns the DMS sub-binder. */
    private static IBinder adapter(IBinder root) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(ADAPTER_DESCRIPTOR);
            data.writeString(ADAPTER_DMS);
            root.transact(TX_GET_ADAPTER, data, reply, 0);
            reply.readException();
            return reply.readStrongBinder();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** One {@code IDmsSettingsService} call: a setter with {@code value}, or a query (null). */
    private static void send(IBinder dms, int transactionCode, Integer value)
            throws RemoteException {
        if (dms == null) throw new RemoteException("dms adapter gone");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DMS_DESCRIPTOR);
            if (value != null) data.writeInt(value);
            dms.transact(transactionCode, data, reply, 0);
            reply.readException();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void safeUnbind(Context context, ServiceConnection connection) {
        try {
            context.unbindService(connection);
        } catch (Throwable ignored) {
            // Unbind of a never-bound connection throws; ignore.
        }
    }
}
