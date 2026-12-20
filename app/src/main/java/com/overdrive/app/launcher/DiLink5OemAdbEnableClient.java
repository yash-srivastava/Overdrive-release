package com.overdrive.app.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Binds the OEM enablement services and asks them to re-open ADB, for the
 * DiLink 5 recovery fallback.
 *
 * <p><b>Call only from a worker thread (the escalation, manual ADB operation or
 * classic fallback thread), never on the main thread.</b> Stage A's descriptor and
 * transaction code are UNVERIFIED on our firmware — they come from field reports
 * about a reference implementation on a different DiLink 5 build. Automatically,
 * both stages run behind {@link DiLink5AdbFallbackGate}, and Stage B also runs once
 * per boot as the classic fallback behind the automatic restore switch; the owner
 * can start Stage B from Settings → ADB. Each call binds a service,
 * raw-transacts its methods, and unbinds; no connection is cached and no
 * exception propagates.
 *
 * <p>Two stages: Stage A asks an OTA test-command Binder to set the
 * Settings-level ADB flag (no adbd restart). Stage B asks the vendor settings
 * property Binder to switch on BYD's classic (non-TLS) wireless ADB and checks
 * the result by reading the properties back; see
 * {@link DiLink5ClassicAdbProperties}. The caller picks the scope; both
 * automatic callers use {@link DiLink5ClassicAdbProperties.Scope#VOLATILE},
 * which writes nothing that survives a reboot. Stage B's bind action, interface
 * and transaction codes match BYD's own settings SDK on the Sealion 7
 * (ts-framework); what the head unit does with the properties is still
 * unverified. Neither stage touches the TLS wireless-debugging transport.
 */
public final class DiLink5OemAdbEnableClient {

    // Stage A: OTA test-command Binder -> Settings-level ADB enable.
    private static final String OTA_PACKAGE = "com.byd.ota";
    private static final String OTA_SERVICE = "com.byd.ota.view.OtaUiService";
    private static final String OTA_ACTION = "com.intent.action.OTA_UPGRADE_TEST";
    private static final String OTA_DESCRIPTOR = "com.byd.sdkupdate.inner.IOtaTestCommand";
    private static final int OTA_TRANSACTION_TEST_COMMAND = 3;
    private static final int OTA_CMD_ADB = 31;
    // Enables the Settings-level ADB flag. The sibling value 99 would instead
    // flip the wireless-debugging/TLS transport (out of scope) and must never
    // be sent from here.
    private static final int OTA_VAL_ADB_ENABLED = 77;

    // Stage B: vendor settings service -> property adapter -> classic wireless-ADB properties.
    private static final String TS_SETTINGS_PACKAGE = "com.ts.appservice.settings";
    private static final String TS_SETTINGS_SERVICE = "com.ts.appservice.settings.SettingsService";
    // Interface token of the root adapter service; also the bind action the service filters on
    // (BYD's own SettingsAdapterManager binds with it).
    private static final String TS_ADAPTER_DESCRIPTOR = "com.ts.lib.settings.ISettingsAdapterService";
    // ISettingsAdapterService.getSettingsAdapterService(String) -> IBinder
    private static final int TS_TRANSACTION_GET_ADAPTER = 2;
    private static final String TS_ADAPTER_PROPERTY = "property";
    private static final String TS_PROPERTY_DESCRIPTOR = "com.ts.lib.settings.property.IPropertySettingsService";
    // IPropertySettingsService.getSystemPersist(String) -> String
    private static final int TS_TRANSACTION_GET_PROPERTY = 1;
    // IPropertySettingsService.setSystemPersist(String, String)
    private static final int TS_TRANSACTION_SET_PROPERTY = 10;

    // Camera daemon status IPC (read-only; no ADB involved).
    private static final int CAMERA_DAEMON_TCP_PORT = 19876;

    // One property sequence at a time: the escalation thread and the owner-triggered restart can
    // both reach Stage B, and interleaved or back-to-back trigger pulses would undo each other.
    // Bounded wait, so a vendor call that never returns cannot wedge later callers.
    private static final ReentrantLock CLASSIC_SEQUENCE_LOCK = new ReentrantLock();
    private static final long CLASSIC_LOCK_WAIT_MS = 20_000L;

    private DiLink5OemAdbEnableClient() {}

    /** Outcome of one stage. */
    public enum Outcome {
        SENT,
        /** Stage B: every property read back with the wanted value. */
        VERIFIED,
        /** Stage B: the service answered, but the read-back did not match (see detail). */
        NOT_VERIFIED,
        /** Stage B: the service did not take the trigger's off write, so ADB was not restarted. */
        TRIGGER_STUCK,
        /** Stage B: nothing written, because the caller's check said it was no longer needed. */
        SKIPPED,
        UNAVAILABLE,
        DENIED,
        TIMEOUT,
        FAILED
    }

    /** Result of one stage: an outcome plus a short detail for diagnostics. */
    public static final class StageResult {
        public final Outcome outcome;
        public final String detail;
        /** Something may have been written: always for a completed write, also for a failure mid-sequence. */
        public final boolean wroteAny;

        public StageResult(Outcome outcome, String detail) {
            this(outcome, detail, outcome == Outcome.SENT || outcome == Outcome.VERIFIED
                    || outcome == Outcome.NOT_VERIFIED || outcome == Outcome.TRIGGER_STUCK);
        }

        public StageResult(Outcome outcome, String detail, boolean wroteAny) {
            this.wroteAny = wroteAny;
            this.outcome = outcome;
            if (detail == null) {
                this.detail = "";
            } else if (detail.length() > 120) {
                this.detail = detail.substring(0, 120);
            } else {
                this.detail = detail;
            }
        }
    }

    private interface BinderOp {
        StageResult run(IBinder binder) throws Exception;
    }

    /**
     * Stage A: ask the OTA test-command Binder to set the Settings-level ADB
     * flag. Does not restart adbd.
     */
    public static StageResult requestAdbEnabledViaOta(Context ctx, long timeoutMs) {
        return withService(ctx, OTA_PACKAGE, OTA_SERVICE, OTA_ACTION, timeoutMs, binder -> {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(OTA_DESCRIPTOR);
                data.writeInt(OTA_CMD_ADB);
                data.writeInt(OTA_VAL_ADB_ENABLED);
                binder.transact(OTA_TRANSACTION_TEST_COMMAND, data, reply, 0);
                reply.readException();
                return new StageResult(Outcome.SENT, "ota enable requested");
            } finally {
                reply.recycle();
                data.recycle();
            }
        });
    }

    /**
     * Stage B: ask the vendor settings service for its property adapter, switch on
     * BYD's classic wireless ADB through it in {@code scope}, and read the
     * properties back ({@link DiLink5ClassicAdbProperties}). adbd restarts if the
     * head unit acts on the trigger. {@link Outcome#VERIFIED} only on an exact
     * read-back. Blocks for about 4 s. Callers: the gated escalation (stage
     * selector allows it, no recording), the owner-triggered classic ADB restart
     * and its automatic fallback. {@code stillNeeded} is checked once the sequence
     * lock is held, just before the first write, so a caller that waited behind
     * another run does not restart adbd a second time; false gives
     * {@link Outcome#SKIPPED}.
     */
    public static StageResult requestClassicAdbViaTsSettings(
            Context ctx, long timeoutMs, DiLink5ClassicAdbProperties.Scope scope,
            BooleanSupplier stillNeeded) {
        final java.util.concurrent.atomic.AtomicBoolean sequenceStarted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        StageResult result = withService(ctx, TS_SETTINGS_PACKAGE, TS_SETTINGS_SERVICE, TS_ADAPTER_DESCRIPTOR,
                timeoutMs, binder -> {
                    IBinder property = propertyAdapter(binder);
                    if (property == null) {
                        return new StageResult(Outcome.FAILED, "null property adapter");
                    }
                    if (!CLASSIC_SEQUENCE_LOCK.tryLock(CLASSIC_LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) {
                        return new StageResult(Outcome.TIMEOUT, "another property sequence is running");
                    }
                    try {
                        if (stillNeeded != null && !stillNeeded.getAsBoolean()) {
                            return new StageResult(Outcome.SKIPPED, "no longer needed");
                        }
                        sequenceStarted.set(true);
                        return toStageResult(DiLink5ClassicAdbProperties.apply(
                                new TsProperties(property), Thread::sleep, scope));
                    } finally {
                        CLASSIC_SEQUENCE_LOCK.unlock();
                    }
                });
        // A failure once the sequence started may have left some properties written.
        return sequenceStarted.get() && !result.wroteAny
                ? new StageResult(result.outcome, result.detail, true) : result;
    }

    /**
     * Passive check that the vendor settings service resolves for Stage B's bind
     * intent. It binds nothing and changes nothing; it decides whether the classic
     * ADB restart is offered and whether its automatic fallback may run.
     */
    public static boolean isClassicAdbServiceAvailable(Context ctx) {
        if (ctx == null) {
            return false;
        }
        try {
            Intent intent = new Intent(TS_ADAPTER_DESCRIPTOR)
                    .setComponent(new ComponentName(TS_SETTINGS_PACKAGE, TS_SETTINGS_SERVICE));
            return ctx.getPackageManager().resolveService(intent, 0) != null;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static StageResult toStageResult(DiLink5ClassicAdbProperties.Outcome applied) {
        switch (applied.status) {
            case VERIFIED:
                return new StageResult(Outcome.VERIFIED, applied.detail);
            case TRIGGER_STUCK:
                return new StageResult(Outcome.TRIGGER_STUCK, applied.detail);
            default:
                return new StageResult(Outcome.NOT_VERIFIED, applied.detail);
        }
    }

    private static IBinder propertyAdapter(IBinder settings) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TS_ADAPTER_DESCRIPTOR);
            data.writeString(TS_ADAPTER_PROPERTY);
            if (!settings.transact(TS_TRANSACTION_GET_ADAPTER, data, reply, 0)) {
                throw new RemoteException("adapter transaction not handled");
            }
            reply.readException();
            return reply.readStrongBinder();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Raw {@code IPropertySettingsService} get/set for {@link DiLink5ClassicAdbProperties}. */
    private static final class TsProperties implements DiLink5ClassicAdbProperties.Properties {
        private final IBinder property;

        TsProperties(IBinder property) {
            this.property = property;
        }

        @Override
        public String get(String key) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(TS_PROPERTY_DESCRIPTOR);
                data.writeString(key);
                if (!property.transact(TS_TRANSACTION_GET_PROPERTY, data, reply, 0)) {
                    throw new RemoteException("get transaction not handled");
                }
                reply.readException();
                return reply.readString();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public void set(String key, String value) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(TS_PROPERTY_DESCRIPTOR);
                data.writeString(key);
                data.writeString(value);
                if (!property.transact(TS_TRANSACTION_SET_PROPERTY, data, reply, 0)) {
                    throw new RemoteException("set transaction not handled");
                }
                reply.readException();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
    }

    /**
     * Read-only probe of the camera daemon's recording state over its localhost
     * status IPC. Returns {@code TRUE} when a camera is recording, {@code FALSE}
     * when none is, and {@code null} when the daemon is unreachable or the reply
     * cannot be parsed (so an unknown state never blocks or forces a decision).
     */
    public static Boolean isCameraDaemonRecording() {
        return isCameraDaemonRecording(false);
    }

    /**
     * With {@code refusedMeansIdle} (automatic restarts), a refused connection (no daemon
     * listening) is {@code FALSE}, while a timeout or unreadable reply stays {@code null}, so a
     * daemon that is alive but not answering is never treated as idle.
     */
    public static Boolean isCameraDaemonRecording(boolean refusedMeansIdle) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", CAMERA_DAEMON_TCP_PORT), 500);
            socket.setSoTimeout(1500);
            PrintWriter writer = new PrintWriter(socket.getOutputStream(), true);
            writer.println("{\"cmd\":\"status\"}");
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream()));
            String line = reader.readLine();
            if (line == null) {
                return null;
            }
            JSONArray recording = new JSONObject(line).optJSONArray("recording");
            return recording != null && recording.length() > 0;
        } catch (java.net.ConnectException refused) {
            return refusedMeansIdle ? Boolean.FALSE : null;
        } catch (Exception unreachableOrUnparseable) {
            return null;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    private static StageResult withService(
            Context ctx, String pkg, String service, String action,
            long timeoutMs, BinderOp op) {
        if (ctx == null) {
            return new StageResult(Outcome.UNAVAILABLE, "no context");
        }
        Intent intent = new Intent();
        if (action != null) {
            intent.setAction(action);
        }
        intent.setComponent(new ComponentName(pkg, service));
        if (ctx.getPackageManager().resolveService(intent, 0) == null) {
            return new StageResult(Outcome.UNAVAILABLE, "unresolved: " + service);
        }

        final CountDownLatch connected = new CountDownLatch(1);
        final AtomicReference<IBinder> binderRef = new AtomicReference<>();
        final ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                binderRef.set(binder);
                connected.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                // Nothing cached; the finally below unbinds.
            }
        };

        boolean bindRequested;
        try {
            bindRequested = ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE);
        } catch (SecurityException denied) {
            safeUnbind(ctx, conn);
            return new StageResult(Outcome.DENIED, "bind denied: " + denied.getMessage());
        }
        if (!bindRequested) {
            safeUnbind(ctx, conn);
            return new StageResult(Outcome.UNAVAILABLE, "bindService returned false");
        }

        try {
            if (!connected.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return new StageResult(Outcome.TIMEOUT, "timed out binding " + service);
            }
            IBinder binder = binderRef.get();
            if (binder == null) {
                return new StageResult(Outcome.FAILED, "null service binder");
            }
            return op.run(binder);
        } catch (SecurityException denied) {
            return new StageResult(Outcome.DENIED, "transact denied: " + denied.getMessage());
        } catch (RemoteException remote) {
            return new StageResult(Outcome.FAILED, "remote: " + remote.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new StageResult(Outcome.FAILED, "interrupted");
        } catch (Exception other) {
            return new StageResult(Outcome.FAILED,
                    other.getClass().getSimpleName() + ": " + other.getMessage());
        } finally {
            safeUnbind(ctx, conn);
        }
    }

    private static void safeUnbind(Context ctx, ServiceConnection conn) {
        try {
            ctx.unbindService(conn);
        } catch (Throwable ignored) {
            // Unbind of a never-bound connection throws; ignore.
        }
    }
}
