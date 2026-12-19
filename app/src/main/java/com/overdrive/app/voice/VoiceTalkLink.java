package com.overdrive.app.voice;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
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
 * signed like this app, or the official launcher, is heard. Made on the first chips that carry a talk state, so a car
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
    private static final VoiceTalkPolicy.Watch<Messenger> watch = new VoiceTalkPolicy.Watch<>();
    private static final VoiceTalkPolicy.LevelGate gate = new VoiceTalkPolicy.LevelGate();
    /** The last caller found signed like us: one package manager read per launcher process. */
    private static volatile int allowedUid = -1;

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
            watch.clear(to);
            return;
        }
        if (to.equals(watch.get())) return;
        watch.set(to);
        gate.reset();
        try {
            to.getBinder().linkToDeath(() -> watch.clear(to), 0);
        } catch (RemoteException dead) {
            watch.clear(to);
            return;
        }
        Log.i(TAG, "a launcher watches the talk buttons' level");
    }

    /** The level sink: the engine's thread while a turn listens. Paced here, sent on the link's thread. */
    private static void onLevel(float level) {
        Handler h = handler;
        if (h == null || watch.get() == null) return;
        int code = gate.next(SystemClock.uptimeMillis(), level);
        if (code >= 0) h.obtainMessage(SEND_LEVEL, code, 0).sendToTarget();
    }

    /** A caller signed like this app (the rails' signature permission's rule), or the official launcher. */
    private static boolean allowed(int uid) {
        if (uid < 0) return false;
        if (uid == allowedUid) return true;
        Context c = app;
        if (c == null) return false;
        boolean ok;
        try {
            PackageManager pm = c.getPackageManager();
            ok = uid == Process.myUid()
                    || pm.checkSignatures(Process.myUid(), uid) == PackageManager.SIGNATURE_MATCH
                    || OfficialLauncher.isCaller(pm, uid);
        } catch (RuntimeException unavailable) {
            ok = false;
        }
        if (ok) allowedUid = uid;
        else Log.w(TAG, "a press from uid " + uid + " refused");
        return ok;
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
