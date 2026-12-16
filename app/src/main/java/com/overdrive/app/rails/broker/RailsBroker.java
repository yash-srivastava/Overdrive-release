package com.overdrive.app.rails.broker;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.util.Log;

import com.overdrive.rails.IRailsBroker;
import com.overdrive.rails.IRailsBrokerListener;
import com.overdrive.rails.RailsContract;

/**
 * The main app's broker for core's rails (process-wide). Core registers its binder through
 * {@link RailsRegistrationProvider}; clients bound to {@link RailsBrokerService} take it from here and hear when core
 * registers again or dies. The broker holds no vehicle state and never calls core.
 */
public final class RailsBroker {
    private static final String TAG = "RailsBroker";
    private static final RailsBroker INSTANCE = new RailsBroker();

    public static RailsBroker get() {
        return INSTANCE;
    }

    private final Object lock = new Object();
    private IBinder rails;
    private IBinder.DeathRecipient railsDeath;
    private long generation;
    private final RemoteCallbackList<IRailsBrokerListener> listeners = new RemoteCallbackList<>();
    /** Core watches this binder to learn that this process died, and registers again. */
    private final Binder token = new Binder();

    private volatile android.content.Context context;

    private RailsBroker() {}

    /** The app context, for the permission check on broker calls. */
    void attach(android.content.Context c) {
        if (c != null && context == null) context = c.getApplicationContext();
    }

    // Binding already needs the permission; a broker binder passed on to another app still does not work.
    // lv2-contribcore: a build that carries no launcher leaves binding open (the official launcher, signed with another
    // key, can't hold the permission there), so this is the check: the permission, or the official launcher itself.
    private boolean callerAllowed() {
        android.content.Context c = context;
        if (c == null) return false;
        if (c.checkCallingOrSelfPermission(RailsContract.PERMISSION)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return true;
        return com.overdrive.app.rails.host.OfficialLauncher.isCaller(c.getPackageManager(), Binder.getCallingUid());
    }

    /** Core's registration. Returns the reply for core, or null when the binder is not core's rails. */
    Bundle register(IBinder binder, int coreVersion) {
        if (binder == null || coreVersion < 1) return null;
        String descriptor;
        try {
            descriptor = binder.getInterfaceDescriptor();
        } catch (RemoteException dead) {
            return null;
        }
        if (!RailsContract.RAILS_DESCRIPTOR.equals(descriptor)) {
            Log.w(TAG, "Refused a registration with interface " + descriptor);
            return null;
        }
        long gen;
        boolean changed;
        synchronized (lock) {
            changed = binder != rails;
            if (changed) {
                unlinkLocked();
                final IBinder registered = binder;
                IBinder.DeathRecipient death = () -> onRailsDied(registered);
                try {
                    binder.linkToDeath(death, 0);
                } catch (RemoteException alreadyDead) {
                    return null;
                }
                rails = binder;
                railsDeath = death;
                generation++;
            }
            gen = generation;
        }
        if (changed) {
            Log.i(TAG, "Core registered (generation " + gen + ", version " + coreVersion + ")");
            notifyListeners(binder, gen);
        }
        Bundle reply = new Bundle();
        reply.putBinder(RailsContract.EXTRA_TOKEN, token);
        reply.putLong(RailsContract.EXTRA_GENERATION, gen);
        reply.putInt(RailsContract.EXTRA_VERSION, RailsContract.VERSION);
        return reply;
    }

    // lv2-bar: the main app's own settings (Repair BYD bar) reach core's bar extension through this.
    /** Core's registered rails binder, or null while core is not registered. In process only. */
    public IBinder coreRails() {
        synchronized (lock) {
            return rails;
        }
    }

    /** Core's unregistration: forgets {@code binder} if it is still the registered one. */
    void unregister(IBinder binder) {
        long gen;
        synchronized (lock) {
            if (binder == null || binder != rails) return;
            unlinkLocked();
            rails = null;
            gen = ++generation;
        }
        Log.i(TAG, "Core unregistered (generation " + gen + ")");
        notifyListeners(null, gen);
    }

    private void onRailsDied(IBinder who) {
        long gen;
        synchronized (lock) {
            // A late notice for a core that registered again must not clear the newer one.
            if (who != rails) return;
            rails = null;
            railsDeath = null;
            gen = ++generation;
        }
        Log.i(TAG, "Core died (generation " + gen + ")");
        notifyListeners(null, gen);
        com.overdrive.app.rails.bar.BarGuardian.onCoreDied(context); // lv2-bar: BYD's bar back if core's switch died too
    }

    private void unlinkLocked() {
        if (rails != null && railsDeath != null) {
            try {
                rails.unlinkToDeath(railsDeath, 0);
            } catch (RuntimeException ignored) {
                // Already dead.
            }
        }
        railsDeath = null;
    }

    private void notifyListeners(IBinder current, long gen) {
        synchronized (listeners) {
            int n = listeners.beginBroadcast();
            try {
                for (int i = 0; i < n; i++) {
                    try {
                        listeners.getBroadcastItem(i).onRails(current, gen);
                    } catch (RemoteException gone) {
                        // RemoteCallbackList drops dead listeners itself.
                    }
                }
            } finally {
                listeners.finishBroadcast();
            }
        }
    }

    /** The bound service's interface. Binding needs RailsContract.PERMISSION, a signature permission. */
    final IRailsBroker.Stub binder = new IRailsBroker.Stub() {
        @Override
        public IBinder rails() {
            if (!callerAllowed()) return null;
            synchronized (lock) {
                return rails;
            }
        }

        @Override
        public void listen(IRailsBrokerListener listener) {
            if (listener == null || !callerAllowed()) return;
            listeners.register(listener);
            IBinder current;
            long gen;
            synchronized (lock) {
                current = rails;
                gen = generation;
            }
            try {
                listener.onRails(current, gen);
            } catch (RemoteException gone) {
                listeners.unregister(listener);
            }
        }

        @Override
        public void unlisten(IRailsBrokerListener listener) {
            if (listener != null) listeners.unregister(listener);
        }
    };
}
