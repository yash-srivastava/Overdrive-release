package com.overdrive.app.automation;

import android.content.Context;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.view.KeyEvent;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.logging.DaemonLogger;

import java.util.List;

/**
 * Live access to other apps' media sessions, shared by the "Media session" condition
 * ({@link com.overdrive.app.automation.condition.MediaSessionCondition}) and the "Send media
 * key to app" action ({@link com.overdrive.app.automation.action.MediaKeyAction}).
 *
 * <p>Every call queries {@link MediaSessionManager#getActiveSessions} at that moment (one
 * binder call, no cache, no poller), so a condition sees the session as it is when the
 * condition is evaluated. The daemon runs as the shell UID, which holds
 * MEDIA_CONTENT_CONTROL, so a null notification listener is accepted.
 */
public final class MediaSessions {

    private static final DaemonLogger log = DaemonLogger.getInstance("Automations");

    private MediaSessions() {}

    /**
     * The active session of {@code pkg} right now, or null when it has none or the session
     * service is unavailable (no daemon context yet, permission denied).
     */
    public static MediaController controller(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        try {
            Context ctx = CameraDaemon.getAppContext();
            if (ctx == null) return null;
            MediaSessionManager m = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (m == null) return null;
            List<MediaController> list = m.getActiveSessions(null);
            if (list == null) return null;
            for (MediaController c : list) if (pkg.equals(c.getPackageName())) return c;
        } catch (Throwable t) {
            log.warn("media sessions unavailable: " + t);
        }
        return null;
    }

    /** Lower-case name of a PlaybackState state, as compared by the condition. */
    public static String stateName(PlaybackState st) {
        int s = st == null ? PlaybackState.STATE_NONE : st.getState();
        switch (s) {
            case PlaybackState.STATE_PLAYING: return "playing";
            case PlaybackState.STATE_PAUSED: return "paused";
            case PlaybackState.STATE_STOPPED: return "stopped";
            case PlaybackState.STATE_BUFFERING: return "buffering";
            case PlaybackState.STATE_CONNECTING: return "connecting";
            case PlaybackState.STATE_ERROR: return "error";
            case PlaybackState.STATE_NONE: return "none";
            default: return "state" + s;
        }
    }

    /**
     * Sends one key press (ACTION_DOWN then ACTION_UP) as media button events to the session of
     * {@code pkg}. Returns a short log text describing the outcome.
     */
    public static String sendKey(String pkg, int keycode) {
        MediaController c = controller(pkg);
        if (c == null) return "no media session of " + pkg;
        long t = SystemClock.uptimeMillis();
        boolean down = c.dispatchMediaButtonEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, keycode, 0));
        boolean up = c.dispatchMediaButtonEvent(new KeyEvent(t, SystemClock.uptimeMillis(),
                KeyEvent.ACTION_UP, keycode, 0));
        return "media key " + keycode + " to " + pkg
                + (down && up ? "" : " (not handled: down=" + down + " up=" + up + ")");
    }
}
