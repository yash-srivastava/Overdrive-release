package com.overdrive.app.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The owner's Telegram bot during a hidden Service Mode visit: asked to run while the car is on, however it came to
 * be down, only when Telegram is set up to run, and given back to parked-only mode once the visit is over.
 */
public class ServiceVisitTelegramKeeperTest {

    /** AccSentryDaemon as the keeper sees it, with the Telegram reconciler's latest request. */
    private static final class Car implements ServiceVisitTelegramKeeper.Host {
        boolean on = true;
        long generation = 5L;
        boolean hidden;
        Boolean telegram = Boolean.TRUE;
        /** What the reconciler was last asked for, as the ACC transition left it: the car-on stop. */
        boolean botWanted;
        final List<String> requests = new ArrayList<>();

        @Override public boolean carOn() { return on; }
        @Override public long generation() { return generation; }
        @Override public boolean hiddenVisit() { return hidden; }
        @Override public Boolean telegramEnabled() { return telegram; }

        @Override public void request(long gen, boolean running) {
            requests.add(gen + ":" + (running ? "run" : "stop"));
            botWanted = running;
        }

        @Override public void log(String message) { }
    }

    private final Car car = new Car();
    private final ServiceVisitTelegramKeeper keeper = new ServiceVisitTelegramKeeper(car);

    @Test
    public void botStartedForHiddenVisitWhenStopped() {
        // Parked-only mode stopped the bot at ACC on; then a hidden visit started with the car still on.
        car.hidden = true;
        keeper.tick();
        assertEquals(Collections.singletonList("5:run"), car.requests);
        assertTrue(car.botWanted);

        // AccSentryDaemon starts with the car on mid-visit: the transition's stop asks for the start instead.
        car.generation = 6L;
        car.botWanted = false;
        assertTrue(keeper.keepInsteadOfStop(6L));
        assertEquals(Arrays.asList("5:run", "6:run"), car.requests);
        assertTrue(car.botWanted);
    }

    @Test
    public void parkedOnlyComesBackOnceTheVisitIsOver() {
        car.hidden = true;
        keeper.tick();
        keeper.tick();
        car.hidden = false;
        keeper.tick();
        keeper.tick();
        // The start is asked for while the visit lasts, the car-on stop once, then nothing more.
        assertEquals(Arrays.asList("5:run", "5:run", "5:stop"), car.requests);
        assertFalse(car.botWanted);
    }

    @Test
    public void withoutAVisitTheStopRunsAndNothingIsAsked() {
        assertFalse(keeper.keepInsteadOfStop(5L));
        keeper.tick();
        keeper.tick();
        assertTrue(car.requests.isEmpty());
    }

    @Test
    public void onlyWhenTheOwnersTelegramIsSetUpToRun() {
        car.hidden = true;
        car.telegram = Boolean.FALSE;
        assertFalse("not set up: the stop runs as before", keeper.keepInsteadOfStop(5L));
        keeper.tick();
        car.telegram = null;
        assertFalse("unreadable: nothing is started", keeper.keepInsteadOfStop(5L));
        keeper.tick();
        assertTrue(car.requests.isEmpty());
    }

    @Test
    public void parkedTheParksOwnStartOwnsTheBot() {
        car.hidden = true;
        car.on = false;
        assertFalse(keeper.keepInsteadOfStop(5L));
        keeper.tick();
        assertTrue(car.requests.isEmpty());

        // Kept while on, then parked with the visit over: the next car-on stop decides, not the status check.
        car.on = true;
        keeper.tick();
        car.on = false;
        car.hidden = false;
        keeper.tick();
        assertEquals(Collections.singletonList("5:run"), car.requests);
    }

    @Test
    public void accSentryDaemonWiresTheKeeperIntoItsStopAndStatusCheck() throws Exception {
        String acc = read("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        int stopFrom = acc.indexOf("private static boolean stopTelegramDaemonIfAutoStarted(");
        String stop = acc.substring(stopFrom, acc.indexOf("\n    }\n", stopFrom));
        int parkedOnly = stop.indexOf("isTelegramParkedOnlyMode()");
        int keep = stop.indexOf("if (serviceVisitTelegram.keepInsteadOfStop(transitionGeneration)) {");
        int stopping = stop.indexOf("Stopping Telegram daemon (vehicle on)");
        assertTrue(parkedOnly > 0 && keep > parkedOnly && stopping > keep);

        int statusFrom = acc.indexOf("private static void startStatusMonitoring()");
        String status = acc.substring(statusFrom, acc.indexOf("\n    }\n", statusFrom));
        assertTrue(status.contains("serviceVisitTelegram.tick();"));

        int hostFrom = acc.indexOf("new ServiceVisitTelegramKeeper(new ServiceVisitTelegramKeeper.Host() {");
        String host = acc.substring(hostFrom, acc.indexOf("\n            });\n", hostFrom));
        assertTrue(host.contains("return !latestSentryTransition.sentryMode;"));
        assertTrue(host.contains("return latestSentryTransition.generation;"));
        assertTrue(host.contains("com.overdrive.app.config.ServiceVisit.isHiddenInConfig()"));
        // Set up to run is the start path's own test; its checks (user stop, parked marker) stay in force.
        assertTrue(host.contains("return isTelegramAutoStartEnabled();"));
        assertTrue(host.contains("telegramReconciler.request(generation, running);"));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            for (Path candidate : new Path[] {current.resolve(relativePath),
                    current.resolve(relativePath.replaceFirst("^app/", ""))}) {
                if (Files.isRegularFile(candidate)) {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
