package com.overdrive.app.voice;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.BuildConfig;
import com.overdrive.app.priority.PriorityClient;
import com.overdrive.app.rails.host.OfficialLauncher;
import com.overdrive.rails.bar.VoiceTalk;

/**
 * The main app's end of the launcher's talk buttons ({@link VoiceTalk}): the Messenger the home's chips carry
 * ({@link VoiceTalk#EXTRA_VOICE_LINK}). A press ({@link VoiceTalk#MSG_TALK}) is the steering-wheel key's push-to-talk,
 * on this link's own thread (it may wait on the engine's lock, never the main thread), answered with
 * {@link VoiceTalk#MSG_TALK_RESULT}. While a launcher watches ({@link VoiceTalk#MSG_WATCH}: a talk button shows) it gets
 * the microphone's level as a turn listens, paced by {@link VoiceTalkPolicy.LevelGate}, and nothing else. Only a caller
 * signed like this app, or the official launcher, is heard ({@link VoiceTalkPolicy.Callers}: asked on each call, an
 * allowed one kept 5 s, each refused one logged once). Made on the first chips that carry a talk state, so a car
 * without the launcher never has the thread.
 */
public final class VoiceTalkLink {
    private static final String TAG = "VoiceTalk";
    /** This link's own message: a paced level goes out (arg1 its code). */
    private static final int SEND_LEVEL = 100;

    private static final Object LOCK = new Object();
    @Nullable private static Messenger messenger;
    @Nullable private static volatile Handler handler;
    @Nullable private static volatile Context app;
    private static final DeathLinks links = new DeathLinks();
    private static final VoiceTalkPolicy.Watch<Messenger> watch = new VoiceTalkPolicy.Watch<>(links);
    private static final VoiceTalkPolicy.LevelGate gate = new VoiceTalkPolicy.LevelGate();
    private static final VoiceTalkPolicy.Callers callers = new VoiceTalkPolicy.Callers();
    /** The last watcher logged (the link's thread): one line per launcher process, not per home shown. */
    @Nullable private static IBinder announced;

    /** Debug builds: a press runs this instead of the engine (StatusOverlayDemoReceiver's scripted turn); else null. */
    @Nullable public static volatile Runnable debugPress;

    private VoiceTalkLink() {
    }

    /** The link, made on first use. Any thread. */
    @NonNull
    public static Messenger messenger(@NonNull Context context) {
        synchronized (LOCK) {
            if (messenger == null) {
                app = context.getApplicationContext();
                HandlerThread t = new HandlerThread("VoiceTalk");
                t.start();
                Handler h = new Handler(t.getLooper(), VoiceTalkLink::handle);
                handler = h;
                messenger = new Messenger(h);
                VoiceTalkState.setLevelSink(VoiceTalkLink::onLevel);
            }
            return messenger;
        }
    }

    private static boolean handle(Message m) {
        switch (m.what) {
            case VoiceTalk.MSG_TALK:
                talk(m.replyTo, m.arg1, m.sendingUid);
                return true;
            case VoiceTalk.MSG_WATCH:
                watch(m.replyTo, m.sendingUid, true);
                return true;
            case VoiceTalk.MSG_UNWATCH:
                watch(m.replyTo, m.sendingUid, false);
                return true;
            case SEND_LEVEL:
                // the link's own: one over the link is refused, its caller checked (a stranger logged once)
                if (!VoiceTalkPolicy.fromInside(m.sendingUid)) {
                    allowed(m.sendingUid);
                    return true;
                }
                int code = m.arg1;
                watch.send(to -> to.send(Message.obtain(null, VoiceTalk.MSG_LEVEL, code, 0)));
                return true;
            default:
                return false;
        }
    }

    /** A press: decided as the chips show it, then the engine's push-to-talk; the answer goes back to [reply]. */
    private static void talk(@Nullable Messenger reply, int id, int uid) {
        int r;
        if (!allowed(uid)) {
            r = VoiceTalk.TALK_REFUSED;
        } else {
            int state = VoiceAssistantRuntime.talkState();
            r = VoiceTalkPolicy.decide(state != VoiceTalk.OFF, state, VoiceAssistantRuntime.callActive(app),
                    PriorityClient.reverse());
            if (r == VoiceTalk.TALK_STARTED || r == VoiceTalk.TALK_ENDED) {
                Runnable demo = BuildConfig.DEBUG ? debugPress : null;
                if (demo != null) demo.run();
                else if (!VoiceAssistantRuntime.pushToTalk()) r = VoiceTalk.TALK_UNAVAILABLE;
            }
        }
        Log.i(TAG, "press " + id + ": " + result(r));
        if (reply == null) return;
        try {
            reply.send(Message.obtain(null, VoiceTalk.MSG_TALK_RESULT, r, id));
        } catch (RemoteException gone) {
            // the launcher went away meanwhile: nothing to tell
        }
    }

    private static void watch(@Nullable Messenger to, int uid, boolean on) {
        if (to == null || !allowed(uid)) return;
        if (!on) {
            watch.stop(to);
            return;
        }
        if (!watch.start(to)) return; // watching already, or dead before it could
        gate.reset();
        IBinder b = to.getBinder();
        if (b == announced) return;
        announced = b;
        Log.i(TAG, "a launcher watches the talk buttons' level");
    }

    /**
     * The watcher's death forgets it: one link, made as it starts watching and undone as it stops or another replaces
     * it, so a home shown and hidden all day never piles them up. Linked and undone on the link's thread; a death
     * arrives on a binder thread.
     */
    private static final class DeathLinks implements VoiceTalkPolicy.Watch.Links<Messenger> {
        @Nullable private IBinder binder;
        @Nullable private IBinder.DeathRecipient recipient;

        @Override
        public boolean link(Messenger to) {
            IBinder b = to.getBinder();
            IBinder.DeathRecipient r = new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    synchronized (DeathLinks.this) {
                        if (recipient == this) {
                            recipient = null;
                            binder = null;
                        }
                    }
                    watch.clear(to);
                }
            };
            try {
                b.linkToDeath(r, 0);
            } catch (RemoteException dead) {
                return false;
            }
            synchronized (this) {
                binder = b;
                recipient = r;
            }
            return true;
        }

        @Override
        public void unlink(Messenger to) {
            IBinder b;
            IBinder.DeathRecipient r;
            synchronized (this) {
                if (binder == null || recipient == null || binder != to.getBinder()) return;
                b = binder;
                r = recipient;
                binder = null;
                recipient = null;
            }
            try {
                b.unlinkToDeath(r, 0);
            } catch (RuntimeException gone) {
                // it died meanwhile: its link went with it
            }
        }
    }

    /** The level sink: the engine's thread while a turn listens. Paced here, sent on the link's thread. */
    private static void onLevel(float level) {
        Handler h = handler;
        if (h == null || watch.get() == null) return;
        int code = gate.next(SystemClock.uptimeMillis(), level);
        if (code >= 0) h.obtainMessage(SEND_LEVEL, code, 0).sendToTarget();
    }

    /** Whether [uid] may use the link now ({@link VoiceTalkPolicy.Callers}). */
    private static boolean allowed(int uid) {
        return callers.allowed(uid, SystemClock.elapsedRealtime(), VoiceTalkLink::signedLikeUs,
                refused -> Log.w(TAG, "a caller with uid " + refused + " refused"));
    }

    /** A caller signed like this app (the rails' signature permission's rule), or the official launcher. */
    private static boolean signedLikeUs(int uid) {
        Context c = app;
        if (c == null) return false;
        try {
            PackageManager pm = c.getPackageManager();
            return uid == Process.myUid()
                    || pm.checkSignatures(Process.myUid(), uid) == PackageManager.SIGNATURE_MATCH
                    || OfficialLauncher.isCaller(pm, uid);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static String result(int r) {
        switch (r) {
            case VoiceTalk.TALK_STARTED: return "started";
            case VoiceTalk.TALK_ENDED: return "ended the turn";
            case VoiceTalk.TALK_OFF: return "assistant off";
            case VoiceTalk.TALK_UNAVAILABLE: return "unavailable";
            case VoiceTalk.TALK_NOT_NOW_CALL: return "not now (call)";
            case VoiceTalk.TALK_NOT_NOW_CAMERA: return "not now (camera view)";
            case VoiceTalk.TALK_REFUSED: return "refused";
            default: return "result " + r;
        }
    }
}
