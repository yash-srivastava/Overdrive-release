package com.overdrive.app.daemon;

import static com.overdrive.app.config.SourceTextForTest.body;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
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
 * be down, only when Telegram is set up to run, held until Service Mode clears the visit (also while it ends), and
 * given back to parked-only mode after that.
 */
public class ServiceVisitTelegramKeeperTest {

    /**
     * AccSentryDaemon as the keeper sees it: the latest transition, Service Mode's saved section, and the Telegram
     * reconciler, which (as LatestBooleanReconciler) drops a request it already counts as done unless it is forced.
     */
    private static final class Car implements ServiceVisitTelegramKeeper.Host {
        boolean on = true;
        long generation = 5L;
        /** Service Mode's saved section: null when there is none. */
        JSONObject section;
        boolean unreadable;
        Boolean telegram = Boolean.TRUE;
        /** Telegram's mode: parked-only (stops the bot at car on); null when unreadable. */
        Boolean parkedOnly = Boolean.TRUE;
        /** Strict reads of Service Mode's section (under the config file's lock). */
        int strictReads;
        /** A parked-shutdown marker: the start path skips the start and counts it as done. */
        boolean parkedMarker;
        /** The bot as the reconciler's last applied request left it. */
        boolean botRunning;
        int transitionReads;
        /** Runs after each transition read, as another transition landing right then. */
        Runnable afterRead;
        final List<String> requests = new ArrayList<>();
        private long appliedGeneration = -1L;
        private boolean appliedState;

        @Override public ServiceVisitTelegramKeeper.Transition latest() {
            transitionReads++;
            ServiceVisitTelegramKeeper.Transition read = new ServiceVisitTelegramKeeper.Transition(on, generation);
            if (afterRead != null) afterRead.run();
            return read;
        }

        @Override public JSONObject savedVisit() throws Exception {
            strictReads++;
            if (unreadable) throw new IllegalStateException("config lock unavailable");
            return section;
        }

        /** The config as cached: here the same section, read without the lock. */
        @Override public boolean visitSaved() { return ServiceVisitTelegramKeeper.holdsBot(section); }

        @Override public Boolean parkedOnly() { return parkedOnly; }

        @Override public Boolean telegramEnabled() { return telegram; }

        @Override public void request(long gen, boolean running, boolean force) {
            requests.add(gen + ":" + (running ? "run" : "stop") + (force ? "!" : ""));
            if (!force && gen == appliedGeneration && running == appliedState) return;
            appliedGeneration = gen;
            appliedState = running;
            botRunning = running && !parkedMarker;
        }

        @Override public void log(String message) { }

        void visit(boolean ending) throws Exception {
            section = new JSONObject().put("enabled", true).put("hidden", true).put("ending", ending)
                    .put("endsAtEpochMs", System.currentTimeMillis() + 86_400_000L);
        }
    }

    private final Car car = new Car();
    private final ServiceVisitTelegramKeeper keeper = new ServiceVisitTelegramKeeper(car);

    @Test
    public void botStartedForHiddenVisitWhenStopped() throws Exception {
        // Parked-only mode stopped the bot at ACC on; then a hidden visit started with the car still on.
        car.visit(false);
        keeper.tick();
        assertEquals(Collections.singletonList("5:run!"), car.requests);
        assertTrue(car.botRunning);

        // AccSentryDaemon starts with the car on mid-visit: the transition's stop asks for the start instead.
        car.generation = 6L;
        car.botRunning = false;
        assertTrue(keeper.keepInsteadOfStop(6L));
        assertEquals(Arrays.asList("5:run!", "6:run!"), car.requests);
        assertTrue(car.botRunning);
    }

    @Test
    public void parkedOnlyComesBackOnceTheVisitIsOver() throws Exception {
        car.visit(false);
        keeper.tick();
        keeper.tick();
        car.section = null;
        keeper.tick();
        keeper.tick();
        // The start is asked for while the visit lasts, the car-on stop once, then nothing more.
        assertEquals(Arrays.asList("5:run!", "5:run!", "5:stop"), car.requests);
        assertFalse(car.botRunning);
    }

    @Test
    public void botKeptWhileTheVisitEnds() throws Exception {
        car.visit(false);
        keeper.tick();
        // End was asked for and the restore keeps failing: the visit is ending, still saved, still hidden on the car.
        car.visit(true);
        keeper.tick();
        keeper.tick();
        assertTrue("the bot stays up while a failed restore retries", car.botRunning);
        // A visit not yet marked ending past its end date still holds it too.
        car.section.put("ending", false).put("endsAtEpochMs", 1L);
        keeper.tick();
        assertTrue(car.botRunning);
        assertEquals(Arrays.asList("5:run!", "5:run!", "5:run!", "5:run!"), car.requests);

        // Service Mode clears its section once everything is back: parked-only again.
        car.section = new JSONObject().put("enabled", false);
        keeper.tick();
        assertEquals("5:stop", car.requests.get(car.requests.size() - 1));
        assertFalse(car.botRunning);
        assertFalse("a cleared visit no longer keeps the car-on stop from running", keeper.keepInsteadOfStop(7L));
    }

    @Test
    public void aPartialVisitDoesNotHoldTheBot() throws Exception {
        car.section = new JSONObject().put("enabled", true).put("hidden", false)
                .put("endsAtEpochMs", System.currentTimeMillis() + 86_400_000L);
        assertFalse(keeper.keepInsteadOfStop(5L));
        keeper.tick();
        assertTrue(car.requests.isEmpty());
    }

    @Test
    public void unreadableVisitKeepsTheLastAnswer() throws Exception {
        car.visit(false);
        keeper.tick();
        car.unreadable = true;
        keeper.tick();
        assertTrue("a failed read is not the end of the visit", keeper.keepInsteadOfStop(6L));
        assertEquals(Arrays.asList("5:run!", "5:run!", "6:run!"), car.requests);
        assertTrue(car.botRunning);

        car.unreadable = false;
        car.section = null;
        car.generation = 6L;
        keeper.tick();
        assertEquals("6:stop", car.requests.get(car.requests.size() - 1));

        // Never known as hidden: a failed read asks for nothing.
        Car fresh = new Car();
        fresh.unreadable = true;
        ServiceVisitTelegramKeeper other = new ServiceVisitTelegramKeeper(fresh);
        assertFalse(other.keepInsteadOfStop(5L));
        other.tick();
        assertTrue(fresh.requests.isEmpty());
    }

    @Test
    public void skippedStartIsTriedAgain() throws Exception {
        // A parked-shutdown marker left from before: the start path skips the start and counts it as done.
        car.visit(false);
        car.parkedMarker = true;
        keeper.tick();
        assertFalse(car.botRunning);
        // The marker goes: the next status check's start is forced, so the reconciler runs it rather than dropping it.
        car.parkedMarker = false;
        keeper.tick();
        assertTrue("the bot comes up at the next status check", car.botRunning);
    }

    @Test
    public void oneTransitionSnapshotPerTick() throws Exception {
        car.visit(false);
        // A park lands right after the read: the tick acts on what it read, car on at generation 5, as one snapshot.
        car.afterRead = () -> {
            car.on = false;
            car.generation = 6L;
        };
        keeper.tick();
        assertEquals(1, car.transitionReads);
        assertEquals(Collections.singletonList("5:run!"), car.requests);

        // Parked as read: nothing.
        car.afterRead = null;
        keeper.tick();
        assertEquals(2, car.transitionReads);
        assertEquals(1, car.requests.size());
    }

    @Test
    public void noStrictReadOutsideAVisit() throws Exception {
        // The car on, no hidden visit: the status checks read the cached config only, never the locked strict read.
        for (int i = 0; i < 3; i++) keeper.tick();
        car.section = new JSONObject().put("enabled", true).put("hidden", false)
                .put("endsAtEpochMs", System.currentTimeMillis() + 86_400_000L);
        for (int i = 0; i < 3; i++) keeper.tick();
        assertEquals(0, car.strictReads);
        assertTrue(car.requests.isEmpty());

        // A mode that doesn't stop the bot at car on has nothing to keep: no read of the visit at all.
        car.visit(false);
        car.parkedOnly = Boolean.FALSE;
        keeper.tick();
        car.parkedOnly = null;
        keeper.tick();
        assertEquals(0, car.strictReads);
        assertTrue(car.requests.isEmpty());

        // Parked-only with a hidden visit saved: the strict read decides, as before.
        car.parkedOnly = Boolean.TRUE;
        keeper.tick();
        assertEquals(1, car.strictReads);
        assertEquals(Collections.singletonList("5:run!"), car.requests);
    }

    @Test
    public void aModeThatKeepsTheBotIsLeftAlone() throws Exception {
        car.visit(false);
        keeper.tick();
        assertTrue(car.botRunning);
        // The owner turns the Telegram daemon on for good mid-visit: that mode runs the bot at car on itself, so the
        // keeper lets go without asking for the car-on stop.
        car.parkedOnly = Boolean.FALSE;
        keeper.tick();
        keeper.tick();
        assertEquals(Collections.singletonList("5:run!"), car.requests);
        assertTrue(car.botRunning);
        // Parked-only again, the visit still on: kept again.
        car.parkedOnly = Boolean.TRUE;
        keeper.tick();
        assertEquals(Arrays.asList("5:run!", "5:run!"), car.requests);
    }

    @Test
    public void withoutAVisitTheStopRunsAndNothingIsAsked() {
        assertFalse(keeper.keepInsteadOfStop(5L));
        keeper.tick();
        keeper.tick();
        assertTrue(car.requests.isEmpty());
    }

    @Test
    public void onlyWhenTheOwnersTelegramIsSetUpToRun() throws Exception {
        car.visit(false);
        car.telegram = Boolean.FALSE;
        assertFalse("not set up: the stop runs as before", keeper.keepInsteadOfStop(5L));
        keeper.tick();
        car.telegram = null;
        assertFalse("unreadable: nothing is started", keeper.keepInsteadOfStop(5L));
        keeper.tick();
        assertTrue(car.requests.isEmpty());
    }

    @Test
    public void parkedTheParksOwnStartOwnsTheBot() throws Exception {
        car.visit(false);
        car.on = false;
        assertFalse(keeper.keepInsteadOfStop(5L));
        keeper.tick();
        assertTrue(car.requests.isEmpty());

        // Kept while on, then parked with the visit over: the next car-on stop decides, not the status check.
        car.on = true;
        keeper.tick();
        car.on = false;
        car.section = null;
        keeper.tick();
        assertEquals(Collections.singletonList("5:run!"), car.requests);
    }

    @Test
    public void accSentryDaemonWiresTheKeeperIntoItsStopAndStatusCheck() throws Exception {
        String acc = read("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        String stop = body(acc, "private static boolean stopTelegramDaemonIfAutoStarted(");
        int parkedOnly = stop.indexOf("isTelegramParkedOnlyMode()");
        int keep = stop.indexOf("if (serviceVisitTelegram.keepInsteadOfStop(transitionGeneration)) {");
        int stopping = stop.indexOf("Stopping Telegram daemon (vehicle on)");
        assertTrue(parkedOnly > 0 && keep > parkedOnly && stopping > keep);

        String status = body(acc, "private static void startStatusMonitoring()");
        assertTrue(status.contains("serviceVisitTelegram.tick();"));

        int hostFrom = acc.indexOf("new ServiceVisitTelegramKeeper(new ServiceVisitTelegramKeeper.Host() {");
        String host = acc.substring(hostFrom, acc.indexOf("\n            });\n", hostFrom));
        // One read of the latest transition gives both the car's state and its generation.
        String latest = body(host, "public ServiceVisitTelegramKeeper.Transition latest()");
        assertEquals(1, latest.split("latestSentryTransition", -1).length - 1);
        assertTrue(latest.contains("new ServiceVisitTelegramKeeper.Transition(!latest.sentryMode, latest.generation)"));
        // The saved section itself, strictly read (a failure throws, so the keeper keeps its last answer).
        String saved = body(host, "public org.json.JSONObject savedVisit()");
        assertTrue(saved.contains("UnifiedConfigManager.readDurableConfigStrict()"));
        assertTrue(saved.contains(".optJSONObject(\"serviceMode\")"));
        assertFalse(host.contains("isHiddenInConfig()"));
        // Set up to run is the start path's own test; its checks (user stop, parked marker) stay in force.
        assertTrue(host.contains("return isTelegramAutoStartEnabled();"));
        // Asked at every status check, so from the config as cached: the mode, then whether a hidden visit is saved.
        String mode = body(host, "public Boolean parkedOnly()");
        assertTrue(mode.contains("UnifiedTelegramConfig.isAutoStartAccOff()"));
        assertTrue(mode.contains("UnifiedTelegramConfig.isDaemonEnabled()"));
        String saved2 = body(host, "public boolean visitSaved()");
        assertTrue(saved2.contains("UnifiedConfigManager.loadConfig()"));
        assertTrue(saved2.contains("ServiceVisitTelegramKeeper.holdsBot("));
        for (String cheap : new String[] {mode, saved2}) {
            assertFalse(cheap.contains("forceReload"));
            assertFalse(cheap.contains("readDurableConfigStrict"));
        }
        String request = body(host, "public void request(long generation, boolean running, boolean force)");
        assertTrue(request.contains("telegramReconciler.requestReapply(generation, running);"));
        assertTrue(request.contains("telegramReconciler.request(generation, running);"));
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
