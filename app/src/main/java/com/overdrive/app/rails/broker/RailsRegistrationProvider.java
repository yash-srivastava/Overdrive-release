package com.overdrive.app.rails.broker;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;

import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.server.ServiceVisitEntry;
import com.overdrive.rails.RailsContract;

/**
 * Where core (the shell-UID camera daemon) registers its rails: {@code call(METHOD_REGISTER)} with the binder in
 * {@code EXTRA_RAILS}. Only the shell UID is accepted, and the manifest also limits access to holders of DUMP (shell and
 * system). Holds nothing itself; the state lives in {@link RailsBroker}. It may be called before
 * {@code Application.onCreate} finishes, so it touches nothing else in the app.
 *
 * <p>It also answers {@link ServiceVisit#PROVIDER_METHOD}, a hidden Service Mode visit's switch for the app's own
 * launcher entry, to the shell and root only ({@link ServiceVisitEntry}).</p>
 */
public final class RailsRegistrationProvider extends ContentProvider {
    /**
     * Core's bar: the launcher (re)attached and draws its top band, and has none of the main app's status chips until
     * they change; the main app sends them again ({@link com.overdrive.app.overlay.StatusOverlayService}).
     */
    public static final String METHOD_STATUS_AGAIN = "bar.statusAgain";

    private static final String TAG = "RailsBroker";
    private static volatile boolean refusedLogged;

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        // Hide OverDrive: the daemon asks the app to change its own entry, which the shell may not; refuses all but
        // the shell and root.
        if (ServiceVisit.PROVIDER_METHOD.equals(method)) {
            return ServiceVisitEntry.onProviderCall(getContext(), Binder.getCallingUid(), arg, extras);
        }
        int uid = Binder.getCallingUid();
        if (uid != RailsContract.SHELL_UID) {
            if (!refusedLogged) {
                refusedLogged = true;
                Log.w(TAG, "Refused rails registration from uid " + uid);
            }
            return null;
        }
        if (extras == null) return null;
        if (METHOD_STATUS_AGAIN.equals(method)) {
            com.overdrive.app.overlay.StatusOverlayService.sendHomeStatusAgain();
            return Bundle.EMPTY;
        }
        // lv2-fixcore: core's HOME watch asks the app to show (or clear) its home notice.
        if (com.overdrive.rails.bundle.BundleContract.METHOD_HOME_NOTICE.equals(method)) {
            com.overdrive.app.rails.bundle.HomeNotices.onCoreNotice(getContext(),
                    extras.getInt(com.overdrive.rails.bundle.BundleContract.EXTRA_NOTICE, 0),
                    extras.getString(com.overdrive.rails.bundle.BundleContract.EXTRA_HOME_PACKAGE));
            return Bundle.EMPTY;
        }
        IBinder binder = extras.getBinder(RailsContract.EXTRA_RAILS);
        if (RailsContract.METHOD_REGISTER.equals(method)) {
            RailsBroker.get().attach(getContext()); // lv2-bar: the bar's guardian needs a context when core dies
            return RailsBroker.get().register(binder, extras.getInt(RailsContract.EXTRA_VERSION, 0));
        }
        if (RailsContract.METHOD_UNREGISTER.equals(method)) {
            RailsBroker.get().unregister(binder);
            return Bundle.EMPTY;
        }
        return null;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
