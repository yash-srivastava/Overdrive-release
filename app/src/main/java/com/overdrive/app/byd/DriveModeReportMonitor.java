package com.overdrive.app.byd;

import android.content.Context;
import android.os.SystemClock;

import com.overdrive.app.byd.can.CanKey;
import com.overdrive.app.byd.can.OtaFrameBus;
import com.overdrive.app.util.ScratchRoot;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Owns the on-change driving-mode subscription for one vehicle-data collector. */
final class DriveModeReportMonitor {
    private static final Logger LOG = Logger.getLogger(DriveModeReportMonitor.class.getName());
    private static final long RETRY_MS = 10_000L;

    interface Connection {
        boolean needsCleanup();
        void subscribe(Observation observation) throws Exception;
        void unsubscribe() throws Exception;
    }

    // SDK callbacks run under the device's listener-map lock. They only touch their own
    // observation, never the monitor lock which is held during SDK registration/teardown.
    static final class Observation {
        private int mode = DriveModeReport.UNKNOWN;
        private boolean failed;

        synchronized void report(byte[] frame) {
            int reading = DriveModeReport.decode(frame);
            if (reading != DriveModeReport.UNRELATED) mode = reading;
        }

        synchronized void fail() { failed = true; }
        synchronized boolean failed() { return failed; }
        synchronized int mode() { return failed ? DriveModeReport.UNKNOWN : mode; }
    }

    private final Connection connection;
    private final LongSupplier clock;
    private volatile Observation current;
    private boolean closed;
    private long retryAt;

    DriveModeReportMonitor(Context context) {
        this(new SdkConnection(context), SystemClock::elapsedRealtime);
    }

    DriveModeReportMonitor(Connection connection, LongSupplier clock) {
        this.connection = connection;
        this.clock = clock;
    }

    int currentMode() {
        Observation active = current;
        return active == null ? DriveModeReport.UNKNOWN : active.mode();
    }

    synchronized void setAccOn(boolean on) {
        if (closed) return;
        Observation previous = current;
        if (on && previous != null && !previous.failed()) return;
        current = null;
        long now = clock.getAsLong();
        if (previous == null && now < retryAt) return;
        try {
            if (connection.needsCleanup()) connection.unsubscribe();
            if (on) {
                Observation next = new Observation();
                connection.subscribe(next);
                if (next.failed()) throw new IOException("receiver failed during registration");
                current = next;
            }
            retryAt = 0;
        } catch (Exception | LinkageError unavailable) {
            retryAt = now + RETRY_MS;
            LOG.log(Level.FINE, "Vehicle report unavailable", unavailable);
            release();
        }
    }

    synchronized void close() {
        closed = true;
        current = null;
        release();
    }

    /**
     * The SDK's queued events were dropped (BydDispatchWatch): a mode change frame may have gone with them. The mode
     * reads unknown until the next power update subscribes afresh, and the first frame of that brings the current mode.
     * Any thread.
     */
    void onSdkEventsDropped() {
        Observation active = current;
        if (active != null) active.fail();
    }

    private void release() {
        try {
            if (connection.needsCleanup()) connection.unsubscribe();
        } catch (Exception | LinkageError unavailable) {
            LOG.log(Level.FINE, "Vehicle report cleanup pending", unavailable);
        }
    }

    static final class SdkConnection implements Connection {
        private static final List<CanKey> REPORT = Collections.singletonList(new CanKey(0x342, 0));
        private final Context context;
        private final OtaFrameBus bus;
        private final Supplier<Object> vehicleData;
        // The table may survive its shell-owned collector process. Reconcile only the
        // entry we added, including after losing a table acknowledgement or restarting.
        private final File tableMarker;
        private Object tableDevice;
        private Method sendTable;
        private OtaFrameBus.Attachment reports;
        private boolean tablePending;

        SdkConnection(Context context) {
            this(context, OtaFrameBus.shared, () -> BydDeviceHelper.getDevice(
                    "android.hardware.bydauto.vehicledata.BYDAutoVehicleDataDevice", context),
                    ScratchRoot.file("overdrive_drive_mode_table.pending"));
        }

        SdkConnection(Context context, OtaFrameBus bus, Supplier<Object> vehicleData, File tableMarker) {
            this.context = context;
            this.bus = bus;
            this.vehicleData = vehicleData;
            this.tableMarker = tableMarker;
            tablePending = tableMarker.exists();
        }

        @Override public boolean needsCleanup() { return tablePending || reports != null; }

        private void openTable() throws Exception {
            if (tableDevice != null && sendTable != null) return;
            Object device = vehicleData.get();
            if (device == null) throw new IOException("vehicle-data device unavailable");
            sendTable = device.getClass().getMethod("sendRegisterTable", int.class, byte[].class);
            tableDevice = device;
        }

        private void updateTable(byte action) throws Exception {
            openTable();
            // Big-endian report ID, two selectors, change notification, add/remove.
            byte[] entry = {0, 0, 3, 0x42, 0, 0, 1, action};
            Object result = sendTable.invoke(tableDevice, 1, entry);
            if (!Integer.valueOf(0).equals(result)) throw new IOException("table rejected");
        }

        @Override public void subscribe(Observation sample) throws Exception {
            openTable();
            // The process shares one report listener; it hands this monitor only its own ID.
            reports = bus.attach(context, REPORT, new OtaFrameBus.Client() {
                @Override public void onFrame(byte[] frame) { sample.report(frame); }
                @Override public void onError() { sample.fail(); }
            });
            // A previous collector in this process may have finished cleanup since
            // construction, or left its owned record after a failed shutdown.
            if (!tableMarker.createNewFile()) {
                tablePending = true;
                throw new IOException("previous table entry pending cleanup");
            }
            tablePending = true;
            updateTable((byte) 1);
        }

        @Override public void unsubscribe() throws Exception {
            try {
                if (tablePending) {
                    updateTable((byte) 2);
                    if (!tableMarker.delete() && tableMarker.exists()) {
                        throw new IOException("table marker retained");
                    }
                    tablePending = false;
                }
            } finally {
                tableDevice = null;
                sendTable = null;
                if (reports != null) {
                    reports.close();
                    reports = null;
                }
            }
        }
    }
}
