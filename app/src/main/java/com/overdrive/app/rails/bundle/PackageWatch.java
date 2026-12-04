package com.overdrive.app.rails.bundle;

import android.content.Context;
import android.content.pm.LauncherApps;
import android.os.Handler;
import android.os.UserHandle;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Package changes of a few packages, for core, as they happen (lv2-optin), so the bundle needs no polling. The daemon's
 * ActivityThread is not attached to the activity manager, so {@code Context.registerReceiver} is refused there ("Unable
 * to find app for caller"), and a receiver without an app is never delivered to. LauncherApps' change listener is a
 * plain binder the system's launcher service calls itself: added, removed, changed (turned on or off, updated), for
 * the shell's own user. Registered as the shell package, which is who the daemon is.
 */
final class PackageWatch {
    interface Listener {
        /** Handler thread: {@code pkg} was added, removed or changed ({@code what}, for the journal). */
        void onPackage(String pkg, String what);
    }

    private final Handler handler;
    private final Listener listener;
    private final Set<String> packages;
    private LauncherApps apps;

    private final LauncherApps.Callback callback = new LauncherApps.Callback() {
        @Override
        public void onPackageRemoved(String packageName, UserHandle user) {
            deliver(packageName, "removed");
        }

        @Override
        public void onPackageAdded(String packageName, UserHandle user) {
            deliver(packageName, "added");
        }

        @Override
        public void onPackageChanged(String packageName, UserHandle user) {
            deliver(packageName, "changed");
        }

        @Override
        public void onPackagesAvailable(String[] packageNames, UserHandle user, boolean replacing) {
            if (packageNames != null) for (String p : packageNames) deliver(p, "available");
        }

        @Override
        public void onPackagesUnavailable(String[] packageNames, UserHandle user, boolean replacing) {
            if (packageNames != null) for (String p : packageNames) deliver(p, "unavailable");
        }
    };

    PackageWatch(Handler handler, Listener listener, String... packages) {
        this.handler = handler;
        this.listener = listener;
        this.packages = new HashSet<>(Arrays.asList(packages));
    }

    /** Starts listening through {@code shell} (a com.android.shell context); null when it does, else why not. */
    String start(Context shell) {
        try {
            LauncherApps a = shell.getSystemService(LauncherApps.class);
            if (a == null) return "no launcher apps service";
            a.registerCallback(callback, handler);
            apps = a;
            return null;
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
        }
    }

    /** Stops listening (daemon shutdown); the service also forgets it when this process dies. */
    void stop() {
        LauncherApps a = apps;
        apps = null;
        if (a == null) return;
        try {
            a.unregisterCallback(callback);
        } catch (Throwable ignored) {
            // Gone with the process.
        }
    }

    private void deliver(String pkg, String what) {
        if (pkg != null && packages.contains(pkg)) listener.onPackage(pkg, what);
    }
}
