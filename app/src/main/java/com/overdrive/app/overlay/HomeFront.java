package com.overdrive.app.overlay;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Messenger;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.BuildConfig;
import com.overdrive.app.overlay.glass.GlassThemeSpec;
import com.overdrive.app.rails.host.OfficialLauncher;
import com.overdrive.rails.RailsContract;
import com.overdrive.rails.bar.BarContract;

import java.util.HashSet;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * OverDrive's own home in front of the main screen, as the launcher says itself ({@link BarContract#ACTION_HOME_FRONT},
 * from a process holding the rails' signature permission, or on a build that carries no launcher from the official
 * launcher, by the PendingIntent it carries: {@link Sender}), with what the main app's floating windows over it need: its
 * look, the room its own bar takes, and whether it shows the status chips itself. One per process, so every overlay
 * reads the same state: the first {@link #ensure} registers on the application context and asks the home once (it
 * may have come to the front first, at boot). The home's process dying while in front reads as the home leaving.
 *
 * <p>Apart from that state, {@link #look} keeps the home's look as it said it last, in front or not (it says it when it
 * leaves the front, and when it changes while away), for what the home shows outside its own window: a map in one of
 * its panes or in a layout slot keeps to it ({@link LookListener}). It goes with the home's process.
 *
 * <p>So does {@link #topShowsStatus}: the launcher's top band over apps shows the main app's status chips
 * ({@link BarContract#EXTRA_TOP_SHOWS_STATUS}), so the floating pill steps aside over apps too, and comes back the moment
 * the band stops showing them or the launcher's process dies.
 *
 * <p>And so does {@link #launcherTheme}: the launcher's look, accent and glass ({@link BarContract#EXTRA_THEME_LOOK}),
 * which the main app's floating glass widgets over other apps draw in while their theme follows it; an older launcher
 * says none, and the launcher's process dying takes it away.
 *
 * <p>And so does {@link #clusterNight}: the launcher's day or night for OverDrive's layouts on the driver's cluster
 * ({@link BarContract#EXTRA_CLUSTER_NIGHT}), while its "Cluster follows day / night" is on; an older launcher, the
 * setting off or the launcher's process dying leaves the cluster to decide itself.
 *
 * <p>Listeners and state changes run on the main thread; {@link #state}, {@link #look}, {@link #launcherTheme} and
 * {@link #clusterNight} may be read from any thread.
 */
public final class HomeFront {
    private static final String TAG = "HomeFront";

    /** Hears every change of {@link #state}, and of {@link #topShowsStatus} (with the state as it is). Main thread. */
    public interface Listener {
        void onHomeFront(@NonNull State state);
    }

    /** Hears every change of {@link #look}. Main thread. */
    public interface LookListener {
        /** The home's look: dark true, light false; null once nothing is known of it any more. */
        void onHomeLook(@Nullable Boolean night);
    }

    /** Hears every change of {@link #launcherTheme}. Main thread. */
    public interface ThemeListener {
        /** The launcher's theme as it says it now; null once there is none (an older launcher, or its process died). */
        void onLauncherTheme(@Nullable LauncherTheme theme);
    }

    /** The launcher's theme as it said it last: its look, accent and glass, and its own day or night. Immutable. */
    public static final class LauncherTheme {
        /** The launcher's night, as its home shows it (Glass Day says day at night too). */
        public final boolean night;
        @NonNull public final GlassThemeSpec spec;

        public LauncherTheme(boolean night, @NonNull GlassThemeSpec spec) {
            this.night = night;
            this.spec = spec;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof LauncherTheme)) return false;
            LauncherTheme t = (LauncherTheme) o;
            return night == t.night && spec.equals(t.spec);
        }

        @Override
        public int hashCode() {
            return spec.hashCode() * 2 + (night ? 1 : 0);
        }

        @NonNull
        @Override
        public String toString() {
            return (night ? "night " : "day ") + spec;
        }
    }

    /** What one broadcast carries, read by name: an {@link Intent}'s extras, or a map in tests. */
    interface Extras {
        boolean has(@NonNull String key);

        @Nullable
        String string(@NonNull String key);

        int integer(@NonNull String key);

        boolean bool(@NonNull String key);
    }

    /**
     * The launcher's theme while the process that said it lives. Pure, so it is tested on the JVM; the binder is the
     * broadcast's {@link BarContract#EXTRA_HOME_ALIVE} (any token in tests).
     */
    static final class ThemeState {
        /**
         * The launcher's theme as one {@link BarContract#ACTION_HOME_FRONT} says it, or null: an older launcher (no
         * {@link BarContract#EXTRA_THEME_LOOK}), a look this app doesn't know, or no night said with it.
         */
        @Nullable
        static LauncherTheme parse(@NonNull Extras e) {
            if (!e.has(BarContract.EXTRA_THEME_LOOK) || !e.has(BarContract.EXTRA_HOME_NIGHT)) return null;
            GlassThemeSpec spec = GlassThemeSpec.of(e.string(BarContract.EXTRA_THEME_LOOK),
                    e.has(BarContract.EXTRA_THEME_ACCENT) ? Integer.valueOf(e.integer(BarContract.EXTRA_THEME_ACCENT)) : null,
                    e.string(BarContract.EXTRA_THEME_STYLE),
                    e.has(BarContract.EXTRA_THEME_TRANSPARENCY) ? Integer.valueOf(e.integer(BarContract.EXTRA_THEME_TRANSPARENCY)) : null,
                    e.has(BarContract.EXTRA_THEME_BLUR) ? Integer.valueOf(e.integer(BarContract.EXTRA_THEME_BLUR)) : null);
            return spec == null ? null : new LauncherTheme(e.bool(BarContract.EXTRA_HOME_NIGHT), spec);
        }

        @Nullable private LauncherTheme theme;
        @Nullable private Object alive;

        @Nullable
        LauncherTheme theme() {
            return theme;
        }

        @Nullable
        Object alive() {
            return alive;
        }

        /**
         * What one broadcast said ([said] null: none, an older launcher), with the binder that dies with its process (null:
         * nothing to watch it by, so none is taken); true when the theme changed.
         */
        boolean take(@Nullable LauncherTheme said, @Nullable Object binder) {
            LauncherTheme next = binder != null ? said : null;
            alive = next != null ? binder : null;
            if (next == null ? theme == null : next.equals(theme)) return false;
            theme = next;
            return true;
        }

        /** Process {@code binder} died; true when that was the theme's, which is gone now. */
        boolean died(@Nullable Object binder) {
            if (binder == null || binder != alive) return false;
            alive = null;
            if (theme == null) return false;
            theme = null;
            return true;
        }
    }

    /**
     * The launcher's day or night for OverDrive's cluster layouts ({@link BarContract#EXTRA_CLUSTER_NIGHT}) while the
     * process that said it lives. Pure, so it is tested on the JVM; the binder is the broadcast's
     * {@link BarContract#EXTRA_HOME_ALIVE} (any token in tests).
     */
    static final class ClusterNight {
        @Nullable private Boolean night;
        @Nullable private Object alive;

        /** True night, false day; null: the cluster decides itself. */
        @Nullable
        Boolean night() {
            return night;
        }

        @Nullable
        Object alive() {
            return alive;
        }

        /**
         * What one broadcast said ([said] null: the launcher's setting is off, or an older launcher), with the binder that
         * dies with its process (null: nothing to watch it by, so nothing is taken); true when that changed it.
         */
        boolean take(@Nullable Boolean said, @Nullable Object binder) {
            Boolean next = binder != null ? said : null;
            alive = next != null ? binder : null;
            if (next == null ? night == null : next.equals(night)) return false;
            night = next;
            return true;
        }

        /** Process {@code binder} died; true when it had said the night, which is gone now. */
        boolean died(@Nullable Object binder) {
            if (binder == null || binder != alive) return false;
            alive = null;
            if (night == null) return false;
            night = null;
            return true;
        }
    }

    /** The home's look as it said it last, in front or not. Pure, so it is tested on the JVM. */
    static final class LastLook {
        @Nullable private Boolean night;

        @Nullable
        Boolean night() {
            return night;
        }

        /** What one broadcast said of the look ([said] null: nothing, an older home); true when the look changed. */
        boolean take(@Nullable Boolean said) {
            if (said == null || said.equals(night)) return false;
            night = said;
            return true;
        }

        /** The home's process is gone: nothing is known of its look; true when something was. */
        boolean forget() {
            if (night == null) return false;
            night = null;
            return true;
        }
    }

    /**
     * Whether the launcher's top band shows the chips, as its last broadcast said, while its process lives. Pure, so it
     * is tested on the JVM (times are uptime ms, passed in); the binder is the broadcast's
     * {@link BarContract#EXTRA_HOME_ALIVE} (any token in tests).
     *
     * <p>As the home leaves, the band over the next app says so a moment after the home does (core decides, then the
     * launcher draws and says it). If this launcher's band has shown the chips, the pill waits for that word rather than
     * flash in between, {@link #GRACE_MS} at most: the recording and microphone indicators are never missing longer.
     */
    static final class TopStatus {
        /** The longest the pill waits for the band's word as the home leaves. */
        static final long GRACE_MS = 500L;

        private boolean shows;
        /** The launcher's process that spoke last, watched for dying. */
        @Nullable private Object launcher;
        /** That process's band has shown the chips over an app: it is on and has chips to show. */
        private boolean showedChips;
        /** The pill waits for the band until then; -1: not waiting. */
        private long waitUntil = -1L;

        boolean shows() {
            return shows;
        }

        /** The launcher's process to watch for dying (null: none). */
        @Nullable
        Object launcher() {
            return launcher;
        }

        /**
         * What one broadcast said, with the binder that dies with its process (null: none, so nothing to watch it by,
         * and the pill stays); true when that changed whether the band shows the chips, or ended a wait for it.
         */
        boolean take(boolean said, @Nullable Object binder) {
            if (binder != launcher) {
                // Another process (the launcher restarted): what the last one's band did says nothing of this one's.
                launcher = binder;
                showedChips = false;
            }
            boolean next = said && binder != null;
            boolean ended = false;
            if (next) {
                showedChips = true;
                ended = waitUntil >= 0L;
                waitUntil = -1L;
            }
            if (next == shows) return ended;
            shows = next;
            return true;
        }

        /** Process {@code binder} died; true when that was the band's and it showed the chips or was waited for. */
        boolean died(@Nullable Object binder) {
            if (binder == null || binder != launcher) return false;
            launcher = null;
            showedChips = false;
            boolean was = shows || waitUntil >= 0L;
            shows = false;
            waitUntil = -1L;
            return was;
        }

        /**
         * OverDrive's home left the front (it said so) at {@code now}: if this launcher's band has shown the chips, the
         * pill waits for it; true when a wait began (end it at {@link #waitEndsAt}).
         */
        boolean homeLeft(long now) {
            if (!showedChips || launcher == null || shows) return false;
            waitUntil = now + GRACE_MS;
            return true;
        }

        /** The home came to the front: no wait (it shows the chips itself). */
        void homeCame() {
            waitUntil = -1L;
        }

        /** When the current wait ends; -1 when not waiting. */
        long waitEndsAt() {
            return waitUntil;
        }

        /** The pill waits for the band at {@code now}. */
        boolean waiting(long now) {
            return waitUntil >= 0L && now < waitUntil;
        }

        /** At {@code now}: the wait is over without the band's word; true when it was waiting (the pill comes back). */
        boolean waitOver(long now) {
            if (waitUntil < 0L || now < waitUntil) return false;
            waitUntil = -1L;
            return true;
        }

        /**
         * The floating pill steps aside: OverDrive's home in front shows the chips itself, or the top band over the app
         * in front does.
         */
        static boolean pillAside(@NonNull State home, boolean topShows) {
            return (home.front && home.showsStatus) || topShows;
        }

        /** {@link #pillAside(State, boolean)}, or the pill waits for the band at {@code now} as the home left. */
        boolean pillAside(@NonNull State home, long now) {
            return pillAside(home, shows) || waiting(now);
        }
    }

    /** What the home said last. Immutable. */
    public static final class State {
        public static final State AWAY = new State(false, null, 0, 0, false);

        /** The home is the activity in front. */
        public final boolean front;
        /** Its look is dark; null: it didn't say (an older home), the app's own theme applies. */
        @Nullable public final Boolean night;
        /** Px its own bar takes at the bottom of the screen (DiLink 4/5); 0 while core's bar lies below its window. */
        public final int bottomPx;
        /** Px its status strip takes at the top of the screen; 0 when its layout has none (Clear's panel). */
        public final int topPx;
        /** It shows the main app's status chips in its own header ({@link BarContract#ACTION_HOME_STATUS}). */
        public final boolean showsStatus;

        public State(boolean front, @Nullable Boolean night, int topPx, int bottomPx, boolean showsStatus) {
            this.front = front;
            this.night = front ? night : null;
            this.topPx = front ? Math.max(0, Math.min(topPx, 400)) : 0;
            this.bottomPx = front ? Math.max(0, Math.min(bottomPx, 600)) : 0;
            this.showsStatus = front && showsStatus;
        }

        /** The night look a floating window over the screen takes: the home's while it's in front and said, else [appNight]. */
        public boolean night(boolean appNight) {
            return night != null ? night : appNight;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof State)) return false;
            State s = (State) o;
            return front == s.front && topPx == s.topPx && bottomPx == s.bottomPx && showsStatus == s.showsStatus
                    && (night == null ? s.night == null : night.equals(s.night));
        }

        @Override
        public int hashCode() {
            return (front ? 1 : 0) + 2 * bottomPx + 3 * topPx + (showsStatus ? 4096 : 0) + (night == null ? 0 : night ? 8192 : 16384);
        }

        @NonNull
        @Override
        public String toString() {
            return front ? "front(night=" + night + ", top=" + topPx + ", bottom=" + bottomPx + ", chips=" + showsStatus + ")"
                    : "away";
        }
    }

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<LookListener> lookListeners = new CopyOnWriteArrayList<>();
    private static volatile State state = State.AWAY;
    private static final LastLook lastLook = new LastLook();
    private static volatile Boolean look;
    /** The home's process, for {@link #look}: it said its look from there, front or not. */
    private static IBinder lookAlive;
    private static final IBinder.DeathRecipient lookDied = () -> main.post(() -> {
        lookAlive = null;
        if (lastLook.forget()) tellLook();
    });
    /** The launcher's top band shows the chips ({@link TopStatus}), and the launcher's process it said so from. */
    private static final TopStatus topStatus = new TopStatus();
    private static volatile boolean topShows;
    /** The pill waits for the band until then (uptime ms; -1: not waiting), for {@link #pillAside} on any thread. */
    private static volatile long topWaitUntil = -1L;
    private static IBinder topAlive;
    private static final IBinder.DeathRecipient topDied = () -> main.post(() -> {
        IBinder b = topAlive;
        topAlive = null;
        if (topStatus.died(b)) tellTop();
    });
    /** The pill's wait for the band is over (it didn't say in time): the pill comes back. */
    private static final Runnable topWaitOver = () -> {
        if (topStatus.waitOver(android.os.SystemClock.uptimeMillis())) {
            Log.i(TAG, "OverDrive's top band didn't say it shows the chips in " + TopStatus.GRACE_MS
                    + " ms; the pill is back");
            tellTop();
        }
    };
    /** The launcher's theme ({@link ThemeState}), the process it said it from, and who hears it. */
    private static final ThemeState themeState = new ThemeState();
    private static volatile LauncherTheme theme;
    private static IBinder themeAlive;
    private static final CopyOnWriteArrayList<ThemeListener> themeListeners = new CopyOnWriteArrayList<>();
    private static final IBinder.DeathRecipient themeDied = () -> main.post(() -> {
        IBinder b = themeAlive;
        themeAlive = null;
        if (themeState.died(b)) tellTheme();
    });
    /** The launcher's day or night for the cluster ({@link ClusterNight}), and the process it said it from. */
    private static final ClusterNight clusterState = new ClusterNight();
    private static volatile Boolean clusterNight;
    private static IBinder clusterAlive;
    private static final IBinder.DeathRecipient clusterDied = () -> main.post(() -> {
        IBinder b = clusterAlive;
        clusterAlive = null;
        if (clusterState.died(b)) tellCluster();
    });
    /** The home has spoken at least once in this process: it is installed, on and running. */
    private static volatile boolean heard;
    private static boolean registered;
    private static IBinder alive;
    private static final IBinder.DeathRecipient died = () -> main.post(() -> apply(State.AWAY, null));

    private static final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !BarContract.ACTION_HOME_FRONT.equals(intent.getAction())) return;
            hear(intent);
        }
    };

    /**
     * lv2-contribaudit: a build that carries no launcher also hears the official launcher, which can't hold the rails'
     * permission there: from anyone, on the sender thread, and only what {@link Sender#official} vouches for goes on to
     * the main thread, in order.
     */
    private static final BroadcastReceiver fromOfficial = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !BarContract.ACTION_HOME_FRONT.equals(intent.getAction())) return;
            if (Sender.official(context, Sender.of(intent))) main.post(() -> hear(intent));
        }
    };

    /** One word from the home. Main thread. */
    @MainThread
    private static void hear(@NonNull Intent intent) {
        Messenger m = intent.getParcelableExtra(BarContract.EXTRA_HOME_ALIVE);
        heard = true;
        IBinder binder = m != null ? m.getBinder() : null;
        apply(parse(intent), binder);
        Boolean said = intent.hasExtra(BarContract.EXTRA_HOME_NIGHT)
                ? intent.getBooleanExtra(BarContract.EXTRA_HOME_NIGHT, false) : null;
        takeLook(said, binder);
        // an older launcher has no top band: it never says, which reads false
        takeTop(intent.getBooleanExtra(BarContract.EXTRA_TOP_SHOWS_STATUS, false), binder);
        // an older launcher says no theme: the widgets keep their own
        takeTheme(ThemeState.parse(extras(intent)), binder);
        // the setting off, or an older launcher, says no cluster night: the cluster decides itself
        takeCluster(intent.hasExtra(BarContract.EXTRA_CLUSTER_NIGHT)
                ? intent.getBooleanExtra(BarContract.EXTRA_CLUSTER_NIGHT, false) : null, binder);
    }

    /**
     * lv2-contribaudit: a build that carries no launcher (a contributor's, signed with another key) and the official
     * launcher, which can't hold the rails' signature permission there. The launcher's broadcast is taken only when its
     * PendingIntent ({@link BarContract#EXTRA_HOME_SENDER}) was made by the official launcher (the system vouches for a
     * creator; {@link OfficialLauncher}), and broadcasts to it go without asking for the permission
     * ({@link OfficialLauncher#launcherReceiverPermission}). The binder and package manager calls for both run on a
     * thread of its own, made only in such a build; an allowed creator is kept {@link #KEEP_MS}, so the accent's
     * changes (Pace) cost one call each.
     */
    static final class Sender {
        static final long KEEP_MS = 5_000L;
        private static final int MAX_LOGGED = 16;

        private static Handler handler;
        // the sender thread's
        private static int keptUid = -1;
        private static long keptAt;
        private static final HashSet<Integer> logged = new HashSet<>();

        private Sender() {}

        static synchronized Handler handler() {
            if (handler == null) {
                HandlerThread t = new HandlerThread("HomeFrontSender");
                t.start();
                handler = new Handler(t.getLooper());
            }
            return handler;
        }

        /** The broadcast's PendingIntent, or null (none, or extras that can't be read). */
        @Nullable
        static PendingIntent of(@NonNull Intent intent) {
            try {
                return intent.getParcelableExtra(BarContract.EXTRA_HOME_SENDER);
            } catch (RuntimeException unreadable) {
                return null;
            }
        }

        /**
         * Sender thread: whether the official launcher made {@code token}. A launcher signed like this app is heard by
         * {@link #receiver} with the permission instead, silently here; any other creator is logged once.
         */
        static boolean official(@NonNull Context context, @Nullable PendingIntent token) {
            int uid = OfficialLauncher.creatorOf(token);
            if (uid < 0) return false;
            long now = SystemClock.elapsedRealtime();
            if (uid == keptUid && now - keptAt < KEEP_MS) return true;
            PackageManager pm = context.getPackageManager();
            if (OfficialLauncher.isCaller(pm, uid)) {
                if (keptUid != uid) {
                    Log.i(TAG, "OverDrive's home is the official launcher (uid " + uid + "; this app has another key)");
                }
                keptUid = uid;
                keptAt = now;
                return true;
            }
            if (uid == keptUid) keptUid = -1;
            if (!signedLikeThisApp(pm, uid) && logged.size() < MAX_LOGGED && logged.add(uid)) {
                Log.w(TAG, "a home-front broadcast from uid " + uid + " refused: not the official launcher");
            }
            return false;
        }

        private static boolean signedLikeThisApp(@NonNull PackageManager pm, int uid) {
            try {
                return pm.checkSignatures(Process.myUid(), uid) == PackageManager.SIGNATURE_MATCH;
            } catch (RuntimeException unavailable) {
                return false;
            }
        }
    }

    /** [i]'s extras for {@link ThemeState#parse}. */
    @NonNull
    private static Extras extras(@NonNull Intent i) {
        return new Extras() {
            @Override
            public boolean has(@NonNull String key) {
                return i.hasExtra(key);
            }

            @Nullable
            @Override
            public String string(@NonNull String key) {
                return i.getStringExtra(key);
            }

            @Override
            public int integer(@NonNull String key) {
                return i.getIntExtra(key, 0);
            }

            @Override
            public boolean bool(@NonNull String key) {
                return i.getBooleanExtra(key, false);
            }
        };
    }

    private HomeFront() {}

    /** The home's state as the extras of an {@link BarContract#ACTION_HOME_FRONT} say it. */
    @NonNull
    static State parse(@NonNull Intent i) {
        boolean front = i.getBooleanExtra(BarContract.EXTRA_HOME_FRONT, false);
        Boolean night = i.hasExtra(BarContract.EXTRA_HOME_NIGHT)
                ? i.getBooleanExtra(BarContract.EXTRA_HOME_NIGHT, false) : null;
        // an older home doesn't say: it can't show the chips, so the floating pill stays
        boolean chips = i.getBooleanExtra(BarContract.EXTRA_HOME_SHOWS_STATUS, false);
        return new State(front, night, i.getIntExtra(BarContract.EXTRA_HOME_TOP, 0),
                i.getIntExtra(BarContract.EXTRA_HOME_BOTTOM, 0), chips);
    }

    /**
     * Starts following the home, once per process; later calls do nothing. Any thread (the cluster's HUD calls it from
     * its own); what the home says is heard on the main thread.
     */
    @AnyThread
    public static synchronized void ensure(@NonNull Context context) {
        if (registered) return;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            register(app, receiver, RailsContract.PERMISSION, main);
            // lv2-contribaudit: a build that carries no launcher hears the official one too (Sender)
            if (!BuildConfig.CARRIES_LAUNCHER) register(app, fromOfficial, null, Sender.handler());
            registered = true;
            sendToLauncher(app, new Intent(BarContract.ACTION_HOME_FRONT_QUERY).setPackage(BarContract.LAUNCHER_PACKAGE));
        } catch (Throwable t) {
            Log.w(TAG, "home-front receiver unavailable: " + t.getMessage());
        }
    }

    private static void register(@NonNull Context app, @NonNull BroadcastReceiver r, @Nullable String permission,
                                 @NonNull Handler on) {
        IntentFilter f = new IntentFilter(BarContract.ACTION_HOME_FRONT);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(r, f, permission, on, Context.RECEIVER_EXPORTED);
        } else {
            app.registerReceiver(r, f, permission, on);
        }
    }

    /**
     * An explicit broadcast to OverDrive's launcher (the query here; the home's chips): it must hold the rails'
     * permission, as always, and goes out on the caller's thread. lv2-contribaudit: a build that carries no launcher
     * sends it from {@link Sender}'s thread, to the official launcher without asking for the permission it can't hold
     * there. Any thread.
     */
    @AnyThread
    public static void sendToLauncher(@NonNull Context context, @NonNull Intent intent) {
        if (BuildConfig.CARRIES_LAUNCHER || !BarContract.LAUNCHER_PACKAGE.equals(intent.getPackage())) {
            context.sendBroadcast(intent, RailsContract.PERMISSION);
            return;
        }
        Sender.handler().post(() -> {
            try {
                context.sendBroadcast(intent,
                        OfficialLauncher.launcherReceiverPermission(context.getPackageManager(), false));
            } catch (Throwable t) {
                Log.w(TAG, "broadcast to the launcher not sent: " + t.getMessage());
            }
        });
    }

    /** What the home said last ({@link State#AWAY} until it said anything). Any thread. */
    @NonNull
    public static State state() {
        return state;
    }

    /**
     * The night look for a floating window shown now: the home's while OverDrive's home is in front and says it, else
     * the app's own ({@link #appNight}). Any thread.
     */
    public static boolean night(@NonNull Context context) {
        return state.night(appNight(context));
    }

    /** The app's own night: its day/night setting when it has one, else the system's dark theme. */
    public static boolean appNight(@NonNull Context context) {
        int mode = androidx.appcompat.app.AppCompatDelegate.getDefaultNightMode();
        if (mode == androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES) return true;
        if (mode == androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO) return false;
        return (context.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    /**
     * The home's look as it said it last, in front or not: dark true, light false; null until it said one (an older
     * home, or none has run in this process), and again once its process died. Any thread.
     */
    @Nullable
    public static Boolean look() {
        return look;
    }

    /** Hears every change of {@link #look} from now on (not the current one). */
    public static void addLookListener(@NonNull LookListener l) {
        lookListeners.addIfAbsent(l);
    }

    public static void removeLookListener(@NonNull LookListener l) {
        lookListeners.remove(l);
    }

    @MainThread
    private static void takeLook(@Nullable Boolean said, @Nullable IBinder binder) {
        if (said == null) return;
        if (binder != null && binder != lookAlive) {
            if (lookAlive != null) {
                try { lookAlive.unlinkToDeath(lookDied, 0); } catch (Throwable ignored) {}
            }
            lookAlive = null;
            try {
                binder.linkToDeath(lookDied, 0);
                lookAlive = binder;
            } catch (RemoteException dead) {
                if (lastLook.forget()) tellLook();
                return;
            }
        }
        if (lastLook.take(said)) tellLook();
    }

    @MainThread
    private static void tellLook() {
        Boolean night = lastLook.night();
        look = night;
        Log.i(TAG, "OverDrive's home look: " + (night == null ? "unknown" : night ? "night" : "day"));
        for (LookListener l : lookListeners) {
            try {
                l.onHomeLook(night);
            } catch (Throwable t) {
                Log.w(TAG, "look listener failed: " + t.getMessage());
            }
        }
    }

    /**
     * The launcher's top band over the app in front shows the main app's status chips now, so the floating pill steps
     * aside; false the moment it stops or the launcher's process dies. Any thread.
     */
    public static boolean topShowsStatus() {
        return topShows;
    }

    /**
     * The floating pill steps aside now: the home in front or the top band shows the chips, or, the home having just
     * left, the pill waits a moment for the band to say so ({@link TopStatus#GRACE_MS}). Any thread.
     */
    public static boolean pillAside() {
        long wait = topWaitUntil;
        return TopStatus.pillAside(state, topShows) || (wait >= 0L && android.os.SystemClock.uptimeMillis() < wait);
    }

    @MainThread
    private static void takeTop(boolean said, @Nullable IBinder binder) {
        // The launcher's process, whatever it said: its band's word (and a wait for it) goes with it.
        IBinder watch = binder;
        if (watch != topAlive) {
            if (topAlive != null) {
                try { topAlive.unlinkToDeath(topDied, 0); } catch (Throwable ignored) {}
            }
            topAlive = null;
            if (watch != null) {
                try {
                    watch.linkToDeath(topDied, 0);
                    topAlive = watch;
                } catch (RemoteException dead) {
                    // Dead already: the band shows nothing.
                    watch = null;
                }
            }
        }
        if (topStatus.take(said && watch != null, watch)) tellTop();
    }

    /** The home left the front by its own word: the pill may wait for the band. Before the listeners hear the home go. */
    @MainThread
    private static void homeLeft() {
        main.removeCallbacks(topWaitOver);
        if (!topStatus.homeLeft(android.os.SystemClock.uptimeMillis())) return;
        topWaitUntil = topStatus.waitEndsAt();
        main.postDelayed(topWaitOver, TopStatus.GRACE_MS);
    }

    @MainThread
    private static void tellTop() {
        topShows = topStatus.shows();
        topWaitUntil = topStatus.waitEndsAt();
        if (topWaitUntil < 0L) main.removeCallbacks(topWaitOver);
        Log.i(TAG, topShows ? "OverDrive's top band shows the status chips" : "OverDrive's top band no longer shows the chips");
        State s = state;
        for (Listener l : listeners) {
            try {
                l.onHomeFront(s);
            } catch (Throwable t) {
                Log.w(TAG, "listener failed: " + t.getMessage());
            }
        }
    }

    /**
     * The launcher's theme as it said it last, from a process that still lives: null until it said one (an older
     * launcher never does), and again once that process died. Any thread.
     */
    @Nullable
    public static LauncherTheme launcherTheme() {
        return theme;
    }

    /**
     * The launcher's theme as an intent's extras say it (the {@link BarContract#EXTRA_THEME_LOOK} family and
     * {@link BarContract#EXTRA_HOME_NIGHT}, as on its broadcast: the launcher's start of OverDrive Map carries them),
     * validated as the broadcast's are; null when they name no look this app knows, or can't be read. It says nothing of
     * who sent it: a start any app may make. Any thread.
     */
    @Nullable
    public static LauncherTheme themeOf(@NonNull Intent intent) {
        try {
            return ThemeState.parse(extras(intent));
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /** Hears every change of {@link #launcherTheme} from now on (not the current one). */
    public static void addThemeListener(@NonNull ThemeListener l) {
        themeListeners.addIfAbsent(l);
    }

    public static void removeThemeListener(@NonNull ThemeListener l) {
        themeListeners.remove(l);
    }

    @MainThread
    private static void takeTheme(@Nullable LauncherTheme said, @Nullable IBinder binder) {
        IBinder watch = said != null ? binder : null;
        if (watch != themeAlive) {
            if (themeAlive != null) {
                try { themeAlive.unlinkToDeath(themeDied, 0); } catch (Throwable ignored) {}
            }
            themeAlive = null;
            if (watch != null) {
                try {
                    watch.linkToDeath(themeDied, 0);
                    themeAlive = watch;
                } catch (RemoteException dead) {
                    // Dead already: no theme.
                    watch = null;
                }
            }
        }
        if (themeState.take(watch != null ? said : null, watch)) tellTheme();
    }

    @MainThread
    private static void tellTheme() {
        LauncherTheme t = themeState.theme();
        theme = t;
        Log.i(TAG, t == null ? "the launcher's theme: none" : "the launcher's theme: " + t);
        for (ThemeListener l : themeListeners) {
            try {
                l.onLauncherTheme(t);
            } catch (Throwable e) {
                Log.w(TAG, "theme listener failed: " + e.getMessage());
            }
        }
    }

    /**
     * OverDrive's cluster layouts follow this while their theme is Auto: the launcher's night (true) or day (false), as
     * its last broadcast said with "Cluster follows day / night" on; null while that's off, until a launcher said it (an
     * older one never does), and again once its process died. Any thread.
     */
    @Nullable
    public static Boolean clusterNight() {
        return clusterNight;
    }

    @MainThread
    private static void takeCluster(@Nullable Boolean said, @Nullable IBinder binder) {
        IBinder watch = said != null ? binder : null;
        if (watch != clusterAlive) {
            if (clusterAlive != null) {
                try { clusterAlive.unlinkToDeath(clusterDied, 0); } catch (Throwable ignored) {}
            }
            clusterAlive = null;
            if (watch != null) {
                try {
                    watch.linkToDeath(clusterDied, 0);
                    clusterAlive = watch;
                } catch (RemoteException dead) {
                    // Dead already: the cluster decides itself.
                    watch = null;
                }
            }
        }
        if (clusterState.take(watch != null ? said : null, watch)) tellCluster();
    }

    @MainThread
    private static void tellCluster() {
        Boolean n = clusterState.night();
        clusterNight = n;
        Log.i(TAG, n == null ? "the cluster's day/night: its own" : "the cluster's day/night: the launcher's " + (n ? "night" : "day"));
    }

    /** Px a bottom-anchored floating window rises by now: the home's own bar while it is in front. Any thread. */
    public static int bottomLift() {
        return state.bottomPx;
    }

    /** Px a top-anchored floating window drops by now: the home's status strip while it is in front. Any thread. */
    public static int topLift() {
        return state.topPx;
    }

    /** True once the home has said anything in this process (it is installed, on and has run). Any thread. */
    public static boolean heard() {
        return heard;
    }

    /** Hears every change from now on (not the current state). */
    public static void addListener(@NonNull Listener l) {
        listeners.addIfAbsent(l);
    }

    public static void removeListener(@NonNull Listener l) {
        listeners.remove(l);
    }

    @MainThread
    private static void apply(@NonNull State next, @Nullable IBinder binder) {
        if (alive != null && alive != binder) {
            try { alive.unlinkToDeath(died, 0); } catch (Throwable ignored) {}
            alive = null;
        }
        if (next.front && binder != null && alive == null) {
            try {
                binder.linkToDeath(died, 0);
                alive = binder;
            } catch (RemoteException dead) {
                next = State.AWAY;
            }
        }
        if (!next.front && alive != null) {
            try { alive.unlinkToDeath(died, 0); } catch (Throwable ignored) {}
            alive = null;
        }
        if (next.equals(state)) return;
        State was = state;
        state = next;
        if (was.front != next.front) {
            Log.i(TAG, next.front ? "OverDrive's home is in front: " + next : "OverDrive's home left the front");
            if (next.front) {
                topStatus.homeCame();
                topWaitUntil = -1L;
                main.removeCallbacks(topWaitOver);
            } else if (binder != null) {
                // (Not when its process died: nothing is coming.)
                homeLeft();
            }
        }
        for (Listener l : listeners) {
            try {
                l.onHomeFront(next);
            } catch (Throwable t) {
                Log.w(TAG, "listener failed: " + t.getMessage());
            }
        }
    }
}
