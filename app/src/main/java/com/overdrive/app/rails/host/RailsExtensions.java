package com.overdrive.app.rails.host;

import android.os.Binder;
import android.os.IBinder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Core's named rails extensions: feature-owned binders (the bar, the panes) that the launcher reaches through
 * {@code ILauncherRails.extension(name)}. A feature registers its binder when it starts in the daemon and unregisters
 * it when it stops. Every extension call must start with {@link #callerAllowed}, the same signer check as the rails.
 */
public final class RailsExtensions {
    private static final ConcurrentHashMap<String, IBinder> extensions = new ConcurrentHashMap<>();

    private RailsExtensions() {}

    /** Any thread: offers {@code binder} as extension {@code name}, replacing an earlier one. */
    public static void register(@NonNull String name, @NonNull IBinder binder) {
        if (extensions.put(name, binder) != binder) RailsHost.extensionsChanged();
    }

    /** Any thread: withdraws extension {@code name} if {@code binder} is still the registered one. */
    public static void unregister(@NonNull String name, @NonNull IBinder binder) {
        if (extensions.remove(name, binder)) RailsHost.extensionsChanged();
    }

    @Nullable
    static IBinder get(@NonNull String name) {
        return extensions.get(name);
    }

    /**
     * Binder thread of an extension call: whether its caller is signed like the main app. False while the rails are
     * down, so an extension refuses everyone without them.
     */
    public static boolean callerAllowed(@NonNull String call) {
        return RailsHost.allowsCaller(Binder.getCallingUid(), call);
    }
}
