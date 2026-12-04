package com.overdrive.app.rails.bundle;

import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Parcel;

import com.overdrive.rails.bundle.BundleContract;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Installs a verified launcher APK as the shell user, the way {@code pm install -r} does: a PackageInstaller session
 * in this process first, then {@code pm install -r} when the session path itself fails. Never asks to downgrade, so
 * Android refuses an older APK even if a caller were wrong. Installs for all users, like pm, which also keeps a
 * disabled launcher disabled across the update. Bundle thread only; a call can take a minute on slow flash.
 */
final class BundleInstaller {
    private static final long COMMIT_TIMEOUT_MS = 180_000;
    private static final long PM_TIMEOUT_MS = 240_000;
    /** PackageManager.INSTALL_REPLACE_EXISTING (pm install -r), hidden; Android adds it for apps, not for the shell. */
    private static final int INSTALL_REPLACE_EXISTING_FALLBACK = 0x00000002;
    /** PackageManager.INSTALL_ALL_USERS, hidden; pm install's default. */
    private static final int INSTALL_ALL_USERS_FALLBACK = 0x00000040;

    static final class Outcome {
        final boolean ok;
        /** A failure that trying again with the same APK cannot fix (a bad, conflicting or incompatible APK). */
        final boolean permanent;
        final String how;
        final String detail;

        Outcome(boolean ok, boolean permanent, String how, String detail) {
            this.ok = ok;
            this.permanent = permanent;
            this.how = how;
            this.detail = detail;
        }
    }

    private BundleInstaller() {}

    static Outcome install(Context shell, File apk, long size) {
        Outcome session;
        try {
            session = viaSession(shell, apk, size);
        } catch (Throwable broken) {
            session = new Outcome(false, false, "session",
                    "session unavailable: " + broken.getClass().getSimpleName() + ": " + broken.getMessage());
        }
        if (session.ok || session.permanent || "session-result".equals(session.how)) return session;
        Outcome pm = viaPm(apk);
        return pm.ok ? pm : new Outcome(false, pm.permanent, pm.how, session.detail + "; " + pm.detail);
    }

    private static Outcome viaSession(Context shell, File apk, long size) throws Exception {
        PackageInstaller installer = shell.getPackageManager().getPackageInstaller();
        abandonStale(installer);
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(BundleContract.LAUNCHER_PACKAGE);
        params.setSize(size);
        shellFlags(params);
        int id = installer.createSession(params);
        boolean committed = false;
        PackageInstaller.Session session = installer.openSession(id);
        try {
            try (InputStream in = new FileInputStream(apk); OutputStream out = session.openWrite("base.apk", 0, size)) {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
            }
            ResultReceiver receiver = new ResultReceiver();
            session.commit(receiver.sender());
            committed = true;
            Intent result = receiver.await(COMMIT_TIMEOUT_MS);
            if (result == null) {
                return new Outcome(false, false, "session-result", "no install result within "
                        + COMMIT_TIMEOUT_MS / 1000 + " s (session " + id + ")");
            }
            int status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            String message = result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            int legacy = result.getIntExtra("android.content.pm.extra.LEGACY_STATUS", 0);
            String detail = statusName(status) + (legacy != 0 ? " (" + legacy + ")" : "")
                    + (message == null ? "" : ": " + message);
            if (status == PackageInstaller.STATUS_SUCCESS) return new Outcome(true, false, "session", detail);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                // A shell install never needs the user; if this one does, pm install can do it.
                return new Outcome(false, false, "session", detail);
            }
            boolean permanent = status == PackageInstaller.STATUS_FAILURE_INVALID
                    || status == PackageInstaller.STATUS_FAILURE_CONFLICT
                    || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE;
            return new Outcome(false, permanent, "session-result", detail);
        } finally {
            try {
                session.close();
            } catch (Throwable ignored) {
                // Already closed by the commit.
            }
            if (!committed) {
                try {
                    installer.abandonSession(id);
                } catch (Throwable ignored) {
                    // Gone already.
                }
            }
        }
    }

    /** Sessions for the launcher left by an earlier daemon that died before committing. */
    private static void abandonStale(PackageInstaller installer) {
        try {
            for (PackageInstaller.SessionInfo s : installer.getMySessions()) {
                if (BundleContract.LAUNCHER_PACKAGE.equals(s.getAppPackageName()) && !s.isActive()
                        && s.getProgress() < 0.79f) {
                    installer.abandonSession(s.getSessionId());
                }
            }
        } catch (Throwable ignored) {
            // Best effort: a stale session only costs staging space until Android expires it.
        }
    }

    /**
     * The flags pm install -r sets for the shell: replace the installed launcher (a shell session does not get that by
     * itself) and install for all users. Without the reflection the session would refuse an update, so a failure here
     * falls through to pm install.
     */
    private static void shellFlags(PackageInstaller.SessionParams params) throws ReflectiveOperationException {
        Field flags = PackageInstaller.SessionParams.class.getField("installFlags");
        flags.setInt(params, flags.getInt(params) | hidden("INSTALL_REPLACE_EXISTING", INSTALL_REPLACE_EXISTING_FALLBACK)
                | hidden("INSTALL_ALL_USERS", INSTALL_ALL_USERS_FALLBACK));
    }

    private static int hidden(String name, int fallback) {
        try {
            return PackageManager.class.getField(name).getInt(null);
        } catch (Throwable missing) {
            return fallback;
        }
    }

    private static Outcome viaPm(File apk) {
        ShellCmd.Result r = ShellCmd.run(PM_TIMEOUT_MS, "/system/bin/pm", "install", "-r", apk.getPath());
        boolean ok = r.ok() && r.out.contains("Success");
        boolean permanent = !ok && (r.out.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE")
                || r.out.contains("INSTALL_FAILED_VERSION_DOWNGRADE")
                || r.out.contains("INSTALL_PARSE_FAILED") || r.out.contains("INSTALL_FAILED_INVALID_APK")
                || r.out.contains("INSTALL_FAILED_DUPLICATE_PERMISSION"));
        return new Outcome(ok, permanent, "pm", "pm install: " + r.brief());
    }

    static String statusName(int status) {
        switch (status) {
            case PackageInstaller.STATUS_SUCCESS: return "success";
            case PackageInstaller.STATUS_PENDING_USER_ACTION: return "pending user action";
            case PackageInstaller.STATUS_FAILURE: return "failure";
            case PackageInstaller.STATUS_FAILURE_BLOCKED: return "blocked";
            case PackageInstaller.STATUS_FAILURE_ABORTED: return "aborted";
            case PackageInstaller.STATUS_FAILURE_INVALID: return "invalid";
            case PackageInstaller.STATUS_FAILURE_CONFLICT: return "conflict";
            case PackageInstaller.STATUS_FAILURE_STORAGE: return "storage";
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE: return "incompatible";
            default: return "status " + status;
        }
    }

    /**
     * The commit's status receiver, in this process. A PendingIntent needs an app package of the caller's own UID,
     * which the shell-UID daemon does not have, so this binder speaks IIntentSender's single one-way call itself, the
     * way {@code pm} does, and Android's public parcel path wraps it in an {@link IntentSender}.
     */
    private static final class ResultReceiver extends Binder {
        private static final String DESCRIPTOR = "android.content.IIntentSender";
        private final LinkedBlockingQueue<Intent> results = new LinkedBlockingQueue<>(4);

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
            if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) {
                Intent intent = null;
                try {
                    data.enforceInterface(DESCRIPTOR);
                    data.readInt(); // the result code
                    if (data.readInt() != 0) intent = Intent.CREATOR.createFromParcel(data);
                } catch (Throwable unexpected) {
                    intent = new Intent().putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                            .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, "unreadable result: " + unexpected);
                }
                results.offer(intent != null ? intent : new Intent());
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }

        IntentSender sender() {
            Parcel p = Parcel.obtain();
            try {
                p.writeStrongBinder(this);
                p.setDataPosition(0);
                IntentSender s = IntentSender.readIntentSenderOrNullFromParcel(p);
                if (s == null) throw new IllegalStateException("no IntentSender for the result receiver");
                return s;
            } finally {
                p.recycle();
            }
        }

        Intent await(long timeoutMs) throws InterruptedException {
            return results.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }
    }
}
