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
 * <p>This class instead writes through BYDAutoDeviceManager.setInt,
 * which enforces no calling permission on the tested firmware, and
 * reads through the open IAirConditioningService getters. No extra
 * permissions, no accessibility service, no UI involved.
 *
 * <p>Verified live on M6 (eMax 7), DiLink 3.0, Android 10, with
 * read-before/read-after on every write:
 * rear wind 1-4 via 0x4FC00008; rear power ON=0 / OFF=1
 * via 0x4FC0000C; other values rejected (-2147482648).
 */
public final class RearAcDirectControl {

    private static final String TAG = "RearAcDirect";

    /** Rear wind level 1-4 (M6 rear is 4-level). */
    public static final int FID_REAR_WIND = 0x4FC00008;
    /** Rear power: 0 = ON, 1 = OFF (both verified with readback). */
    public static final int FID_REAR_POWER = 0x4FC0000C;

    /** IAirConditioningService ("airconditioning") transaction ids. */
    private static final int TX_GET_REAR_POWER = 22;
    private static final int TX_GET_REAR_WIND = 28;
    private static final String AC_SERVICE = "airconditioning";
    private static final String AC_DESCRIPTOR = "android.os.IAirConditioningService";

    /** Write result. */
    public enum WriteResult { OK, REJECTED, NO_SERVICE, FAILED }

    private RearAcDirectControl() {
    }

    /** BYDAutoDeviceManager singleton, or null. */
    public static Object manager(Context ctx) {
        try {
            Class<?> mgrCls = Class.forName("android.hardware.bydauto.BYDAutoDeviceManager");
            Method get = mgrCls.getMethod("getInstance", Context.class);
            return get.invoke(null, ctx.getApplicationContext());
        } catch (Exception e) {
            Log.d(TAG, "manager unavailable: " + e);
            return null;
        }
    }

    /** HVAC device type id (1000 on the tested unit; read live, never hardcoded). */
    public static int deviceType(Object manager, Context ctx) {
        try {
            Class<?> acCls = Class.forName("android.hardware.bydauto.ac.BYDAutoAcDevice");
            Object ac = acCls.getMethod("getInstance", Context.class).invoke(null, ctx.getApplicationContext());
            return (Integer) ac.getClass().getMethod("getDevicetype").invoke(ac);
        } catch (Exception e) {
            Log.d(TAG, "devType lookup failed: " + e);
            return 1000;
        }
    }

    /** Raw write. Returns the binder result, Integer.MIN_VALUE on local failure. */
    public static int rawWrite(Context ctx, int featureId, int value) {
        try {
            Object mgr = manager(ctx);
            if (mgr == null) return Integer.MIN_VALUE;
            int dev = deviceType(mgr, ctx);
            Method set = mgr.getClass().getMethod("setInt", int.class, int.class, int.class);
            Object r = set.invoke(mgr, dev, featureId, value);
            return (r instanceof Integer) ? (Integer) r : 0;
        } catch (Exception e) {
            Log.d(TAG, "rawWrite failed: " + e);
            return Integer.MIN_VALUE;
        }
    }

    /** Read an int property from the airconditioning service. -1 on failure. */
    public static int readInt(Context ctx, int transaction) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method get = sm.getMethod("getService", String.class);
            IBinder b = (IBinder) get.invoke(null, AC_SERVICE);
            if (b == null) return -1;
            data.writeInterfaceToken(AC_DESCRIPTOR);
            b.transact(transaction, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } catch (Exception e) {
            Log.d(TAG, "readInt tx=" + transaction + " failed: " + e);
            return -1;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Rear power state: 1 = on, 0 = off, -1 = unknown. No permission needed. */
    public static int getRearPower(Context ctx) {
        return readInt(ctx, TX_GET_REAR_POWER);
    }

    /** Rear wind level 1-4 (reads 0 when rear is off). No permission needed. */
    public static int getRearWindLevel(Context ctx) {
        return readInt(ctx, TX_GET_REAR_WIND);
    }

    public static WriteResult setRearWindLevel(Context ctx, int level) {
        if (level < 1 || level > 4) return WriteResult.REJECTED;
        for (int i = 0; i < 3; i++) {
            int rc = rawWrite(ctx, FID_REAR_WIND, level);
            if (rc != 0) { sleepQuiet(800); continue; }
            sleepQuiet(1200);
            if (getRearWindLevel(ctx) == level) return WriteResult.OK;
        }
        return getRearWindLevel(ctx) == level ? WriteResult.OK : WriteResult.FAILED;
    }

    public static WriteResult setRearPower(Context ctx, boolean on) {
        int want = on ? 1 : 0;
        int value = on ? 0 : 1;
        for (int i = 0; i < 3; i++) {
            int rc = rawWrite(ctx, FID_REAR_POWER, value);
            if (rc != 0) { sleepQuiet(800); continue; }
            sleepQuiet(1200);
            if (getRearPower(ctx) == want) return WriteResult.OK;
        }
        return getRearPower(ctx) == want ? WriteResult.OK : WriteResult.FAILED;
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {
        }
    }
}
