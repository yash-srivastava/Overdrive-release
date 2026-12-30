package com.overdrive.app.server;

import com.overdrive.app.camera.dilink5.ClusterTransport;
import com.overdrive.app.launcher.ClusterAppDensity;
import com.overdrive.app.launcher.DiLink5ClusterCast;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.BoundedShell;
import com.overdrive.app.navmap.cluster.MapNotificationAccess;
import com.overdrive.app.services.ClusterTextInputAccess;
import com.overdrive.app.util.ShellUser;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.URLDecoder;

/** Uses HttpServer's normal authenticated routing; never a local-auth bypass. */
public final class ClusterAppToolsApiHandler {
    private static final DaemonLogger logger = DaemonLogger.getInstance("ClusterAppTools");

    private ClusterAppToolsApiHandler() {}

    public static boolean handle(String method, String path, String body, OutputStream out)
            throws Exception {
        String clean = path.split("\\?", 2)[0];
        if (clean.equals("/api/cluster/apps/session") && method.equals("GET")) {
            HttpResponse.sendJson(out, sessionSnapshot().toString());
            return true;
        }
        if (clean.equals(ClusterTextInputAccess.PATH) && method.equals("POST")) {
            if (!keyboardCallerAllowed(HttpServer.callerFacts())) {
                HttpResponse.sendJson(out, 403, "{\"success\":false}");
                return true;
            }
            // The keyboard reads the cluster's windows per display, which Android has from 11 on.
            boolean listed = android.os.Build.VERSION.SDK_INT >= 30
                    && ClusterTextInputAccess.ensureListed(ClusterAppToolsApiHandler::settingsShell);
            logger.info("Cluster keyboard: accessibility service listed=" + listed);
            HttpResponse.sendJson(out, new JSONObject().put("success", listed).toString());
            return true;
        }
        if (clean.equals(MapNotificationAccess.PATH) && method.equals("POST")) {
            if (!keyboardCallerAllowed(HttpServer.callerFacts())) {
                HttpResponse.sendJson(out, 403, "{\"success\":false}");
                return true;
            }
            JSONObject request;
            try {
                request = new JSONObject(body == null || body.isEmpty() ? "{}" : body);
            } catch (org.json.JSONException malformed) {
                request = new JSONObject();
            }
            Object raw = request.opt("allowed");
            if (!(raw instanceof Boolean)) {
                HttpResponse.sendJsonError(out, "allowed must be true or false");
                return true;
            }
            boolean allowed = (Boolean) raw;
            boolean done = MapNotificationAccess.set(allowed, ShellUser.targetUserId(),
                    ClusterAppToolsApiHandler::settingsShell);
            logger.info("Cluster notification access: allowed=" + allowed + " done=" + done);
            HttpResponse.sendJson(out, new JSONObject().put("success", done).put("allowed", allowed).toString());
            return true;
        }
        if (!clean.equals("/api/cluster/apps/density")) return false;
        String pkg;
        if (method.equals("GET")) {
            pkg = queryPackage(path);
            if (!ClusterAppDensity.isValidPreferencePackage(pkg)) {
                HttpResponse.sendJsonError(out, "Invalid package");
                return true;
            }
            HttpResponse.sendJson(out, new JSONObject()
                    .put("success", true).put("package", pkg)
                    .put("dpi", ClusterAppDensity.preferredDpi(pkg))
                    .put("density", ClusterAppDensity.status())
                    .put("appliesOnNextCast", true).toString());
            return true;
        }
        if (method.equals("POST")) {
            JSONObject request = new JSONObject(body == null || body.isEmpty() ? "{}" : body);
            pkg = request.optString("package", "");
            Object raw = request.opt("dpi");
            // Reject fractional/coerced numbers rather than silently storing a different value.
            if (!(raw instanceof Number) || !Double.isFinite(((Number) raw).doubleValue())
                    || ((Number) raw).doubleValue() != ((Number) raw).intValue()) {
                HttpResponse.sendJsonError(out, "DPI must be 0 (unchanged) or an integer from 96 to 480");
                return true;
            }
            int dpi = ((Number) raw).intValue();
            boolean saved = ClusterAppDensity.savePreference(pkg, dpi);
            HttpResponse.sendJson(out, new JSONObject().put("success", saved)
                    .put("package", pkg).put("dpi", dpi).put("appliesOnNextCast", true)
                    .put("reason", saved ? "" : "Invalid density preference or save failed").toString());
            return true;
        }
        return false;
    }

    /** The cast for the cluster keyboard. Its display holds the app's windows: on a hosted cast (every Sealion 7
     *  app cast) that is the content display, not the panel that shows it. */
    public static JSONObject sessionSnapshot() throws Exception {
        boolean di5 = ClusterTransport.usesHostedProjectionService();
        long generation = di5 ? DiLink5ClusterCast.currentSessionGeneration() : 0L;
        String pkg = di5 ? DiLink5ClusterCast.getCastPackage() : null;
        int id = di5 ? DiLink5ClusterCast.currentContentDisplayId() : -1;
        boolean casting = di5 && generation > 0L && pkg != null && id > 0
                && DiLink5ClusterCast.isProjectionSourceActive()
                && generation == DiLink5ClusterCast.currentSessionGeneration()
                && id == DiLink5ClusterCast.currentContentDisplayId()
                && pkg.equals(DiLink5ClusterCast.getCastPackage());
        return new JSONObject().put("success", true).put("di5", di5)
                .put("casting", casting).put("displayId", casting ? id : -1)
                .put("package", casting ? pkg : "").put("generation", casting ? generation : 0L);
    }

    /** OverDrive's main app on this head unit: loopback, not relayed by a tunnel, its own peer UID. */
    static boolean keyboardCallerAllowed(HttpServer.CallerFacts f) {
        return f != null && f.loopback && !f.tunnelRelayed && OverDriveApps.isMainApp(f.peerUid());
    }

    /** One {@code settings} command as the shell, 3 s at most: its output, or null when it failed. */
    private static String settingsShell(String command) {
        BoundedShell.Result result = BoundedShell.run(command, 3_000L);
        return result.ok() ? result.output : null;
    }

    private static String queryPackage(String path) throws Exception {
        int q = path.indexOf('?');
        if (q < 0) return "";
        for (String field : path.substring(q + 1).split("&")) {
            String[] parts = field.split("=", 2);
            if (parts.length == 2 && parts[0].equals("package")) {
                return URLDecoder.decode(parts[1], "UTF-8");
            }
        }
        return "";
    }
}
