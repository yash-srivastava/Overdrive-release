package com.overdrive.app.navmap.cluster;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.util.Log;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * App-process transport for the DI5 OEM cluster service, which accepts only bound app clients.
 * Exported behind android.permission.DUMP, held by the shell-UID daemon but not ordinary apps.
 * Every wait is capped by the request deadline, well inside the broadcast's goAsync window.
 */
public final class ClusterCommReceiver extends BroadcastReceiver {
    private static final String TAG = "ClusterComm";
    private static final long BIND_WAIT_MS = 2_500L, DESCRIPTOR_WAIT_MS = 1_000L, SUBSCRIBE_WAIT_MS = 500L;
    private static final Link LINK = new Link();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ClusterCommContract.ACTION.equals(intent.getAction())) return;
        final ResultReceiver reply, events;
        try {
            reply = intent.getParcelableExtra(ClusterCommContract.EXTRA_REPLY);
            events = intent.getParcelableExtra(ClusterCommContract.EXTRA_EVENTS);
        } catch (Throwable malformed) {
            return;
        }
        if (reply == null) return;
        final List<Bundle> commands;
        final DiLink5InstrumentFullSession.Owner instrumentOwner;
        final long deadline;
        try {
            if (intent.hasExtra(ClusterCommContract.EXTRA_INSTRUMENT_OWNER)) {
                String encoded = intent.getStringExtra(ClusterCommContract.EXTRA_INSTRUMENT_OWNER);
                instrumentOwner = encoded == null ? null : DiLink5InstrumentFullSession.parseOwner(encoded);
                commands = instrumentOwner == null || intent.hasExtra(ClusterCommContract.EXTRA_COMMANDS)
                        ? null : DiLink5InstrumentFullSession.commands(instrumentOwner);
            } else {
                instrumentOwner = null;
                commands = validated(intent.getParcelableArrayListExtra(ClusterCommContract.EXTRA_COMMANDS),
                        events != null);
            }
            deadline = intent.getLongExtra(ClusterCommContract.EXTRA_DEADLINE, 0L);
        } catch (Throwable malformed) {
            send(reply, ClusterCommContract.RESULT_BAD_REQUEST, "", 0);
            return;
        }
        if (commands == null) {
            send(reply, ClusterCommContract.RESULT_BAD_REQUEST, "", 0);
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        // Keeps a process started just for this broadcast alive until the reply is sent.
        final PendingResult pending = goAsync();
        try {
            LINK.worker.execute(() -> {
                try {
                    LINK.run(app, commands, instrumentOwner, deadline, reply, events);
                } catch (Throwable failure) {
                    send(reply, ClusterCommContract.RESULT_FAILED, "", 0);
                } finally {
                    if (pending != null) pending.finish();
                }
            });
        } catch (Throwable rejected) {
            send(reply, ClusterCommContract.RESULT_FAILED, "", 0);
            if (pending != null) pending.finish();
        }
    }

    /** Null when malformed. A request that only {@code listens} has no commands. */
    private static List<Bundle> validated(ArrayList<?> raw, boolean listens) {
        if (raw == null || raw.isEmpty()) return listens ? new ArrayList<>() : null;
        if (raw.size() > ClusterCommContract.MAX_COMMANDS) return null;
        ArrayList<Bundle> commands = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof Bundle) || !ClusterCommContract.validCommand((Bundle) item)) return null;
            commands.add((Bundle) item);
        }
        return commands;
    }

    private static void send(ResultReceiver reply, int code, String token, int sent) {
        Bundle data = new Bundle();
        data.putString(ClusterCommContract.REPLY_TOKEN, token);
        data.putInt(ClusterCommContract.REPLY_SENT, sent);
        try { reply.send(code, data); } catch (Throwable ignored) {}
    }

    private static String descriptor(IBinder binder, long waitMs) {
        return bounded("ClusterCommDescriptor", binder::getInterfaceDescriptor, waitMs);
    }

    /** A synchronous call to the service, null without an answer; a wedged service must not stall the worker. */
    private static <T> T bounded(String name, Callable<T> call, long waitMs) {
        FutureTask<T> query = new FutureTask<>(call);
        Thread thread = new Thread(query, name);
        thread.setDaemon(true);
        try {
            thread.start();
            return query.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (Throwable unknown) {
            return null;
        }
    }

    private static final class Target {
        final IBinder binder;
        final long generation;
        final int failure;

        Target(IBinder binder, long generation, int failure) {
            this.binder = binder;
            this.generation = generation;
            this.failure = failure;
        }
    }

    /** All calls except the ServiceConnection callbacks run on {@link #worker}. */
    private static final class Link {
        final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ClusterCommLink");
            thread.setDaemon(true);
            return thread;
        });
        private final String nonce = Long.toHexString(new SecureRandom().nextLong());
        private final Object lock = new Object();
        /** The live binding; callbacks from any earlier binding are ignored. */
        private Connection connection;
        private Context boundContext;
        private IBinder binder;
        private long generation;
        private boolean nullBinding, bindingDied;
        private CountDownLatch connected = new CountDownLatch(1);
        private long checkedGeneration = -1, rejectedGeneration = -1, confirmedGeneration = -1;
        private long subscribedGeneration = -1;
        /** The daemon that asked last. */
        private volatile ResultReceiver listener;

        /** Called by the service, on a binder thread: of its reports only what the instrument shows is passed on. */
        private final Binder reports = new Binder() {
            { attachInterface(() -> this, ClusterCommContract.CALLBACK_DESCRIPTOR); }

            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code != ClusterCommContract.TRANSACTION_RECEIVE_COMMAND) return super.onTransact(code, data, reply, flags);
                data.enforceInterface(ClusterCommContract.CALLBACK_DESCRIPTOR);
                Bundle report = data.readInt() == 0 ? null : Bundle.CREATOR.createFromParcel(data);
                if (report == null || report.getInt("DataType", -1) != ClusterCommContract.DATA_UI_STATE) return true;
                Bundle event = new Bundle();
                event.putInt(ClusterCommContract.KEY_UI_STATE, report.getInt(ClusterCommContract.KEY_UI_STATE, 0));
                tell(ClusterCommContract.RESULT_EVENT, event);
                return true;
            }
        };

        private void tell(int code, Bundle event) {
            ResultReceiver to = listener;
            if (to == null) return;
            try { to.send(code, event); } catch (Throwable ignored) {}
        }

        /** Once a binding. The requests go out whether the service takes the subscription or not. */
        private void subscribe(Target target, ResultReceiver events, long waitMs) {
            listener = events;
            if (subscribedGeneration == target.generation || waitMs <= 0) return;
            subscribedGeneration = target.generation;
            Boolean taken = bounded("ClusterCommSubscribe", () -> {
                Parcel data = Parcel.obtain(), answer = Parcel.obtain();
                try {
                    data.writeInterfaceToken(ClusterCommContract.DESCRIPTOR);
                    data.writeInt(ClusterCommContract.COMMAND_FROM_INSTRUMENT);
                    data.writeStrongBinder(reports);
                    if (!target.binder.transact(ClusterCommContract.TRANSACTION_REGISTER_CALLBACK, data, answer, 0)) return false;
                    answer.readException();
                    return answer.readInt() != 0;
                } finally {
                    answer.recycle();
                    data.recycle();
                }
            }, waitMs);
            Bundle event = new Bundle();
            event.putBoolean(ClusterCommContract.KEY_SUBSCRIBED, Boolean.TRUE.equals(taken));
            tell(ClusterCommContract.RESULT_SUBSCRIBED, event);
        }

        private final class Connection implements ServiceConnection {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                synchronized (lock) {
                    if (this != connection) return;
                    binder = service;
                    generation++;
                    connected.countDown();
                }
            }

            @Override public void onServiceDisconnected(ComponentName name) {
                synchronized (lock) {
                    if (this != connection) return;
                    binder = null;
                    renewLatchLocked();
                }
            }

            @Override public void onBindingDied(ComponentName name) {
                synchronized (lock) {
                    if (this != connection) return;
                    binder = null;
                    bindingDied = true;
                    connected.countDown();
                }
            }

            /** Older framework versions also report a null binding right after a dead one. */
            @Override public void onNullBinding(ComponentName name) {
                synchronized (lock) {
                    if (this != connection || bindingDied) return;
                    nullBinding = true;
                    connected.countDown();
                }
            }
        }

        /** A latch is replaced only once signalled, so a waiter is never left on a stale one. */
        private void renewLatchLocked() {
            if (connected.getCount() == 0) connected = new CountDownLatch(1);
        }

        void run(Context context, List<Bundle> commands,
                DiLink5InstrumentFullSession.Owner instrumentOwner, long deadline, ResultReceiver reply,
                ResultReceiver events) {
            if (SystemClock.elapsedRealtime() > deadline) {
                send(reply, ClusterCommContract.RESULT_EXPIRED, "", 0);
                return;
            }
            Target target = connect(context, deadline);
            if (target.failure >= 0) {
                send(reply, target.failure, "", 0);
                return;
            }
            String token = nonce + "/" + target.generation;
            if (checkedGeneration != target.generation
                    || (instrumentOwner != null || events != null) && confirmedGeneration != target.generation
                        && rejectedGeneration != target.generation) {
                long wait = Math.min(DESCRIPTOR_WAIT_MS, deadline - SystemClock.elapsedRealtime());
                if (wait <= 0) {
                    send(reply, ClusterCommContract.RESULT_EXPIRED, token, 0);
                    return;
                }
                // Guidance keeps its existing fallback on an unknown descriptor. Instrument mode changes
                // and a subscription require a positive interface match on this particular binder.
                checkedGeneration = target.generation;
                String descriptor = descriptor(target.binder, wait);
                // A failed descriptor transaction yields "" rather than an exception.
                boolean known = descriptor != null && !descriptor.isEmpty();
                if (known && !ClusterCommContract.DESCRIPTOR.equals(descriptor)) {
                    Log.w(TAG, "unexpected cluster service interface: " + descriptor);
                    rejectedGeneration = target.generation;
                } else if (known) {
                    confirmedGeneration = target.generation;
                } else if (!target.binder.isBinderAlive()) {
                    drop(target);
                    send(reply, ClusterCommContract.RESULT_SERVICE_DIED, token, 0);
                    return;
                }
            }
            if (rejectedGeneration == target.generation
                    || instrumentOwner != null && confirmedGeneration != target.generation) {
                send(reply, ClusterCommContract.RESULT_UNSUPPORTED_INTERFACE, token, 0);
                return;
            }
            // Before the messages, so that the instrument's answer to them is heard.
            if (events != null && confirmedGeneration == target.generation) subscribe(target, events,
                    Math.min(SUBSCRIBE_WAIT_MS, (deadline - SystemClock.elapsedRealtime()) / 2));
            if (instrumentOwner != null) {
                Integer declined = DiLink5InstrumentFullSession.beforeWire(context, instrumentOwner);
                if (declined != null) {
                    send(reply, declined, token, 0);
                    return;
                }
            }
            if (SystemClock.elapsedRealtime() > deadline) {
                send(reply, ClusterCommContract.RESULT_EXPIRED, token, 0);
                return;
            }
            int sent = 0;
            boolean restore = instrumentOwner != null && instrumentOwner.getClosing();
            for (Bundle command : commands) {
                if (restore && command.getInt("DataType") == 31 && command.getInt("subtype") == 3) {
                    Integer declined = DiLink5InstrumentFullSession.beforeWire(context, instrumentOwner);
                    if (declined != null) {
                        send(reply, declined, token, sent);
                        return;
                    }
                }
                if (instrumentOwner != null && SystemClock.elapsedRealtime() > deadline) {
                    send(reply, ClusterCommContract.RESULT_EXPIRED, token, sent);
                    return;
                }
                Parcel data = Parcel.obtain();
                try {
                    data.writeInterfaceToken(ClusterCommContract.DESCRIPTOR);
                    data.writeInt(ClusterCommContract.COMMAND_NAVI);
                    data.writeInt(1);
                    command.writeToParcel(data, 0);
                    boolean accepted = target.binder.transact(ClusterCommContract.TRANSACTION_SEND_COMMAND,
                            data, null, IBinder.FLAG_ONEWAY);
                    if (instrumentOwner != null && !accepted) {
                        if (restore) continue; // Still try the final Off message over a live binder.
                        send(reply, ClusterCommContract.RESULT_FAILED, token, sent);
                        return;
                    }
                    sent++;
                } catch (DeadObjectException failed) {
                    // Also raised for a full async buffer on a live binder; drop only a dead one.
                    boolean dead = !target.binder.isBinderAlive();
                    if (dead) drop(target);
                    send(reply, dead ? ClusterCommContract.RESULT_SERVICE_DIED
                            : ClusterCommContract.RESULT_FAILED, token, sent);
                    return;
                } catch (Throwable failure) {
                    Log.w(TAG, "cluster command failed: " + failure.getClass().getSimpleName());
                    if (restore) continue;
                    send(reply, ClusterCommContract.RESULT_FAILED, token, sent);
                    return;
                } finally {
                    data.recycle();
                }
            }
            send(reply, sent == commands.size() ? ClusterCommContract.RESULT_SENT
                    : ClusterCommContract.RESULT_FAILED, token, sent);
        }

        private Target connect(Context context, long deadline) {
            boolean reset;
            synchronized (lock) {
                if (binder != null && binder.isBinderAlive()) return new Target(binder, generation, -1);
                reset = connection != null && (nullBinding || bindingDied);
            }
            if (reset) unbind();
            Connection fresh = null;
            CountDownLatch wait;
            synchronized (lock) {
                if (connection == null) {
                    fresh = new Connection();
                    connection = fresh;
                    boundContext = context;
                    nullBinding = false;
                    bindingDied = false;
                    renewLatchLocked();
                }
                wait = connected;
            }
            if (fresh != null) {
                Intent intent = new Intent().setComponent(new ComponentName(
                        ClusterCommContract.SERVICE_PACKAGE, ClusterCommContract.SERVICE_CLASS));
                int refused = -1;
                try {
                    if (!context.bindService(intent, fresh, Context.BIND_AUTO_CREATE))
                        refused = ClusterCommContract.RESULT_SERVICE_UNAVAILABLE;
                } catch (SecurityException denied) {
                    Log.w(TAG, "cluster service bind denied: " + denied.getMessage());
                    refused = ClusterCommContract.RESULT_BIND_DENIED;
                } catch (Throwable failure) {
                    refused = ClusterCommContract.RESULT_FAILED;
                }
                if (refused >= 0) {
                    unbind();
                    return new Target(null, 0, refused);
                }
            }
            long budget = Math.min(BIND_WAIT_MS, deadline - SystemClock.elapsedRealtime());
            if (budget <= 0) return new Target(null, 0, ClusterCommContract.RESULT_EXPIRED);
            boolean signalled = false;
            try {
                signalled = wait.await(budget, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            int failure;
            synchronized (lock) {
                if (binder != null && binder.isBinderAlive()) return new Target(binder, generation, -1);
                // Still binding or reconnecting: keep the binding, the system completes it.
                if (!nullBinding && !bindingDied) return new Target(null, 0, signalled
                        ? ClusterCommContract.RESULT_SERVICE_DIED : ClusterCommContract.RESULT_BIND_TIMEOUT);
                failure = bindingDied ? ClusterCommContract.RESULT_SERVICE_DIED
                        : ClusterCommContract.RESULT_SERVICE_UNAVAILABLE;
            }
            unbind();
            return new Target(null, 0, failure);
        }

        private void unbind() {
            Connection stale;
            Context context;
            synchronized (lock) {
                stale = connection;
                context = boundContext;
                connection = null;
                boundContext = null;
                nullBinding = false;
                bindingDied = false;
                binder = null;
                renewLatchLocked();
            }
            if (stale != null && context != null) {
                try { context.unbindService(stale); } catch (Throwable ignored) {}
            }
        }

        private void drop(Target target) {
            synchronized (lock) {
                if (binder == target.binder) {
                    binder = null;
                    renewLatchLocked();
                }
            }
        }
    }
}
