package com.overdrive.app.server;

import java.io.OutputStream;

/**
 * {@code POST /api/cluster/reclaim} (#1687): take the Sealion 7 HDMI cluster back from CarPlay's
 * map, which the car often leaves holding the cluster after a route ends. Re-presents OverDrive's
 * own active cast only; it never starts a cast. Behind {@link AuthMiddleware} like every /api/
 * route; the in-process key-mapping action reaches it through the exact-path automation allowlist.
 */
final class ClusterReclaimApiHandler {

    static final String PATH = "/api/cluster/reclaim";

    private ClusterReclaimApiHandler() {}

    static boolean handle(String method, String path, OutputStream out) throws Exception {
        String clean = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
        if (!PATH.equals(clean)) return false;
        if (!"POST".equals(method)) {
            HttpResponse.sendJsonNoCors(out, 405, "{\"success\":false,\"error\":\"method not allowed\"}");
            return true;
        }
        boolean sent = com.overdrive.app.launcher.DiLink5ClusterCast.reclaimFromCarPlay();
        if (sent) {
            HttpResponse.sendJson(out, "{\"success\":true}");
        } else {
            HttpResponse.sendJsonError(out, Messages.get("errors.cluster_reclaim_unavailable"));
        }
        return true;
    }
}
