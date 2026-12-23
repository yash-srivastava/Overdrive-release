package com.overdrive.app.network;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stops the Wi-Fi hotspot as the shell user and says what Android answered (#2524). From Android 11 on,
 * {@code stopTethering} drops a refusal without telling its caller, so the app process only sees that the
 * hotspot is still on. The daemon's shell user holds the tethering permission, and the tethering service's
 * own binder does report a result. Daemon only.
 */
public final class ShellTethering {
    /** Android gave no result in time. */
    public static final int NO_ANSWER = -1;
    /** Android's TETHER_ERROR_NO_ERROR: the stop was accepted. */
    public static final int STOPPED = 0;

    private static final int TETHERING_WIFI = 0;
    private static final String LISTENER = "android.net.IIntResultListener";

    private ShellTethering() {}

    /** Asks for the stop and waits up to {@code timeoutMs} for Android's result code. */
    public static int stopWifi(long timeoutMs) throws Exception {
        IBinder service = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "tethering");
        if (service == null) throw new IllegalStateException("no tethering service");
        Object tethering = Class.forName("android.net.ITetheringConnector$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, service);

        CountDownLatch answered = new CountDownLatch(1);
        AtomicInteger result = new AtomicInteger(NO_ANSWER);
        Binder callback = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
                data.enforceInterface(LISTENER);
                result.set(data.readInt());
                answered.countDown();
                return true;
            }
        };
        Class<?> listenerType = Class.forName(LISTENER);
        Object listener = Proxy.newProxyInstance(listenerType.getClassLoader(), new Class<?>[] {listenerType},
                (proxy, method, args) -> "asBinder".equals(method.getName()) ? callback : null);

        Method stop = null;
        for (Method m : tethering.getClass().getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("stopTethering") && p.length >= 3 && p[0] == int.class
                    && p[p.length - 1] == listenerType) {
                stop = m;
                break;
            }
        }
        if (stop == null) throw new NoSuchMethodException("stopTethering");
        // Android 11: (type, package, listener). Android 12 and later add the caller's attribution tag.
        if (stop.getParameterTypes().length == 3) {
            stop.invoke(tethering, TETHERING_WIFI, "com.android.shell", listener);
        } else {
            stop.invoke(tethering, TETHERING_WIFI, "com.android.shell", null, listener);
        }
        answered.await(timeoutMs, TimeUnit.MILLISECONDS);
        return result.get();
    }
}
