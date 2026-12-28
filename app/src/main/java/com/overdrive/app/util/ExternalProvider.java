package com.overdrive.app.util;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Reads another app's provider the way a shell-UID process can. The daemon's ActivityThread is not attached to the
 * activity manager, so a plain ContentResolver is refused ("Unable to find app for caller");
 * {@code IActivityManager.getContentProviderExternal}, which the shell UID may use, reaches the same provider. The
 * reference is released at once.
 */
public final class ExternalProvider {
    private static final String TAG = "ExternalProvider";
    /** The shell UID's package: the provider checks that the caller's name is its own. */
    private static final String SHELL = "com.android.shell";

    private ExternalProvider() {}

    /**
     * {@code column} of the first row of {@code uri} where {@code selection} with {@code args} holds, as an int; null
     * without such a row or column. Blocks. Throws when the provider can't be reached.
     */
    public static Integer queryInt(Uri uri, String selection, String[] args, String column) throws Exception {
        try {
            com.overdrive.app.shell.HiddenApiBypass.INSTANCE.bypass();
        } catch (Throwable ignored) {
            // The daemon normally lifts the restriction at startup.
        }
        String authority = uri.getAuthority();
        Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        if (am == null) throw new IllegalStateException("no activity manager");
        IBinder token = new Binder();
        Object holder = acquire(am, authority, token);
        Object provider = holder != null ? holder.getClass().getField("provider").get(holder) : null;
        if (provider == null) throw new IllegalStateException("provider " + authority + " not available");
        try {
            Bundle query = new Bundle();
            query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
            query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args);
            try (Cursor c = query(provider, uri, query)) {
                if (c == null || !c.moveToFirst()) return null;
                int i = c.getColumnIndex(column);
                return i < 0 || c.isNull(i) ? null : c.getInt(i);
            }
        } finally {
            release(am, authority, token);
        }
    }

    private static Object acquire(Object am, String authority, IBinder token) throws Exception {
        for (Method m : am.getClass().getMethods()) {
            if (!"getContentProviderExternal".equals(m.getName())) continue;
            int n = m.getParameterTypes().length;
            if (n == 4) return invoke(m, am, authority, 0, token, TAG);
            if (n == 3) return invoke(m, am, authority, 0, token);
        }
        throw new NoSuchMethodException("getContentProviderExternal");
    }

    /**
     * {@code IContentProvider.query}: the caller, the uri, the projection, the query and a cancellation signal; Android 11
     * adds an attribution tag after the caller, and Android 12 has both in one AttributionSource.
     */
    private static Cursor query(Object provider, Uri uri, Bundle query) throws Exception {
        for (Method m : provider.getClass().getMethods()) {
            if (!"query".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            Object[] a = new Object[p.length];
            boolean caller = false;
            for (int i = 0; i < p.length; i++) {
                if (p[i] == String.class && !caller) {
                    a[i] = SHELL;
                    caller = true;
                } else if (p[i] == Uri.class) {
                    a[i] = uri;
                } else if (p[i] == Bundle.class) {
                    a[i] = query;
                } else if ("android.content.AttributionSource".equals(p[i].getName())) {
                    a[i] = attribution(p[i]);
                }
            }
            return (Cursor) invoke(m, provider, a);
        }
        throw new NoSuchMethodException("query");
    }

    private static Object attribution(Class<?> source) throws Exception {
        Class<?> builder = Class.forName(source.getName() + "$Builder");
        Object b = builder.getConstructor(int.class).newInstance(android.os.Process.myUid());
        builder.getMethod("setPackageName", String.class).invoke(b, SHELL);
        return builder.getMethod("build").invoke(b);
    }

    private static void release(Object am, String authority, IBinder token) {
        try {
            for (String name : new String[] {"removeContentProviderExternalAsUser", "removeContentProviderExternal"}) {
                for (Method m : am.getClass().getMethods()) {
                    if (!name.equals(m.getName())) continue;
                    if (m.getParameterTypes().length == 3) invoke(m, am, authority, token, 0);
                    else invoke(m, am, authority, token);
                    return;
                }
            }
        } catch (Throwable ignored) {
            // The reference goes with this process anyway.
        }
    }

    private static Object invoke(Method m, Object on, Object... args) throws Exception {
        try {
            m.setAccessible(true);
            return m.invoke(on, args);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
        }
    }
}
