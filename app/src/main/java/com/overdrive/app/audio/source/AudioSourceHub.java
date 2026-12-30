package com.overdrive.app.audio.source;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.rails.CommandResult;
import com.overdrive.rails.widgets.AudioSources;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * audiosrc: core's one audio-source model. The OverDrive Launcher's Music card and source picker (through the widgets
 * rails), the cluster's music element in Custom Layouts and the "next audio source" key all read and switch through
 * it, so they always show the same source.
 *
 * <p>Demand: it follows the car only while someone holds a {@link Lease} (a launcher showing a Music card, the cluster
 * showing music, a switch on its way). Following is callbacks only (the players' sessions, BYD's media centre, the radio
 * while it is the source): nothing polls and nothing runs between changes. A change is read once a burst settles
 * ({@link #SETTLE_MS}); with no lease, nothing is registered at all. The installed apps are listed when following starts
 * and while the picker is open.
 *
 * <p>Switching ({@link #select}, {@link #next}): the source is started (BYD's own command for its media centre's
 * sources, the player's session for the rest), and the switch is CONFIRMED once the car reads that source live, or
 * REVERTED after {@link #CONFIRM_MS}. An app with no session can't be started without its screen: that is REVERTED as
 * unsupported at once, and the launcher opens the app instead.
 *
 * <p>Memory: the source that played last is kept ({@link Platform#remember}, written only when it changes) and read back
 * when core starts ({@link Platform#recall}), so after a reboot or a switch-off the Music card, the picker and the
 * cluster show it again (and Play resumes it) until something else plays, instead of whatever BYD's media centre would
 * resume. Nothing is started by itself.
 *
 * <p>Threads: every read, decision and command runs on the platform's hub thread; {@link #state} may be read anywhere.
 */
public final class AudioSourceHub {
    /** A burst of callbacks (a session's state, its track and BYD's mode together) is read once it settles. */
    static final long SETTLE_MS = 150L;
    /** How long a switch has to read back as the source chosen. */
    static final long CONFIRM_MS = 6_000L;
    /** Looks at a switch before its deadline too, for a source whose change brings no callback (the radio). */
    static final long[] CONFIRM_CHECKS_MS = {1_200L, 3_000L};

    /** {@link Platform#start}'s outcomes. */
    public static final int STARTED = 0, NEEDS_SCREEN = 1, FAILED = 2;

    /** What the hub needs of the head unit: the daemon's is {@link DaemonAudioPlatform}; tests pass their own. */
    public interface Platform {
        /** Hub thread: reads the head unit into [car]; [full] also lists the installed receivers and apps again. */
        void read(@NonNull AudioSourceRules.Car car, boolean full);

        /**
         * Hub thread: follows the car's callbacks, [changed] for a player's and [bydChanged] for BYD's media centre's
         * (either on any thread); [radio] the radio's frequency too. Called again when [radio] changes.
         */
        void follow(@NonNull Runnable changed, @NonNull Runnable bydChanged, boolean radio);

        /** Hub thread: stops following (every callback unregistered). */
        void unfollow();

        /** Hub thread: starts [s] as [car] was read: STARTED, NEEDS_SCREEN or FAILED. */
        int start(@NonNull AudioSourceRules.Source s, @NonNull AudioSourceRules.Car car);

        /**
         * Hub thread: [s]'s own transport, [key] one of WidgetsContract AUDIO_PAUSE, AUDIO_NEXT, AUDIO_PREVIOUS or
         * AUDIO_PLAY (resume): BYD's media centre's for its sources, the player's session for the rest. False when nothing
         * carried it.
         */
        boolean transport(@NonNull AudioSourceRules.Source s, int key, @NonNull AudioSourceRules.Car car);

        /** Whether [start] can start [s] by itself, without its app's screen (for the "next source" key). */
        boolean canStart(@NonNull AudioSourceRules.Source s, @NonNull AudioSourceRules.Car car);

        /** Whether core switches BYD's media centre's own sources on this head unit. */
        boolean switchesByd();

        long nowMs();

        /** Runs [r] on the hub thread after [delayMs]. Any thread. */
        void post(@NonNull Runnable r, long delayMs);

        /** Drops [r] if it is still waiting. Any thread. */
        void cancel(@NonNull Runnable r);

        /** A line for core's log (kinds and counts only). */
        void log(@NonNull String line);

        /** Hub thread: the source that played last as {@link #remember} kept it (across core's restarts), or null. */
        @Nullable
        default AudioSourceRules.Remembered recall() {
            return null;
        }

        /** Hub thread: keeps [last] for {@link #recall}; called only when it changes. */
        default void remember(@NonNull AudioSourceRules.Remembered last) {}
    }

    /** Hears every change of [state], on the hub thread. */
    public interface Listener {
        void onAudio(@NonNull AudioSourceState state);
    }

    /** A switch's progress: CommandResult PHASE_* with a REASON_*, on the hub thread; REQUESTED first when it applies. */
    public interface Done {
        void done(int phase, int reason);
    }

    /** Keeps the hub following the car until released (once). */
    public final class Lease {
        private final String who;
        private boolean released;

        private Lease(String who) {
            this.who = who;
        }

        public void release() {
            synchronized (lock) {
                if (released) return;
                released = true;
                leases--;
                if (leases > 0) return;
            }
            platform.post(AudioSourceHub.this::end, 0L);
        }

        @NonNull
        @Override
        public String toString() {
            return "lease(" + who + ")";
        }
    }

    private static volatile AudioSourceHub daemon;

    /** The daemon's hub (made on first use; nothing follows until someone holds a lease). */
    @NonNull
    public static AudioSourceHub get() {
        AudioSourceHub h = daemon;
        if (h != null) return h;
        synchronized (AudioSourceHub.class) {
            if (daemon == null) daemon = new AudioSourceHub(new DaemonAudioPlatform());
            return daemon;
        }
    }

    private final Platform platform;
    private final Object lock = new Object();
    private int leases; // guarded by lock
    private int pickers; // guarded by lock
    private volatile AudioSourceState state = AudioSourceState.NONE;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    /** BYD's media centre reported last (after any player): its source outranks a paused player's. */
    private volatile boolean bydLatest;

    // hub thread
    private boolean following;
    private boolean radioFollowed;
    @Nullable private String decided;
    /** The source that played last (null for none), read back from the platform once ({@link #recalled}). */
    @Nullable private AudioSourceRules.Remembered remembered;
    private boolean recalled;
    /** What the last decision had playing (null for nothing): a source that starts playing is noted once. */
    @Nullable private String playingNow;
    @Nullable private AudioSourceRules.Car lastCar;
    @Nullable private Pending pending;
    @Nullable private String logged;

    /** A hub on [platform]: the daemon's is {@link #get}; tests make their own. */
    public AudioSourceHub(@NonNull Platform platform) {
        this.platform = platform;
    }

    /** The last decision. Any thread. */
    @NonNull
    public AudioSourceState state() {
        return state;
    }

    public void addListener(@NonNull Listener l) {
        listeners.addIfAbsent(l);
    }

    public void removeListener(@NonNull Listener l) {
        listeners.remove(l);
    }

    /** Follows the car until the lease is released ([who] names the holder in the log). Any thread. */
    @NonNull
    public Lease acquire(@NonNull String who) {
        boolean first;
        synchronized (lock) {
            first = ++leases == 1;
        }
        if (first) platform.post(this::begin, 0L);
        return new Lease(who);
    }

    /**
     * The source picker opened ([open]) or closed: while one is open, every read lists the receivers and apps again,
     * so a phone just connected or an app just installed shows. Opening reads at once. Any thread.
     */
    public void setPicker(boolean open) {
        boolean edge;
        synchronized (lock) {
            int before = pickers;
            pickers = Math.max(0, pickers + (open ? 1 : -1));
            edge = before == 0 && pickers > 0;
        }
        if (edge) platform.post(() -> { if (following) evaluate(true); }, 0L);
    }

    /** Plays source [id] ([done] hears its progress). Any thread. */
    public void select(@NonNull String id, @NonNull Done done) {
        platform.post(() -> selectNow(id, done), 0L);
    }

    /**
     * The current source's own transport ([key] WidgetsContract AUDIO_PAUSE, AUDIO_NEXT, AUDIO_PREVIOUS, AUDIO_PLAY):
     * the radio's next station, a track, play and pause. Play on a source that isn't the current one switches to it
     * ({@link #select}). CONFIRMED once it went out (nothing reads a skip back). Any thread.
     */
    public void transport(@NonNull String id, int key, @NonNull Done done) {
        platform.post(() -> {
            if (lastCar == null || !following) evaluate(lastCar == null);
            AudioSourceRules.Source s = state.source(id);
            AudioSourceRules.Car car = lastCar;
            if (s == null || car == null) {
                done.done(CommandResult.PHASE_REVERTED, CommandResult.REASON_INVALID);
                return;
            }
            if (key == com.overdrive.rails.widgets.WidgetsContract.AUDIO_PLAY && !id.equals(state.current)) {
                selectNow(id, done);
                return;
            }
            boolean ok = platform.transport(s, key, car);
            done.done(ok ? CommandResult.PHASE_CONFIRMED : CommandResult.PHASE_REVERTED,
                    ok ? CommandResult.REASON_OK : CommandResult.REASON_UNSUPPORTED);
            if (ok) changed(); // its state and its station read again once the car settles
        }, 0L);
    }

    /**
     * Plays the next source that can play now and that core can start by itself, after the current one (or the one a
     * switch is on its way to), cycling. REVERTED as unsupported when there is none. Any thread.
     */
    public void next(@NonNull Done done) {
        Lease l = acquire("next");
        platform.post(() -> {
            evaluate(lastCar == null);
            AudioSourceRules.Car car = lastCar;
            String from = pending != null ? pending.id : state.current;
            String id = car == null ? null : AudioSourceRules.next(state.sources, from, s -> platform.canStart(s, car));
            if (id == null) {
                platform.log("audio sources: next: nothing else can play");
                done.done(CommandResult.PHASE_REVERTED, CommandResult.REASON_UNSUPPORTED);
            } else {
                selectNow(id, done);
            }
            l.release();
        }, 0L);
    }

    // ── hub thread ───────────────────────────────────────────────────────────────────────────────────────────────

    private final Runnable evaluateSoon = () -> evaluate(false);
    private final Runnable changedByd = () -> {
        bydLatest = true;
        changed();
    };
    private final Runnable playerChanged = () -> {
        bydLatest = false;
        changed();
    };

    /** Any thread: a callback came; the read waits for the burst to settle. */
    private void changed() {
        platform.cancel(evaluateSoon);
        platform.post(evaluateSoon, SETTLE_MS);
    }

    private void begin() {
        synchronized (lock) {
            if (leases == 0) return;
        }
        if (following) return;
        following = true;
        radioFollowed = false;
        // read first: what the head unit has (BYD's media centre or not) decides what there is to follow
        evaluate(true);
        platform.follow(playerChanged, changedByd, radioFollowed);
    }

    private void end() {
        synchronized (lock) {
            if (leases > 0) return;
        }
        if (!following) return;
        following = false;
        radioFollowed = false;
        platform.cancel(evaluateSoon);
        platform.unfollow();
        platform.log("audio sources: no one follows them now");
    }

    private void evaluate(boolean full) {
        boolean picker;
        synchronized (lock) {
            picker = pickers > 0;
        }
        AudioSourceRules.Car car = new AudioSourceRules.Car();
        car.bydLatest = bydLatest;
        platform.read(car, full || picker);
        lastCar = car;
        if (!recalled) {
            recalled = true;
            remembered = platform.recall();
            if (remembered != null) platform.log("audio sources: " + AudioSources.kindOf(remembered.id) + " played last before core started");
        }
        List<AudioSourceRules.Source> sources = AudioSourceRules.sources(car);
        AudioSourceRules.Current c = AudioSourceRules.current(car, decided, remembered);
        decided = c.id;
        String plays = c.playing ? c.id : null;
        if (plays != null && !plays.equals(playingNow)) keep(plays, car);
        playingNow = plays;
        int flags = car.mediaCentre && platform.switchesByd() ? AudioSources.FLAG_SWITCHES : 0;
        AudioSourceState next = new AudioSourceState(sources, c.id, c.playing, c.detail, c.live, flags,
                AudioSourceRules.player(c.id, car));
        boolean radio = following && car.mediaCentre && AudioSources.RADIO.equals(c.id);
        if (following && radio != radioFollowed) {
            radioFollowed = radio;
            platform.follow(playerChanged, changedByd, radio);
        }
        if (!next.sameAs(state)) {
            state = next;
            String line = next.toString() + " by " + c.why;
            if (!line.equals(logged)) {
                logged = line;
                platform.log("audio sources: " + line);
            }
            for (Listener l : listeners) {
                try {
                    l.onAudio(next);
                } catch (RuntimeException e) {
                    platform.log("audio sources: a listener failed: " + e.getClass().getSimpleName());
                }
            }
        }
        if (pending != null) checkPending(c);
    }

    /**
     * Source [id] starts playing on [car]: it is the one that played last. BYD's media centre's source is noted as it
     * starts (not while it goes on: a switch-off can change what BYD reads), so BYD's source changed since outranks it.
     * Kept only when that changes.
     */
    private void keep(String id, AudioSourceRules.Car car) {
        AudioSourceRules.Remembered was = remembered;
        AudioSourceRules.Remembered now = new AudioSourceRules.Remembered(id,
                car.mediaCentre ? AudioSourceRules.bydSource(car.bydType, car.bydMode) : null);
        if (now.equals(was)) return;
        remembered = now;
        platform.remember(now);
        if (was == null || !was.id.equals(id)) platform.log("audio sources: " + AudioSources.kindOf(id) + " is the one that played last");
    }

    private void selectNow(String id, Done done) {
        if (!AudioSources.validId(id)) {
            done.done(CommandResult.PHASE_REVERTED, CommandResult.REASON_INVALID);
            return;
        }
        if (lastCar == null || !following) evaluate(lastCar == null);
        AudioSourceRules.Car car = lastCar;
        AudioSourceRules.Source s = state.source(id);
        if (s == null || car == null) {
            done.done(CommandResult.PHASE_REVERTED, CommandResult.REASON_INVALID);
            return;
        }
        if (s.ready != AudioSources.READY) {
            done.done(CommandResult.PHASE_REVERTED, CommandResult.REASON_BLOCKED);
            return;
        }
        if (id.equals(state.current) && state.playing && state.live) {
            done.done(CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK);
            return;
        }
        int r = platform.start(s, car);
        platform.log("audio sources: switch to " + s.kind + ": " + (r == STARTED ? "started" : r == NEEDS_SCREEN ? "needs its screen" : "failed"));
        if (r == NEEDS_SCREEN) {
            done.done(CommandResult.PHASE_REVERTED, CommandResult.REASON_UNSUPPORTED);
            return;
        }
        if (r != STARTED) {
            done.done(CommandResult.PHASE_REVERTED, CommandResult.REASON_FAILED);
            return;
        }
        Pending was = pending;
        if (was != null) was.finish(CommandResult.PHASE_REVERTED, CommandResult.REASON_BUSY);
        done.done(CommandResult.PHASE_REQUESTED, CommandResult.REASON_OK);
        Pending p = new Pending(id, done, acquire("switch"), platform.nowMs() + CONFIRM_MS);
        pending = p;
        for (long at : CONFIRM_CHECKS_MS) platform.post(p.check, at);
        platform.post(p.check, CONFIRM_MS);
    }

    private void checkPending(AudioSourceRules.Current c) {
        Pending p = pending;
        if (p == null) return;
        if (p.id.equals(c.id) && c.live) {
            p.finish(CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK);
        } else if (platform.nowMs() >= p.deadline) {
            platform.log("audio sources: the switch to " + AudioSources.kindOf(p.id) + " never read back");
            p.finish(CommandResult.PHASE_REVERTED, CommandResult.REASON_TIMEOUT);
        }
    }

    /** A switch waiting to read back. */
    private final class Pending {
        final String id;
        final Done done;
        final Lease lease;
        final long deadline;
        boolean over;
        final Runnable check = () -> {
            if (!over && pending == this) evaluate(false);
        };

        Pending(String id, Done done, Lease lease, long deadline) {
            this.id = id;
            this.done = done;
            this.lease = lease;
            this.deadline = deadline;
        }

        void finish(int phase, int reason) {
            if (over) return;
            over = true;
            if (pending == this) pending = null;
            platform.cancel(check);
            done.done(phase, reason);
            lease.release();
        }
    }
}
