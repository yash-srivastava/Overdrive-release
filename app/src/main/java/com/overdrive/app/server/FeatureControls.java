package com.overdrive.app.server;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.io.OutputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * A phone control a feature puts on the owner's remote API: {@code GET} and {@code POST /api/feature/<name>}.
 *
 * <ul>
 *   <li>Every request needs a valid session token, from the car itself too: the server sends these routes through
 *   {@link AuthMiddleware#checkJwtOnly}, with no loopback or public-path pass, so a request without one gets the 401
 *   every API route gives. Changes ({@code POST}) also come only from this site's own pages.</li>
 *   <li>Automations' in-process API calls can't reach them (they are not on the automation allowlist).</li>
 *   <li>A name no feature registered is no route: the server answers 404 as for any unknown path.</li>
 * </ul>
 * With nothing registered, nothing here is reachable.
 */
public final class FeatureControls {
    private static final DaemonLogger logger = DaemonLogger.getInstance("FeatureControls");

    public static final String PREFIX = "/api/feature/";
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,31}");
    /** The largest body a feature is handed. */
    static final int MAX_BODY = 16 * 1024;

    /** Answers a feature's route. */
    public interface Handler {
        /**
         * One authenticated request.
         *
         * @param method {@code GET} or {@code POST}
         * @param query the query string without the {@code ?}, or null
         * @param body the request body for a {@code POST}, or null
         * @return the reply; null is a 500
         */
        Reply handle(String method, @Nullable String query, @Nullable String body) throws Exception;
    }

    /** A JSON reply and its HTTP status. */
    public static final class Reply {
        public final int status;
        public final String json;

        private Reply(int status, String json) {
            this.status = status;
            this.json = json;
        }

        public static Reply ok(JSONObject body) {
            return new Reply(200, body.toString());
        }

        public static Reply of(int status, JSONObject body) {
            return new Reply(status, body.toString());
        }

        /** {@code {"success":false,"error":message}} with {@code status}. */
        public static Reply error(int status, String message) {
            JSONObject o = new JSONObject();
            try {
                o.put("success", false);
                o.put("error", message);
            } catch (Exception ignored) {
                // put only throws for a null key.
            }
            return new Reply(status, o.toString());
        }
    }

    private static final Map<String, Handler> HANDLERS = new ConcurrentHashMap<>();

    private FeatureControls() {}

    /** Puts {@code handler} on {@code /api/feature/<name>}; false for a name that can't be a route segment. */
    public static boolean register(String name, Handler handler) {
        if (!validName(name) || handler == null) return false;
        HANDLERS.put(name, handler);
        logger.info("Feature control " + PREFIX + name + " registered");
        return true;
    }

    public static void unregister(String name) {
        if (name != null && HANDLERS.remove(name) != null) logger.info("Feature control " + PREFIX + name + " removed");
    }

    static boolean validName(@Nullable String name) {
        return name != null && NAME.matcher(name).matches();
    }

    /** Whether {@code pathOnly} (no query) is under these routes: the server's session-only check takes it. */
    static boolean matches(@Nullable String pathOnly) {
        return pathOnly != null && pathOnly.startsWith(PREFIX);
    }

    /**
     * Serves an already authenticated request for {@code path} (query included). False when no feature has that name
     * (nothing is written: the server's 404 follows).
     */
    static boolean handle(String method, String path, @Nullable String body, OutputStream out) throws Exception {
        if (!matches(path)) return false;
        int q = path.indexOf('?');
        String name = (q < 0 ? path : path.substring(0, q)).substring(PREFIX.length());
        String query = q < 0 ? null : path.substring(q + 1);
        Handler h = validName(name) ? HANDLERS.get(name) : null;
        if (h == null) return false;
        if (!"GET".equals(method) && !"POST".equals(method)) {
            HttpResponse.sendJsonNoCors(out, 405, Reply.error(405, "Use GET or POST").json);
            return true;
        }
        String in = "POST".equals(method) ? (body == null ? "" : body) : null;
        if (in != null && in.length() > MAX_BODY) {
            HttpResponse.sendJsonNoCors(out, 413, Reply.error(413, "Too large").json);
            return true;
        }
        Reply r;
        try {
            r = h.handle(method, query, in);
        } catch (Throwable t) {
            logger.warn("Feature control " + name + " failed: " + t.getClass().getSimpleName());
            r = null;
        }
        if (r == null) r = Reply.error(500, "The feature could not answer");
        HttpResponse.sendJsonNoCors(out, r.status, r.json);
        return true;
    }
}
