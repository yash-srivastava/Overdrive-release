package com.overdrive.app.byd.dilink5;

import android.content.Context;

import com.overdrive.app.logging.DaemonLogger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the vehicle SDK's own link to the car adapter service up in the app process.
 *
 * <p>{@code CarAdapterManager} is one shared instance that announces its connection only as it binds. The SDK's
 * {@code TsManagerImpl} never asks whether it is already bound, so a connection made before it exists leaves every
 * SDK getter at 0 and every listener silent until the app restarts.
 */
public final class DiLink5SdkLink {
    private static final DaemonLogger logger = DaemonLogger.getInstance("DiLink5SdkLink");
    private static final String SDK_MANAGER = "android.hardware.bydauto.TsManagerImpl";
    private static final String CAR_MANAGER = "com.ts.lib.caradapter.CarAdapterManager";

    /** Checks in a row that must find the link missed: a normal connection is briefly in that state too. */
    static final int MISSED_CHECKS = 3;

    private static int missedChecks;

    private DiLink5SdkLink() {}

    /** Creates the SDK's manager, so it hears the connection its caller is about to make. Never throws. */
    public static void prepare(Context context) {
        try {
            Dilink5SdkInjector.ensure(context);
            sdkManager(context);
        } catch (Throwable unavailable) {
            logger.debug("SDK link not prepared: " + unavailable);
        }
    }

    /**
     * One periodic check: when the shared connection is up and the SDK's manager missed it, passes the connection on
     * to the SDK. Returns true when that brought the link up. Never throws.
     */
    public static synchronized boolean check(Context context) {
        try {
            Object sdk = sdkManager(context);
            Object car = instance(CAR_MANAGER, context);
            if (sdk == null || car == null || connected(sdk)
                    || !Boolean.TRUE.equals(car.getClass().getMethod("isServiceBound").invoke(car))) {
                missedChecks = 0;
                return false;
            }
            if (++missedChecks < MISSED_CHECKS) return false;
            missedChecks = 0;
            for (Object listener : listenersOf(car)) {
                if (!listener.getClass().getName().startsWith(SDK_MANAGER + "$")) continue;
                Method changed = listener.getClass().getMethod("onBinderStateChanged", boolean.class);
                changed.setAccessible(true);
                changed.invoke(listener, true);
            }
            boolean up = connected(sdk);
            logger.warn("SDK link had missed the car adapter connection; " + (up ? "restored" : "still down"));
            return up;
        } catch (Throwable unavailable) {
            missedChecks = 0;
            logger.debug("SDK link check failed: " + unavailable);
            return false;
        }
    }

    private static Object sdkManager(Context context) throws Exception {
        return instance(SDK_MANAGER, context);
    }

    private static Object instance(String type, Context context) throws Exception {
        if (context == null) return null;
        Context app = context.getApplicationContext();
        return Class.forName(type, true, DiLink5SdkLink.class.getClassLoader())
                .getMethod("getInstance", Context.class).invoke(null, app != null ? app : context);
    }

    private static boolean connected(Object sdk) throws Exception {
        return Boolean.TRUE.equals(sdk.getClass().getMethod("isConnected").invoke(sdk));
    }

    private static List<Object> listenersOf(Object car) throws Exception {
        Field field = car.getClass().getDeclaredField("mServiceListeners");
        field.setAccessible(true);
        return new ArrayList<>((List<?>) field.get(car));
    }
}
