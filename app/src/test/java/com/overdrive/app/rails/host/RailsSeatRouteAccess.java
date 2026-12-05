package com.overdrive.app.rails.host;

import com.overdrive.rails.VehicleCommand;

/** Test access to the rails' package-private route for a seat command (#1844). */
public final class RailsSeatRouteAccess {
    private RailsSeatRouteAccess() {}

    /** The route's path and body for {@code c}, or null when the rails don't route it. */
    public static String[] route(VehicleCommand c) {
        RailsCommandRunner.Route r = RailsCommandRunner.route(c);
        return r == null ? null : new String[] {r.path, r.body};
    }
}
