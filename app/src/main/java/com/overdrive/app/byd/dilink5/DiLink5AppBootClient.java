package com.overdrive.app.byd.dilink5;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * DiLink 5 auto-start: the vendor settings service's {@code appBoot} list (per-app boot switch).
 *
 * <p>Raw Parcel against {@code com.ts.appservice.settings}, like {@code DiLink5DmsSettingsClient}:
 * binding needs an app process (the shell daemon is refused), and the SDK wrapper hides every
 * failure behind a plain {@code false}. The transaction codes come from one firmware build.
 * Call off the main thread: the connection is delivered there. Binds, transacts, unbinds.
 */
public final class DiLink5AppBootClient {

    private static final String SETTINGS_PACKAGE = "com.ts.appservice.settings";
    private static final String SETTINGS_SERVICE = "com.ts.appservice.settings.SettingsService";
    /** Interface token of the root adapter service; also the bind action the service filters on. */
    private static final String ADAPTER_DESCRIPTOR = "com.ts.lib.settings.ISettingsAdapterService";
    /** {@code ISettingsAdapterService}: {@code IBinder getSettingsAdapterService(String name)}. */
    private static final int TX_GET_ADAPTER = 2;
    private static final String ADAPTER_APP_BOOT = "appBoot";

    private static final String APP_BOOT_DESCRIPTOR = "com.ts.lib.settings.boot.IAppBootSettingsService";
    /** {@code List<BootApp> getStartupAppList()}; a BootApp is (String package, boolean enable). */
    private static final int TX_GET_LIST = 1;
    /** {@code boolean getStartupAppEnable(String)}. */
    private static final int TX_GET_ENABLE = 2;
    /** {@code int setStartupAppEnable(String, boolean)}. */
    private static final int TX_SET_ENABLE = 3;

    /** More entries than any head unit has apps: a larger count means the reply is not a list. */
    private static final int MAX_LIST = 2000;
    private static final int MAX_DETAIL = 160;

    private DiLink5AppBootClient() {}

    /** Whether the package's boot switch reads on afterwards, and a one-line reason for the log. */
    public static final class Result {
        public final boolean enabled;
        public final String detail;

        Result(boolean enabled, String detail) {
            this.enabled = enabled;
            this.detail = oneLine(detail);
        }

        @Override
        public String toString() {
            return (enabled ? "on: " : "off: ") + detail;
        }
    }

    /** Reads the package's boot switch and turns it on if it is off; never throws. */
    public static Result enable(Context context, String packageName, long timeoutMs) {
        if (context == null || packageName == null || packageName.isEmpty()) {
            return new Result(false, "no context");
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return new Result(false, "called on the main thread");
        }
        Intent intent = new Intent(ADAPTER_DESCRIPTOR)
                .setComponent(new ComponentName(SETTINGS_PACKAGE, SETTINGS_SERVICE));
        try {
            if (context.getPackageManager().resolveService(intent, 0) == null) {
                return new Result(false, "settings service not found");
            }
        } catch (Throwable t) {
            return new Result(false, "resolve failed: " + describe(t));
        }

        final CountDownLatch connected = new CountDownLatch(1);
        final AtomicReference<IBinder> binderRef = new AtomicReference<>();
        final ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                binderRef.set(binder);
                connected.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                // Nothing cached; the finally below unbinds.
            }

            @Override
            public void onNullBinding(ComponentName name) {
                connected.countDown(); // the service returned no binder for this intent
            }
        };
        try {
            if (!context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
                safeUnbind(context, connection);
                return new Result(false, "bind refused");
            }
        } catch (Throwable t) {
            safeUnbind(context, connection);
            return new Result(false, "bind denied: " + describe(t));
        }

        try {
            if (!connected.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return new Result(false, "bind timed out");
            }
            IBinder root = binderRef.get();
            if (root == null) return new Result(false, "no service binder");
            IBinder appBoot = adapter(root);
            if (appBoot == null) return new Result(false, "no appBoot adapter");
            if (isEnabled(appBoot, packageName)) return new Result(true, "already on");
            int rc = setEnabled(appBoot, packageName);
            if (isEnabled(appBoot, packageName)) return new Result(true, "turned on (rc=" + rc + ")");
            return new Result(false, "refused (rc=" + rc + "; " + listing(appBoot, packageName) + ")");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Result(false, "interrupted");
        } catch (Throwable t) {
            return new Result(false, describe(t));
        } finally {
            safeUnbind(context, connection);
        }
    }

    /** "listed, off (of 42)", "not listed (of 42)" or why the list could not be read. */
    static String describeListing(int count, int index, boolean enabled) {
        if (count < 0) return "no list";
        if (index < 0) return "not listed (of " + count + ")";
        return "listed, " + (enabled ? "on" : "off") + " (of " + count + ")";
    }

    /** One short line, safe for the daemon log. */
    static String oneLine(String text) {
        if (text == null || text.isEmpty()) return "unknown";
        String flat = text.replaceAll("[\\p{Cntrl}]+", " ").trim();
        return flat.length() > MAX_DETAIL ? flat.substring(0, MAX_DETAIL) : flat;
    }

    private static IBinder adapter(IBinder root) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(ADAPTER_DESCRIPTOR);
            data.writeString(ADAPTER_APP_BOOT);
            root.transact(TX_GET_ADAPTER, data, reply, 0);
            reply.readException();
            return reply.readStrongBinder();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static boolean isEnabled(IBinder appBoot, String packageName) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(APP_BOOT_DESCRIPTOR);
            data.writeString(packageName);
            appBoot.transact(TX_GET_ENABLE, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static int setEnabled(IBinder appBoot, String packageName) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(APP_BOOT_DESCRIPTOR);
            data.writeString(packageName);
            data.writeInt(1);
            appBoot.transact(TX_SET_ENABLE, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Where the package sits in the boot list, for the log only. */
    private static String listing(IBinder appBoot, String packageName) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(APP_BOOT_DESCRIPTOR);
            appBoot.transact(TX_GET_LIST, data, reply, 0);
            reply.readException();
            int count = reply.readInt();
            if (count < 0 || count > MAX_LIST) return describeListing(-1, -1, false);
            int index = -1;
            boolean enabled = false;
            for (int i = 0; i < count; i++) {
                if (reply.readInt() == 0) continue; // null entry
                String pkg = reply.readString();
                boolean on = reply.readInt() != 0;
                if (index < 0 && packageName.equals(pkg)) {
                    index = i;
                    enabled = on;
                }
            }
            return describeListing(count, index, enabled);
        } catch (Throwable t) {
            return "list unreadable: " + describe(t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        return t.getClass().getSimpleName() + (message == null ? "" : " " + message);
    }

    private static void safeUnbind(Context context, ServiceConnection connection) {
        try {
            context.unbindService(connection);
        } catch (Throwable ignored) {
            // Unbinding a connection that never bound throws.
        }
    }
}
