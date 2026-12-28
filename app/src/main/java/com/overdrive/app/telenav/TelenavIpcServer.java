package com.overdrive.app.telenav;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.overdrive.app.auth.AuthManager;
import com.overdrive.app.server.PeerUid;
import com.telenav.app.external.constants.FavoriteType;
import com.telenav.app.external.model.search.Address;
import com.telenav.app.external.model.search.Place;
import com.telenav.app.external.model.userservice.UserDataResult;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Localhost IPC listener that runs in the APP process and binds Telenav's OEM
 * AIDL on behalf of the daemon. The daemon's HTTP server ({@code :8080}) cannot
 * {@code bindService} itself — its synthetic {@code ActivityThread} isn't an
 * AMS-registered app process ("Unable to find app for caller … when binding
 * service") — so {@link TelenavDebugApiHandler} forwards Telenav requests here
 * over {@code 127.0.0.1:19882}, mirroring the app→daemon {@code DaemonIpcClient}
 * socket in reverse. It also draws the destination card ({@link NavPromptOverlay})
 * for {@link DeferredNavManager}, so it listens on cars without Telenav too.
 *
 * <p>This app and the OverDrive Launcher are known by the peer socket's UID. The camera daemon
 * runs as the shell UID, which adb shell and tunnel helpers share, so its requests (and any whose
 * UID can't be read) must carry its signed token ({@link NavIpcGate}, {@link NavIpcClient}); every
 * other UID is refused at accept. Telenav calls run one at a time, as before; the card is drawn
 * beside them.
 *
 * <p>Protocol: one line of JSON request in, one line of JSON response out.
 * Started from {@code OverdriveApplication.onCreate}; listens in the main app process only.
 */
public final class TelenavIpcServer {

    private static final String TAG = "TelenavIpc";
    public static final int PORT = 19882;
    /** The real requests are under 2 KB; a longer line is dropped unread. */
    private static final int MAX_LINE_BYTES = 16 * 1024;
    private static final int BIND_ATTEMPTS = 6;
    private static final long BIND_RETRY_MS = 10_000L;
    /** Main-thread work that started before its wait ended is given this much more to finish. */
    private static final long STARTED_WAIT_MS = 2_000L;
    /** The request line must arrive this fast. */
    private static final int REQUEST_READ_MS = 3_000;
    /** How long a token check waits for the app's own copy of the access code to be fetched. */
    private static final long OWN_COPY_WAIT_MS = 2_000L;

    // Query every bucket: null / "" (unfiltered) plus each named FavoriteType.
    private static final String[] TYPES = {
            null, "", "Home", "Work", "Normal", "School", "Gym", "Daycare", "Custom",
    };

    private static volatile boolean started = false;
    private static Context appCtx;

    /** Telenav binds one at a time, as when every request ran on the accept thread. */
    private static final Object TELENAV_LOCK = new Object();
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            0, 3, 30L, TimeUnit.SECONDS, new SynchronousQueue<Runnable>(), r -> {
                Thread t = new Thread(r, "telenav-ipc-req");
                t.setDaemon(true);
                return t;
            });

    private static final NavIpcGate.Packages PACKAGES = new NavIpcGate.Packages() {
        @Override
        public String[] packagesFor(int uid) {
            Context c = appCtx;
            return c == null ? null : c.getPackageManager().getPackagesForUid(uid);
        }

        @Override
        public boolean signedLikeThisApp(int uid) {
            Context c = appCtx;
            return c != null && c.getPackageManager().checkSignatures(uid, Process.myUid())
                    == PackageManager.SIGNATURE_MATCH;
        }
    };

    // The daemon's tokens are checked only against the app's own private copy of the device secret,
    // never the shared config's handoff offer, which any app can write. With no up-to-date copy yet
    // (fresh install, data clear, restore) the copy is fetched once, on this worker thread, and the
    // token checked again: the daemon is not locked out meanwhile.
    private static final NavIpcGate.Tokens TOKENS = (subject, token) -> {
        if (ownSecretValid(subject, token)) return true;
        try {
            AuthManager.ensureOwnSecretCopy(OWN_COPY_WAIT_MS);
        } catch (Throwable unavailable) {
            // checked again below all the same
        }
        boolean ok = ownSecretValid(subject, token);
        if (NavIpcGate.logNow(ok ? -3 : -4, System.currentTimeMillis())) {
            if (ok) Log.i(TAG, "the app's own copy of the access code was brought up to date; daemon request accepted");
            else Log.w(TAG, "a daemon request was refused: its token doesn't match the app's own copy of the access code");
        }
        return ok;
    };

    private static boolean ownSecretValid(String subject, String token) {
        try {
            return AuthManager.validateThumbTokenOwnSecret(subject, token);
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private TelenavIpcServer() {}

    public static synchronized void start(Context ctx) {
        if (started) return;
        appCtx = ctx.getApplicationContext();
        // One listener, in the main process: the card and the Telenav bridge live there.
        if (!isMainProcess(appCtx)) return;
        Thread t = new Thread(TelenavIpcServer::serve, "telenav-ipc");
        t.setDaemon(true);
        t.start();
        started = true;
    }

    private static boolean isMainProcess(Context ctx) {
        try {
            return ctx.getPackageName().equals(Application.getProcessName());
        } catch (Throwable t) {
            return true;
        }
    }

    private static void serve() {
        logUidLookup();
        for (int attempt = 1; attempt <= BIND_ATTEMPTS; attempt++) {
            ServerSocket server = null;
            try {
                server = new ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1"));
                Log.i(TAG, "listening on 127.0.0.1:" + PORT);
                while (true) {
                    admit(server.accept());
                }
            } catch (Exception e) {
                Log.w(TAG, "server not running: " + e.getMessage());
            } finally {
                if (server != null) try { server.close(); } catch (Exception ignore) {}
            }
            try {
                Thread.sleep(BIND_RETRY_MS);
            } catch (InterruptedException interrupted) {
                return;
            }
        }
    }

    // Whether this process can read who connects (the kernel's socket tables): connects to itself and
    // compares. Without it every caller, this app too, needs the daemon's token; nothing is locked out.
    private static void logUidLookup() {
        boolean works = false;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             Socket out = new Socket()) {
            probe.setSoTimeout(2000);
            out.connect(new InetSocketAddress("127.0.0.1", probe.getLocalPort()), 2000);
            try (Socket in = probe.accept()) {
                works = PeerUid.of(in) == Process.myUid();
            }
        } catch (Exception e) {
            works = false;
        }
        if (works) {
            Log.i(TAG, "peer UID lookup works: OverDrive's apps are known by UID, the daemon by its token");
        } else {
            Log.w(TAG, "peer UID lookup unavailable (socket tables unreadable): every caller needs the daemon's token");
        }
    }

    private static String uidText(int uid) {
        return uid == PeerUid.UNKNOWN ? "unknown" : String.valueOf(uid);
    }

    /** The peer's UID decides at accept: refused, trusted, or held to the daemon's token; a request runs on a worker. */
    private static void admit(Socket client) {
        int uid = PeerUid.of(client);
        NavIpcGate.Caller caller = NavIpcGate.callerOf(uid, Process.myUid(), PACKAGES, System.currentTimeMillis());
        if (caller == NavIpcGate.Caller.REFUSED) {
            if (NavIpcGate.logNow(uid, System.currentTimeMillis())) {
                Log.w(TAG, "refused a connection from uid " + uidText(uid));
            }
            closeQuietly(client);
            return;
        }
        try {
            WORKERS.execute(() -> handle(client, caller, uid));
        } catch (RejectedExecutionException busy) {
            closeQuietly(client);
        }
    }

    private static void handle(Socket socket, NavIpcGate.Caller caller, int uid) {
        try {
            // The daemon writes its line as soon as it connects: a silent caller doesn't hold a worker.
            socket.setSoTimeout(REQUEST_READ_MS);
            String line = readLine(new BufferedInputStream(socket.getInputStream(), 2048));
            PrintWriter writer = new PrintWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
            JSONObject resp;
            try {
                JSONObject req = NavIpcGate.requestOf(caller, line, TOKENS);
                if (req == null) {
                    if (NavIpcGate.logNow(uid, System.currentTimeMillis())) {
                        Log.w(TAG, "refused a request from uid " + uidText(uid) + ": no valid daemon token");
                    }
                    resp = new JSONObject();
                    resp.put("success", false);
                    resp.put("error", "not authorized");
                } else {
                    resp = dispatch(req);
                }
            } catch (Exception e) {
                resp = new JSONObject();
                try {
                    resp.put("success", false);
                    resp.put("error", String.valueOf(e.getMessage()));
                } catch (JSONException ignore) {}
            }
            writer.println(resp.toString());
        } catch (Exception e) {
            Log.e(TAG, "handle failed: " + e.getMessage());
        } finally {
            closeQuietly(socket);
        }
    }

    /** One UTF-8 line without its line break; null at once-closed input; throws past {@link #MAX_LINE_BYTES}. */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (buf.size() >= MAX_LINE_BYTES) throw new IOException("request line too long");
            buf.write(b);
        }
        if (b < 0 && buf.size() == 0) return null;
        String s = new String(buf.toByteArray(), StandardCharsets.UTF_8);
        return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
    }

    private static void closeQuietly(Socket s) {
        try { s.close(); } catch (Exception ignore) {}
    }

    private static JSONObject dispatch(JSONObject req) throws Exception {
        String op = req.optString("op", "");
        if ("showNavPrompt".equals(op)) {
            return showNavPrompt(req);
        }
        if ("dismissNavPrompt".equals(op)) {
            return dismissNavPrompt(req);
        }
        synchronized (TELENAV_LOCK) {
            return dispatchTelenav(op, req);
        }
    }

    private static JSONObject dispatchTelenav(String op, JSONObject req) throws Exception {
        if ("getFavorites".equals(op)) {
            return getFavorites();
        }
        if ("addFavorite".equals(op)) {
            return addFavorite(req);
        }
        if ("navigate".equals(op)) {
            return navigate(req);
        }
        if ("navState".equals(op)) {
            JSONObject o = new JSONObject();
            if (appCtx == null) { o.put("success", false); o.put("error", "no app context"); return o; }
            o.put("success", true);
            o.put("navState", TelenavClient.getNavState(appCtx, 20_000));
            return o;
        }
        if ("stopNav".equals(op)) {
            JSONObject o = new JSONObject();
            if (appCtx == null) { o.put("success", false); o.put("error", "no app context"); return o; }
            o.put("success", TelenavClient.stopNav(appCtx, 20_000));
            return o;
        }
        JSONObject o = new JSONObject();
        o.put("success", false);
        o.put("error", "unknown op: " + op);
        return o;
    }

    /**
     * Deferred navigate: the daemon queued a target and, on ACC-on (or for Muse, in Park), asks us
     * (app process) to draw the floating prompt. Must run on the main thread — WindowManager
     * overlay + Telenav bind live here. A request without {@code source} is a phone target, drawn
     * as it always was.
     */
    private static JSONObject showNavPrompt(JSONObject req) throws Exception {
        JSONObject o = new JSONObject();
        if (appCtx == null) { o.put("success", false); o.put("error", "no app context"); return o; }
        final String name = req.optString("name", "Shared location");
        final double lat = req.getDouble("lat");
        final double lng = req.getDouble("lng");
        TelenavActions.validateCoordinates(lat, lng);
        final boolean fromMuse = DeferredNavEntry.SOURCE_MUSE.equals(req.optString("source", ""));
        final DeferredNavEntry.Prompt card = fromMuse ? DeferredNavEntry.promptFrom(req) : null;
        if (fromMuse && card == null) {
            o.put("success", false);
            o.put("error", "unusable destination");
            return o;
        }
        // A phone target only ever opens in Telenav: no card where Telenav isn't, as before.
        if (!fromMuse && !TelenavActions.isAvailable(appCtx)) {
            o.put("success", false);
            o.put("error", "Telenav navigation service unavailable");
            return o;
        }
        Boolean shown = onMain(() -> card == null
                ? NavPromptOverlay.show(appCtx, name, lat, lng)
                : NavPromptOverlay.showDestination(appCtx, card), 5_000L);
        if (shown == null) {
            o.put("success", false);
            o.put("error", "main thread unavailable");
            return o;
        }
        o.put("success", shown.booleanValue());
        if (!shown) o.put("error", "navigation prompt unavailable");
        return o;
    }

    /** Takes a Muse destination card down when it is still on screen; {@code dismissed} says whether it was. */
    private static JSONObject dismissNavPrompt(JSONObject req) throws Exception {
        JSONObject o = new JSONObject();
        final String id = req.optString("id", "");
        if (!DeferredNavEntry.isSafeId(id)) {
            o.put("success", false);
            o.put("error", "bad id");
            return o;
        }
        Boolean dismissed = onMain(() -> NavPromptOverlay.dismissMuse(id), 3_000L);
        if (dismissed == null) {
            o.put("success", false);
            o.put("error", "main thread unavailable");
            return o;
        }
        o.put("success", true);
        o.put("dismissed", dismissed.booleanValue());
        return o;
    }

    /** {@code task} on the main thread, its answer matching the screen ({@link MainThreadCall}); null when it can't be posted. */
    private static Boolean onMain(Callable<Boolean> task, long waitMs) throws Exception {
        Handler main = new Handler(Looper.getMainLooper());
        return MainThreadCall.call(main::post, task, waitMs, STARTED_WAIT_MS);
    }

    /** Build a Telenav Place from a request. Coordinates are required; placeId must be non-null. */
    private static Place buildPlace(JSONObject req) throws JSONException {
        return TelenavActions.buildPlace(
                req.optString("name", ""),
                req.getDouble("lat"),
                req.getDouble("lng"),
                FavoriteType.Normal,
                req.optString("placeId", null),
                req.optString("formattedAddress", null));
    }

    private static JSONObject navigate(JSONObject req) throws Exception {
        JSONObject o = new JSONObject();
        if (appCtx == null) {
            o.put("success", false);
            o.put("error", "no app context");
            return o;
        }
        Place place = buildPlace(req);
        if (req.optBoolean("replace", false)) {
            // Force a fresh route (REPLACE): stop any active nav first, then start.
            try { TelenavClient.stopNav(appCtx, 20_000); } catch (Exception ignore) {}
            try {
                Thread.sleep(1200);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        }
        boolean started = TelenavClient.startNavigation(appCtx, 20_000, place);
        o.put("success", started);
        if (!started) o.put("error", "Telenav startNavigation returned false");
        o.put("wrote", new JSONObject()
                .put("name", req.optString("name", ""))
                .put("lat", req.getDouble("lat"))
                .put("lng", req.getDouble("lng")));
        return o;
    }

    private static JSONObject addFavorite(JSONObject req) throws Exception {
        JSONObject o = new JSONObject();
        if (appCtx == null) {
            o.put("success", false);
            o.put("error", "no app context");
            return o;
        }
        final String type = FavoriteType.Normal;
        final String name = req.optString("name", "");
        final double lat = req.getDouble("lat");
        final double lng = req.getDouble("lng");
        final Place place = buildPlace(req);

        // Read back the bucket after adding so we can confirm it landed + its type.
        JSONObject readback = TelenavClient.withUserData(appCtx, 20_000, svc -> {
            svc.addFavorite(type, place);
            JSONObject rb = new JSONObject();
            try {
                UserDataResult r = svc.getFavorites(type);
                rb.put("bucketType", type);
                rb.put("maxCount", r == null ? -1 : r.getMaxCount());
                rb.put("places", placesToJson(r == null ? null : r.getData()));
            } catch (Exception e) {
                rb.put("readbackError", String.valueOf(e.getMessage()));
            }
            return rb;
        });
        o.put("success", true);
        o.put("wrote", new JSONObject()
                .put("favoriteType", type).put("name", name).put("lat", lat).put("lng", lng));
        o.put("readback", readback);
        return o;
    }

    private static JSONObject getFavorites() throws Exception {
        if (appCtx == null) {
            JSONObject o = new JSONObject();
            o.put("success", false);
            o.put("error", "no app context");
            return o;
        }
        JSONObject result = TelenavClient.withUserData(appCtx, 20_000, svc -> {
            JSONObject o = new JSONObject();
            JSONArray buckets = new JSONArray();
            for (String type : TYPES) {
                JSONObject b = new JSONObject();
                b.put("queryType", type == null ? JSONObject.NULL : type);
                try {
                    UserDataResult r = svc.getFavorites(type);
                    b.put("resultType", r == null ? JSONObject.NULL : r.getType());
                    b.put("maxCount", r == null ? -1 : r.getMaxCount());
                    b.put("places", placesToJson(r == null ? null : r.getData()));
                } catch (Exception e) {
                    b.put("error", String.valueOf(e.getMessage()));
                }
                buckets.put(b);
            }
            o.put("favorites", buckets);
            try {
                UserDataResult recent = svc.getRecent();
                JSONObject rc = new JSONObject();
                rc.put("maxCount", recent == null ? -1 : recent.getMaxCount());
                rc.put("places", placesToJson(recent == null ? null : recent.getData()));
                o.put("recent", rc);
            } catch (Exception e) {
                o.put("recentError", String.valueOf(e.getMessage()));
            }
            return o;
        });
        result.put("success", true);
        return result;
    }

    private static JSONArray placesToJson(List<Place> places) throws JSONException {
        JSONArray arr = new JSONArray();
        if (places == null) return arr;
        for (Place p : places) {
            if (p == null) continue;
            JSONObject j = new JSONObject();
            try {
                j.put("placeName", p.getPlaceName());
                j.put("displayLabel", p.getPlaceDisplayLabel());
                j.put("favoriteType", p.getFavoriteType());
                j.put("placeType", p.getPlaceType());
                j.put("placeId", p.getPlaceId());
                j.put("geoLat", p.getGeoLatitude());
                j.put("geoLng", p.getGeoLongitude());
                j.put("navLat", p.getNavLatitude());
                j.put("navLng", p.getNavLongitude());
                Address a = p.getAddress();
                if (a != null) j.put("formattedAddress", a.getFormattedAddress());
            } catch (Throwable t) {
                j.put("parseError", String.valueOf(t.getMessage()));
            }
            arr.put(j);
        }
        return arr;
    }
}
