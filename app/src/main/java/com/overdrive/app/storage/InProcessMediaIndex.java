package com.overdrive.app.storage;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The Binder calls `am broadcast` and `content insert` make for a clip, sent from this process as the shell
 * (getContentProviderExternal as in CarPropertyBridge), so indexing a clip starts no Java VM.
 */
final class InProcessMediaIndex implements StorageManager.MediaIndexer {
    static final InProcessMediaIndex INSTANCE = new InProcessMediaIndex();

    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final int SHELL_UID = 2000;
    private static final String SCAN_ACTION = "android.intent.action.MEDIA_SCANNER_SCAN_FILE";
    private static final String VIDEO_URI = "content://media/external/video/media";
    private static final String MEDIA_AUTHORITY = "media";
    // What `am broadcast` sends: its @hide shell flag, OP_NONE, the current user.
    private static final int FLAG_RECEIVER_FROM_SHELL = 0x00400000;
    private static final int APP_OP_NONE = -1;
    private static final int USER_CURRENT = -2;
    // `content insert` defaults to the system user.
    private static final int USER_SYSTEM = 0;
    private static final long SCAN_POLL_MS = 100L;
    private static final AtomicBoolean releaseFailureLogged = new AtomicBoolean();

    private InProcessMediaIndex() {
    }

    @Override
    public boolean scanBroadcast(String path, long timeoutMs) throws Exception {
        bypassHiddenApi();
        Object am = activityManager();
        Method send = null;
        for (Method m : Class.forName("android.app.IActivityManager").getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if ("broadcastIntent".equals(m.getName()) && p.length == 13 && p[1] == Intent.class
                    && p[10] == boolean.class && p[11] == boolean.class && p[12] == int.class) {
                send = m;
                break;
            }
        }
        if (send == null) throw new NoSuchMethodException("IActivityManager.broadcastIntent");

        Intent intent = new Intent(SCAN_ACTION, Uri.parse("file://" + path));
        intent.addFlags(FLAG_RECEIVER_FROM_SHELL);
        Finished finished = new Finished();
        Object resultTo = Class.forName("android.content.IIntentReceiver$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, finished);
        // Ordered, with a result receiver, as `am broadcast` waits for "Broadcast completed".
        Object result = call(send, am, null, intent, null, resultTo, 0, null, null, null,
                APP_OP_NONE, null, true, false, USER_CURRENT);
        if (!(result instanceof Integer) || (Integer) result != 0) {
            throw new IllegalStateException("broadcastIntent returned " + result);
        }
        return finished.done.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void insertVideo(String path, long scanWaitMs) throws Exception {
        bypassHiddenApi();
        String callingPackage = callingPackageFor(Process.myUid());
        if (callingPackage == null) throw new IllegalStateException("not the shell uid");
        Object am = activityManager();
        Class<?> iam = Class.forName("android.app.IActivityManager");
        Method get = iam.getMethod("getContentProviderExternal",
                String.class, int.class, IBinder.class, String.class);
        IBinder token = new Binder();
        Object holder = call(get, am, MEDIA_AUTHORITY, USER_SYSTEM, token, "MediaIndex");
        if (holder == null) throw new IllegalStateException("media provider not found");
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            if (provider == null) throw new IllegalStateException("media provider not published");
            Class<?> icp = Class.forName("android.content.IContentProvider");
            Method query = null;
            for (Method m : icp.getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if ("query".equals(m.getName()) && p.length == 5 && p[0] == String.class
                        && p[1] == Uri.class && p[2] == String[].class && p[3] == Bundle.class) {
                    query = m;
                    break;
                }
            }
            if (query == null) throw new NoSuchMethodException("IContentProvider.query");
            Method insert = icp.getMethod("insert", String.class, Uri.class, ContentValues.class);
            Uri videos = Uri.parse(videoUri(path, android.os.Build.VERSION.SDK_INT));
            Bundle byPath = new Bundle();
            byPath.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "_data=?");
            byPath.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{path});
            Method byPathQuery = query;
            // A row inserted mid-scan fails the scanner's own insert and the scanner then deletes it:
            // insert only if the broadcast's scan has not added the row.
            if (scannedWithin(() -> hasRow(byPathQuery, provider, callingPackage, videos, byPath),
                    scanWaitMs, SCAN_POLL_MS)) {
                return;
            }
            ContentValues values = new ContentValues();
            values.put("_data", path);
            call(insert, provider, callingPackage, videos, values);
        } finally {
            release(iam, am, token);
        }
    }

    /** Android 10's synthetic external collection inserts into primary storage, not the card. */
    static String videoUri(String path, int sdkInt) {
        if (sdkInt >= 29 && path != null && path.startsWith("/storage/")) {
            int end = path.indexOf('/', "/storage/".length());
            if (end > 0) {
                String volume = path.substring("/storage/".length(), end);
                // Public FAT/exFAT volumes and full filesystem UUIDs; never treat emulated or self
                // as a removable volume. MediaStore normalizes filesystem UUIDs to lowercase.
                if (volume.matches("(?i)[0-9a-f]{4}-[0-9a-f]{4}|[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                    return "content://media/" + volume.toLowerCase(Locale.ROOT) + "/video/media";
                }
            }
        }
        return VIDEO_URI;
    }

    interface RowCheck {
        boolean exists() throws Exception;
    }

    /** Checks every {@code pollMs} for up to {@code waitMs}; true as soon as the row is there. */
    static boolean scannedWithin(RowCheck row, long waitMs, long pollMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        while (!row.exists()) {
            long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (leftMs <= 0) return false;
            Thread.sleep(Math.min(pollMs, leftMs));
        }
        return true;
    }

    private static boolean hasRow(Method query, Object provider, String callingPackage, Uri uri, Bundle args)
            throws Exception {
        Object cursor = call(query, provider, callingPackage, uri, new String[]{"_id"}, args, null);
        if (!(cursor instanceof Cursor)) throw new IllegalStateException("media query returned " + cursor);
        try (Cursor c = (Cursor) cursor) {
            return c.getCount() > 0;
        }
    }

    /** The calling package `content` sends from the shell uid; null for any other uid (the command runs). */
    static String callingPackageFor(int uid) {
        return uid == SHELL_UID ? SHELL_PACKAGE : null;
    }

    private static void release(Class<?> iam, Object am, IBinder token) {
        try {
            try {
                iam.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                        .invoke(am, MEDIA_AUTHORITY, token, USER_SYSTEM);
            } catch (NoSuchMethodException e) {
                iam.getMethod("removeContentProviderExternal", String.class, IBinder.class)
                        .invoke(am, MEDIA_AUTHORITY, token);
            }
        } catch (Throwable t) {
            // the insert stands; AMS drops the hold when this process dies
            if (releaseFailureLogged.compareAndSet(false, true)) {
                StorageManager.logWarn("video-insert: media provider hold not released (kept until the daemon exits): "
                        + StorageManager.describeThrowable(t));
            }
        }
    }

    private static Object activityManager() throws Exception {
        Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        if (am == null) throw new IllegalStateException("no activity manager");
        return am;
    }

    private static void bypassHiddenApi() {
        try {
            if (!com.overdrive.app.shell.HiddenApiBypass.INSTANCE.isBypassed()) {
                com.overdrive.app.shell.HiddenApiBypass.INSTANCE.bypass();
            }
        } catch (Throwable ignored) {
            // a blocked call below throws and the shell command runs instead
        }
    }

    private static Object call(Method m, Object target, Object... args) throws Exception {
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        }
    }

    /** The broadcast's result receiver: AMS calls its one method, performReceive, when the broadcast is done. */
    private static final class Finished extends Binder {
        final CountDownLatch done = new CountDownLatch(1);

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
            done.countDown();
            return true;
        }
    }
}
