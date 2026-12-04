package com.overdrive.rails;

import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;

/**
 * Core's side of the rails: the {@link ILauncherRails} binder with its client registry. A subclass supplies the
 * caller check, the data and the commands; this class keeps the clients (with death links), authorizes every incoming
 * call through {@link #authorize}, and sends snapshot and traffic parcels. A broadcast writes its parcel once and sends
 * it to every client one way, from a single feed thread, allocating nothing in steady state.
 *
 * <p>Threads: the {@code ILauncherRails} methods and the hooks run on binder threads and must return quickly.
 * {@link #broadcastSnapshot}, {@link #sendSnapshot} and {@link #broadcastTraffic} must be called from one thread (the
 * subclass's feed thread). {@link #sendCommandResult} may be called from any thread.
 */
public abstract class RailsServer extends ILauncherRails.Stub {

    public static final int MAX_CLIENTS = 8;

    /** One attached client, identified by its callback binder. */
    public static final class Client {
        public final int uid;
        public final int pid;
        final IBinder binder;
        final IRailsCallback callback;
        volatile int flags;
        IBinder.DeathRecipient death;

        Client(int uid, int pid, IBinder binder, IRailsCallback callback, int flags) {
            this.uid = uid;
            this.pid = pid;
            this.binder = binder;
            this.callback = callback;
            this.flags = flags;
        }

        public boolean wantsSnapshots() {
            return (flags & RailsContract.FLAG_SNAPSHOTS) != 0;
        }

        public boolean wantsTraffic() {
            return (flags & RailsContract.FLAG_TRAFFIC) != 0;
        }
    }

    private final Object lock = new Object();
    private final ArrayList<Client> clients = new ArrayList<>(MAX_CLIENTS);
    // Feed-thread scratch for broadcasts: the clients to send to, copied out of the lock.
    private final Client[] sendList = new Client[MAX_CLIENTS];

    protected RailsServer() {}

    // ── Subclass hooks ───────────────────────────────────────────────────────────────────────────────────────────

    /** Whether {@code uid} may use the rails. Called for every incoming call, on a binder thread. */
    protected abstract boolean authorize(int uid, int pid, @NonNull String call);

    /** A client attached ({@code refresh} false) or attached again; send it a full snapshot. Binder thread. */
    protected abstract void onAttached(@NonNull Client client, boolean refresh);

    /** The number of clients that want snapshots and traffic changed. */
    protected abstract void onClientsChanged(int snapshotClients, int trafficClients);

    /** Starts a command for an attached client; returns a RailsContract.STATUS_* code. Binder thread. */
    protected abstract int onCommand(@NonNull Client client, @NonNull VehicleCommand command);

    /** The latest full snapshot, as a new object (it crosses the binder). */
    @Nullable
    protected abstract VehicleSnapshot fullSnapshot();

    /** A client went away (detached, died, or its callback failed). */
    protected void onClientGone(@NonNull Client client, @NonNull String why) {}

    /**
     * Binder thread, after the caller passed {@link #authorize}: the binder of extension {@code name}, or null when
     * this core has none by that name.
     */
    @Nullable
    protected IBinder onExtension(@NonNull String name) {
        return null;
    }

    /** STATUS_OK when a client of {@code clientVersion} can talk to this core. */
    protected int acceptVersion(int clientVersion) {
        return clientVersion >= 1 ? RailsContract.STATUS_OK : RailsContract.STATUS_INCOMPATIBLE;
    }

    // ── ILauncherRails ───────────────────────────────────────────────────────────────────────────────────────────

    @Override
    public final int version() {
        if (!allowed("version")) return 0;
        return RailsContract.VERSION;
    }

    @Override
    public final int attach(IRailsCallback callback, int clientVersion, int flags) {
        int uid = getCallingUid();
        int pid = getCallingPid();
        if (!authorizeSafely(uid, pid, "attach")) return RailsContract.STATUS_REFUSED;
        if (callback == null) return RailsContract.STATUS_INVALID;
        int accepted = acceptVersion(clientVersion);
        if (accepted != RailsContract.STATUS_OK) return accepted;
        IBinder binder = callback.asBinder();
        Client client;
        boolean refresh;
        synchronized (lock) {
            client = findLocked(binder);
            if (client == null) {
                if (clients.size() >= MAX_CLIENTS) return RailsContract.STATUS_BUSY;
                final Client created = new Client(uid, pid, binder, callback, flags);
                IBinder.DeathRecipient death = () -> remove(created, "died");
                try {
                    binder.linkToDeath(death, 0);
                } catch (RemoteException alreadyDead) {
                    return RailsContract.STATUS_NOT_ATTACHED;
                }
                created.death = death;
                clients.add(created);
                client = created;
                refresh = false;
            } else {
                client.flags = flags;
                refresh = true;
            }
        }
        notifyCounts();
        try {
            onAttached(client, refresh);
        } catch (RuntimeException failure) {
            return RailsContract.STATUS_UNAVAILABLE;
        }
        return RailsContract.STATUS_OK;
    }

    @Override
    public final void detach(IRailsCallback callback) {
        if (!allowed("detach") || callback == null) return;
        Client client;
        synchronized (lock) {
            client = findLocked(callback.asBinder());
        }
        if (client != null) remove(client, "detached");
    }

    @Override
    public final void setTrafficEnabled(IRailsCallback callback, boolean enabled) {
        if (!allowed("setTrafficEnabled") || callback == null) return;
        boolean changed = false;
        synchronized (lock) {
            Client client = findLocked(callback.asBinder());
            if (client != null) {
                int flags = enabled ? client.flags | RailsContract.FLAG_TRAFFIC
                        : client.flags & ~RailsContract.FLAG_TRAFFIC;
                changed = flags != client.flags;
                client.flags = flags;
            }
        }
        if (changed) notifyCounts();
    }

    @Override
    public final int command(IRailsCallback callback, VehicleCommand command) {
        if (!allowed("command")) return RailsContract.STATUS_REFUSED;
        if (callback == null || command == null) return RailsContract.STATUS_INVALID;
        Client client;
        synchronized (lock) {
            client = findLocked(callback.asBinder());
        }
        if (client == null) return RailsContract.STATUS_NOT_ATTACHED;
        try {
            return onCommand(client, command);
        } catch (RuntimeException failure) {
            return RailsContract.STATUS_UNAVAILABLE;
        }
    }

    @Override
    public final VehicleSnapshot snapshot() {
        if (!allowed("snapshot")) return null;
        try {
            VehicleSnapshot s = fullSnapshot();
            if (s != null) s.changed = VehicleSnapshot.GROUPS_ALL;
            return s;
        } catch (RuntimeException failure) {
            return null;
        }
    }

    @Override
    public final IBinder extension(String name) {
        if (name == null || name.isEmpty() || !allowed("extension")) return null;
        try {
            return onExtension(name);
        } catch (RuntimeException failure) {
            return null;
        }
    }

    // ── Sending ──────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Sends {@code groups} of {@code s} (0: a heartbeat) to every client that wants snapshots. Returns the parcel's
     * size in bytes, or -1 when no client wants it. Feed thread only.
     */
    protected final int broadcastSnapshot(@NonNull VehicleSnapshot s, int groups) {
        int n = collect(RailsContract.FLAG_SNAPSHOTS);
        if (n == 0) return -1;
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(RailsContract.CALLBACK_DESCRIPTOR);
            data.writeInt(1);
            s.writeGroups(data, groups);
            int size = data.dataSize();
            for (int i = 0; i < n; i++) {
                transact(sendList[i], IRailsCallback.Stub.TRANSACTION_onSnapshot, data);
                sendList[i] = null;
            }
            return size;
        } finally {
            data.recycle();
        }
    }

    /** Sends {@code groups} of {@code s} to one client. Returns the parcel size, or -1 if it is gone. Feed thread. */
    protected final int sendSnapshot(@NonNull Client client, @NonNull VehicleSnapshot s, int groups) {
        synchronized (lock) {
            if (!clients.contains(client)) return -1;
        }
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(RailsContract.CALLBACK_DESCRIPTOR);
            data.writeInt(1);
            s.writeGroups(data, groups);
            int size = data.dataSize();
            return transact(client, IRailsCallback.Stub.TRANSACTION_onSnapshot, data) ? size : -1;
        } finally {
            data.recycle();
        }
    }

    /** Sends {@code frame} to every client with traffic enabled. Returns the parcel size, or -1. Feed thread. */
    protected final int broadcastTraffic(@NonNull TrafficFrame frame) {
        int n = collect(RailsContract.FLAG_TRAFFIC);
        if (n == 0) return -1;
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(RailsContract.CALLBACK_DESCRIPTOR);
            data.writeInt(1);
            frame.writeToParcel(data, 0);
            int size = data.dataSize();
            for (int i = 0; i < n; i++) {
                transact(sendList[i], IRailsCallback.Stub.TRANSACTION_onTraffic, data);
                sendList[i] = null;
            }
            return size;
        } finally {
            data.recycle();
        }
    }

    /** Sends a command result to {@code client}, if it is still attached. Any thread. */
    protected final boolean sendCommandResult(@NonNull Client client, @NonNull CommandResult result) {
        synchronized (lock) {
            if (!clients.contains(client)) return false;
        }
        try {
            client.callback.onCommandResult(result);
            return true;
        } catch (RemoteException | RuntimeException gone) {
            remove(client, "result failed");
            return false;
        }
    }

    /** Tells every attached client that the extensions changed, so it asks for them again. Any thread. */
    public final void broadcastExtensionsChanged() {
        Client[] all;
        synchronized (lock) {
            all = clients.toArray(new Client[0]);
        }
        for (Client c : all) {
            try {
                c.callback.onExtensionsChanged();
            } catch (RemoteException | RuntimeException gone) {
                remove(c, "extensions notice failed");
            }
        }
    }

    public final int clientCount() {
        synchronized (lock) {
            return clients.size();
        }
    }

    /** Detaches every client, for shutdown. */
    protected final void dropAll(@NonNull String why) {
        Client[] all;
        synchronized (lock) {
            all = clients.toArray(new Client[0]);
        }
        for (Client c : all) remove(c, why);
    }

    // ── Internals ────────────────────────────────────────────────────────────────────────────────────────────────

    private boolean allowed(String call) {
        return authorizeSafely(getCallingUid(), getCallingPid(), call);
    }

    private boolean authorizeSafely(int uid, int pid, String call) {
        try {
            return authorize(uid, pid, call);
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private Client findLocked(IBinder binder) {
        for (int i = 0, n = clients.size(); i < n; i++) {
            Client c = clients.get(i);
            if (c.binder == binder) return c;
        }
        return null;
    }

    private int collect(int flag) {
        synchronized (lock) {
            int n = 0;
            for (int i = 0, size = clients.size(); i < size && n < sendList.length; i++) {
                Client c = clients.get(i);
                if ((c.flags & flag) != 0) sendList[n++] = c;
            }
            return n;
        }
    }

    private boolean transact(Client client, int code, Parcel data) {
        try {
            client.binder.transact(code, data, null, IBinder.FLAG_ONEWAY);
            return true;
        } catch (RemoteException | RuntimeException gone) {
            remove(client, "send failed");
            return false;
        }
    }

    private void remove(Client client, String why) {
        boolean removed;
        synchronized (lock) {
            removed = clients.remove(client);
            if (removed && client.death != null) {
                try {
                    client.binder.unlinkToDeath(client.death, 0);
                } catch (RuntimeException ignored) {
                    // Already unlinked by its death notice.
                }
            }
        }
        if (!removed) return;
        try {
            onClientGone(client, why);
        } catch (RuntimeException ignored) {
            // A hook failure must not stop the bookkeeping below.
        }
        notifyCounts();
    }

    private void notifyCounts() {
        int snapshots = 0;
        int traffic = 0;
        synchronized (lock) {
            for (int i = 0, n = clients.size(); i < n; i++) {
                Client c = clients.get(i);
                if (c.wantsSnapshots()) snapshots++;
                if (c.wantsTraffic()) traffic++;
            }
        }
        try {
            onClientsChanged(snapshots, traffic);
        } catch (RuntimeException ignored) {
            // The subclass logs its own failures.
        }
    }
}
