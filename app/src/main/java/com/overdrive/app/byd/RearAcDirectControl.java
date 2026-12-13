package com.overdrive.app.byd;

import android.content.Context;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import java.lang.reflect.Method;

/**
 * Direct rear-HVAC control for BYD DiLink head units.
 *
 * <p>The obvious paths are signature-walled on stock firmware:
 * IAirConditioningService.process* always denies third-party callers
 * (unregistered permission, verified even for shell uid 2000), and the
 * named BYDAutoAcDevice.set* methods require signature BYDAUTO_AC_*.
 *
 * <p>This class writes through the generic {@code set(1000, id, value)} path
 * (see {@link BydDeviceHelper#sendSetCommand}), which enforces no calling-uid
 * check on the tested firmware, and reads through the open
 * {@code BYDAutoAcDevice.getRearAc*} getters (no signature for getters).
 * Raw {@code IAirConditioningService} transaction ids are only a fallback:
 * they change between firmware versions. No extra permissions, no
 * accessibility service, no UI involved.
 *
 * <p>Verified live with read-before/read-after on every write:
 * <ul>
 *   <li>M6 (eMax 7), DiLink 3.0, Android 10, plain third-party UID:
 *       rear wind 1-4 via 0x4FC00008; rear power ON=0 / OFF=1 via 0x4FC0000C;
 *       other values rejected (-2147482648).</li>
 * </ul>
 * Other models/firmwares should re-run the same verify loop on first use —
 * the setters below already do that by design.
 */
public final class RearAcDirectControl {

    private static final String TAG = "RearAcDirect";

    /** Write result. */
    public enum WriteResult { OK, REJECTED, NO_SERVICE, FAILED }

    private RearAcDirectControl() {
    }

    /** HVAC device type id (1000 on the tested unit; read live, never hardcoded). */
    public static int deviceType(Context ctx) {
        try {
            Class<?> acCls = Class.forName("android.hardware.bydauto.ac.BYDAutoAcDevice");
            Object ac = acCls.getMethod("getInstance", Context.class).invoke(null, ctx.getApplicationContext());
            return (Integer) ac.getClass().getMethod("getDevicetype").invoke(ac);
        } catch (Exception e) {
            Log.d(TAG, "devType lookup failed: " + e);
            return 1000;
        }
    }

    /**
     * Rear power state: 1 = on, 0 = off, -1 = unknown. Prefers the
     * {@code BYDAutoAcDevice.getRearAcStartState()} getter; falls back to the
     * raw service transaction (22 on the tested firmware). No permission needed.
     */
    public static int getRearPower(Context ctx) {
        int viaGetter = callRearGetter(ctx, "getRearAcStartState");
        if (viaGetter == 0 || viaGetter == 1) return viaGetter;
        return readServiceInt(22);
    }

    /**
     * Rear wind level 1-4 (reads 0 while rear is off). Prefers
     * {@code getRearAcWindLevel()}; falls back to raw transaction 28.
     * No permission needed.
     */
    public static int getRearWindLevel(Context ctx) {
        int viaGetter = callRearGetter(ctx, "getRearAcWindLevel");
        if (viaGetter >= 0 && viaGetter <= 4) return viaGetter;
        return readServiceInt(28);
    }

    /** True when the rear readback answers on this head unit. Gates availability. */
    public static boolean isSupported(Context ctx) {
        return getRearPower(ctx) == 0 || getRearPower(ctx) == 1;
    }

    public static WriteResult setRearWindLevel(Context ctx, int level) {
        if (level < BydDataCollector.REAR_AC_FAN_LEVEL_MIN
                || level > BydDataCollector.REAR_AC_FAN_LEVEL_MAX) return WriteResult.REJECTED;
        int id = BydFeatureIds.AC_REAR_WIND_LEVEL_SET;
        if (!BydFeatureIds.isResolved(id) || id == 0) return WriteResult.NO_SERVICE;
        for (int i = 0; i < 3; i++) {
            int rc = rawWrite(ctx, id, level);
            if (rc != 0) { sleepQuiet(800); continue; }
            sleepQuiet(1200);
            if (getRearWindLevel(ctx) == level) return WriteResult.OK;
        }
        return getRearWindLevel(ctx) == level ? WriteResult.OK : WriteResult.FAILED;
    }

    /**
     * Set rear power. Verified mapping on DiLink 3.0 M6: 0 = ON, 1 = OFF
     * for the write; the getter reads back 1 = on, 0 = off.
     */
    public static WriteResult setRearPower(Context ctx, boolean on) {
        int id = BydFeatureIds.AC_REAR_POWER_STATE_SET;
        if (!BydFeatureIds.isResolved(id) || id == 0) return WriteResult.NO_SERVICE;
        int want = on ? 1 : 0;
        int value = on ? 0 : 1;
        for (int i = 0; i < 3; i++) {
            int rc = rawWrite(ctx, id, value);
            if (rc != 0) { sleepQuiet(800); continue; }
            sleepQuiet(1200);
            if (getRearPower(ctx) == want) return WriteResult.OK;
        }
        return getRearPower(ctx) == want ? WriteResult.OK : WriteResult.FAILED;
    }

    /** Raw write via BYDAutoDeviceManager.setInt. Returns binder result. */
    static int rawWrite(Context ctx, int featureId, int value) {
        try {
            Class<?> mgrCls = Class.forName("android.hardware.bydauto.BYDAutoDeviceManager");
            Method get = mgrCls.getMethod("getInstance", Context.class);
            Object mgr = get.invoke(null, ctx.getApplicationContext());
            if (mgr == null) return Integer.MIN_VALUE;
            int dev = deviceType(ctx);
            Method set = mgr.getClass().getMethod("setInt", int.class, int.class, int.class);
            Object r = set.invoke(mgr, dev, featureId, value);
            return (r instanceof Integer) ? (Integer) r : 0;
        } catch (Exception e) {
            Log.d(TAG, "rawWrite failed: " + e);
            return Integer.MIN_VALUE;
        }
    }

    /** BYDAutoAcDevice rear getter (getRearAcStartState / getRearAcWindLevel). -1 on miss. */
    private static int callRearGetter(Context ctx, String method) {
        try {
            Class<?> acCls = Class.forName("android.hardware.bydauto.ac.BYDAutoAcDevice");
            Object ac = acCls.getMethod("getInstance", Context.class)
                    .invoke(null, ctx.getApplicationContext());
            if (ac == null) return -1;
            Object v = ac.getClass().getMethod(method).invoke(ac);
            if (v instanceof Number) return ((Number) v).intValue();
            return -1;
        } catch (Exception e) {
            Log.d(TAG, method + " getter miss: " + e);
            return -1;
        }
    }

    /** Raw IAirConditioningService int read. -1 on failure. Firmware-dependent: fallback only. */
    private static int readServiceInt(int transaction) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method get = sm.getMethod("getService", String.class);
            IBinder b = (IBinder) get.invoke(null, "airconditioning");
            if (b == null) return -1;
            data.writeInterfaceToken("android.os.IAirConditioningService");
            b.transact(transaction, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } catch (Exception e) {
            Log.d(TAG, "readServiceInt tx=" + transaction + " failed: " + e);
            return -1;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {
        }
    }
}
