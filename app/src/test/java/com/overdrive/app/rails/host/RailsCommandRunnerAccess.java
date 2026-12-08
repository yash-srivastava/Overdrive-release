package com.overdrive.app.rails.host;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.VehicleCommand;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicInteger;

/** Test access to the rails' package-private command runner: submits one command to a runner on a fake car. */
public final class RailsCommandRunnerAccess {
    private RailsCommandRunnerAccess() {}

    /** What one submit did: its RailsContract status, and how many results the client heard right away. */
    public static final class Outcome {
        public final int status;
        public final int resultsHeard;

        Outcome(int status, int resultsHeard) {
            this.status = status;
            this.resultsHeard = resultsHeard;
        }
    }

    public static Outcome submit(VehicleCommand command) {
        AtomicInteger heard = new AtomicInteger();
        RailsCommandRunner runner = new RailsCommandRunner(new RailsCommandRunner.Vehicle() {
            @Override public JSONObject execute(RailsCommandRunner.Route route) throws Exception {
                return new JSONObject().put("success", true);
            }

            @Override public int readback(VehicleCommand c) {
                return com.overdrive.rails.VehicleSnapshot.UNKNOWN;
            }

            @Override public boolean stepUpBlocks(String gate) {
                return false;
            }
        }, (client, result) -> heard.incrementAndGet(), () -> { }, DaemonLogger.getInstance("RailsTest"));
        try {
            int status = runner.submit(null, command);
            return new Outcome(status, heard.get());
        } finally {
            runner.shutdown();
        }
    }
}
