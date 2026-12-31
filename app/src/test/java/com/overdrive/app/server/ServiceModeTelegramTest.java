package com.overdrive.app.server;

import static com.overdrive.app.server.ServiceVisitTestSupport.body;
import static com.overdrive.app.server.ServiceVisitTestSupport.read;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.telegram.TelegramCommands;
import com.overdrive.app.telegram.TelegramMessages;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Telegram /service, as the bot's FEATURE_COMMAND relay reaches it (TelegramCommands.run on the camera daemon's IPC
 * thread): replies come back at once, ending runs on its own thread, the days are 1 to 30 (7 when left out), and
 * package names never break the chat's Markdown.
 */
public class ServiceModeTelegramTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 16);

    private final FakeVisits visits = new FakeVisits();

    @Before
    public void setUp() throws Exception {
        ServiceVisitTestSupport.pinEnglish();
        ServiceModeTelegram.resetForTest();
        ServiceModeTelegram.visitsForTest(visits);
        ServiceModeTelegram.register();
    }

    @After
    public void tearDown() throws Exception {
        TelegramCommands.unregister("service");
        visits.release.countDown();
        ServiceModeTelegram.resetForTest();
        LocaleManager.invalidateCaches();
    }

    @Test
    public void offRepliesBeforeTheEndCompletes() throws Exception {
        visits.status.put("enabled", true).put("active", true).put("hidden", true).put("alertsKept", true);

        long begin = System.nanoTime();
        String reply = run("/service", "off");
        long tookMs = (System.nanoTime() - begin) / 1_000_000L;

        assertEquals(TelegramMessages.get("service_ending"), reply);
        assertTrue("the reply waited " + tookMs + " ms for the End", tookMs < 2_000L);
        assertTrue("the End started", visits.endStarted.await(5, TimeUnit.SECONDS));
        assertEquals(0, visits.endsDone.size());

        visits.release.countDown();
        assertTrue(visits.endFinished.await(5, TimeUnit.SECONDS));
        assertEquals(1, visits.endsDone.size());
        assertEquals(ServiceModeManager.END_TELEGRAM, visits.endsDone.get(0));
        assertFalse("never on the IPC thread", Thread.currentThread().getName().equals(visits.endThread));
        assertMarkdownSafe(reply);
    }

    @Test
    public void offWithNothingOnSaysSo() throws Exception {
        String reply = run("/service", "off");
        assertEquals(TelegramMessages.get("service_already_off"), reply);
        assertFalse(visits.endStarted.await(200, TimeUnit.MILLISECONDS));
    }

    @Test
    public void onRefusesDaysOutsideOneToThirty() throws Exception {
        visits.preset.put("hidden", true);
        String days = TelegramMessages.get("service_days_invalid", 1, 30);
        for (String bad : new String[] {"0", "31", "-1", "7.5", "seven", "1e1", "+3", "99999999999"}) {
            assertEquals(bad, days, run("/service", "on", bad));
        }
        assertEquals("one number at most", days, run("/service", "on", "3", "4"));
        assertTrue(visits.starts.isEmpty());
    }

    @Test
    public void onStartsThePresetForSevenDaysByDefault() throws Exception {
        visits.preset.put("hidden", true)
                .put("keep", new JSONObject().put("dashcam", false).put("cabin_audio", false).put("alerts", true))
                .put("hiddenPackages", new JSONArray().put("com.example.app"))
                .put("disabledFeatures", new JSONArray().put("keymap"));

        String reply = run("/service", "on");
        assertEquals(1, visits.starts.size());
        JSONObject start = visits.starts.get(0);
        assertEquals("2026-12-23", start.getString("endDate"));
        assertEquals("[\"com.example.app\"]", start.getJSONArray("packages").toString());
        assertEquals("[\"keymap\"]", start.getJSONArray("features").toString());
        assertTrue(start.getJSONObject("options").getBoolean("hidden"));
        assertFalse(start.getJSONObject("options").getJSONObject("keep").getBoolean("dashcam"));
        assertTrue(reply, reply.startsWith("✅"));
        assertMarkdownSafe(reply);

        run("/service", "on", "1");
        run("/service", "on", "30");
        assertEquals("2026-12-17", visits.starts.get(1).getString("endDate"));
        assertEquals("2027-01-15", visits.starts.get(2).getString("endDate"));
    }

    @Test
    public void onWithNothingSetUpSaysWhatToDo() throws Exception {
        assertEquals(TelegramMessages.get("service_nothing_set"), run("/service", "on"));
        assertTrue(visits.starts.isEmpty());
    }

    @Test
    public void onWhileOnSaysSo() throws Exception {
        visits.preset.put("hidden", true);
        visits.status.put("enabled", true).put("active", true);
        assertEquals(TelegramMessages.get("service_already_on"), run("/service", "on", "3"));
        visits.status.put("active", false).put("restoring", true);
        assertEquals(TelegramMessages.get("service_still_restoring"), run("/service", "on"));
        assertTrue(visits.starts.isEmpty());
    }

    @Test
    public void aSlowStartAnswersInTime() throws Exception {
        visits.preset.put("hidden", true);
        visits.slowStart = true;
        ServiceModeTelegram.startWaitMsForTest(100L);
        long begin = System.nanoTime();
        String reply = run("/service", "on");
        long tookMs = (System.nanoTime() - begin) / 1_000_000L;
        assertEquals(TelegramMessages.get("service_starting"), reply);
        assertTrue("waited " + tookMs + " ms", tookMs < 2_000L);
    }

    @Test
    public void aRefusedStartSaysWhy() throws Exception {
        visits.preset.put("hiddenPackages", new JSONArray().put("com.gone_app.x"));
        visits.startError = "Only verified third-party launchable apps can be selected: com.gone_app.x";
        String reply = run("/service", "on");
        assertTrue(reply, reply.contains("com.gone\\_app.x"));
        assertMarkdownSafe(reply);
    }

    @Test
    public void statusKeepsMarkdownIntactForPackageNames() throws Exception {
        visits.status.put("enabled", true).put("active", true).put("hidden", true).put("entryHidden", true)
                .put("endsAtEpochMs", 1_798_000_000_000L).put("timeZoneId", "UTC")
                .put("hiddenPackages", new JSONArray().put("com.my_car.app").put("org.dash*cam"))
                .put("disabledFeatures", new JSONArray().put("keymap").put("seat_positions"))
                .put("lastError", "com.my_car.app: still disabled after pm [1]");

        for (String[] args : new String[][] {{"/service"}, {"/service", "status"}, {"/SERVICE", "Status"}}) {
            String reply = run(args);
            assertTrue(reply, reply.contains("com.my\\_car.app"));
            assertTrue(reply, reply.contains("org.dash\\*cam"));
            assertTrue(reply, reply.contains("\\[1]"));
            assertMarkdownSafe(reply);
        }
        visits.status.put("enabled", false);
        String off = run("/service", "status");
        assertTrue(off, off.contains(TelegramMessages.get("service_state_off")));
        assertMarkdownSafe(off);
    }

    @Test
    public void statusWhileEndingSaysWhatIsBack() throws Exception {
        visits.status.put("enabled", true).put("active", false).put("restoring", true).put("hidden", true)
                .put("entryHidden", true);
        String stuck = run("/service", "status");
        assertTrue(stuck, stuck.startsWith(TelegramMessages.get("service_state_restoring")));
        assertTrue(stuck, stuck.contains(TelegramMessages.get("service_icon_not_back")));
        visits.status.put("entryHidden", false);
        String back = run("/service", "status");
        assertTrue(back, back.contains(TelegramMessages.get("service_icon_back")));
        assertFalse("never \"not hidden yet\" while it ends: " + back,
                back.contains(TelegramMessages.get("service_icon_pending")));
        assertMarkdownSafe(back);
    }

    @Test
    public void statusSaysWhereHomeIs() throws Exception {
        visits.status.put("enabled", true).put("active", true).put("hidden", true).put("entryHidden", true)
                .put("endsAtEpochMs", System.currentTimeMillis() + 86_400_000L);
        String[][] cases = {
                {"handed", "true", "service_home_byd"},
                {"handing", "false", "service_home_handing"},
                {"kept", "false", "service_home_kept"},
                {"none", "true", "service_home_byd"},
        };
        for (String[] c : cases) {
            visits.status.put("home", new JSONObject().put("state", c[0]).put("stockHome", Boolean.parseBoolean(c[1])));
            String reply = run("/service", "status");
            assertTrue(c[0] + ": " + reply, reply.contains(TelegramMessages.get(c[2])));
            assertMarkdownSafe(reply);
        }
        // Not known: no line rather than a guess.
        visits.status.put("home", JSONObject.NULL);
        String unknown = run("/service", "status");
        assertFalse(unknown, unknown.contains("service_home"));
        assertFalse(unknown, unknown.contains(TelegramMessages.get("service_home_byd")));

        // While the visit ends.
        visits.status.put("active", false).put("restoring", true);
        visits.status.put("home", new JSONObject().put("state", "restoring").put("stockHome", true));
        assertTrue(run("/service", "status").contains(TelegramMessages.get("service_home_restoring")));
        visits.status.put("home", new JSONObject().put("state", "deferred").put("stockHome", true));
        assertTrue(run("/service", "status").contains(TelegramMessages.get("service_home_deferred")));
        visits.status.put("home", new JSONObject().put("state", "none").put("stockHome", false));
        assertTrue(run("/service", "status").contains(TelegramMessages.get("service_home_launcher")));
    }

    @Test
    public void statusSaysWhetherTheClusterIsStock() throws Exception {
        visits.status.put("enabled", true).put("active", true).put("hidden", true).put("entryHidden", true)
                .put("endsAtEpochMs", System.currentTimeMillis() + 86_400_000L);
        visits.status.put("cluster", "stock");
        String stock = run("/service", "status");
        assertTrue(stock, stock.contains(TelegramMessages.get("service_cluster_stock")));
        assertMarkdownSafe(stock);
        visits.status.put("cluster", "overdrive");
        String overdrive = run("/service", "status");
        assertTrue(overdrive, overdrive.contains(TelegramMessages.get("service_cluster_overdrive")));
        assertMarkdownSafe(overdrive);
        // Not known: no line rather than a guess.
        visits.status.put("cluster", JSONObject.NULL);
        String unknown = run("/service", "status");
        assertFalse(unknown, unknown.contains(TelegramMessages.get("service_cluster_stock")));
        assertFalse(unknown, unknown.contains(TelegramMessages.get("service_cluster_overdrive")));
        // While the visit ends the cluster is OverDrive's to take back: no line.
        visits.status.put("active", false).put("restoring", true).put("cluster", "overdrive");
        assertFalse(run("/service", "status").contains(TelegramMessages.get("service_cluster_overdrive")));
        // A visit without Hide OverDrive has none either.
        visits.status.put("active", true).put("restoring", false).put("hidden", false).put("cluster", "stock");
        assertFalse(run("/service", "status").contains(TelegramMessages.get("service_cluster_stock")));
    }

    @Test
    public void unknownSubcommandShowsTheHelp() throws Exception {
        String help = run("/service", "bogus");
        assertEquals(TelegramMessages.get("service_help"), help);
        assertEquals(help, run("/service", "help"));
        assertTrue(help, help.contains("/service on [days]"));
        assertTrue(help, help.contains("/service off"));
        assertMarkdownSafe(help);
        String botHelp = TelegramMessages.get("help.text", "1.0");
        assertTrue("the bot's /help lists it", botHelp.contains("/service"));
    }

    @Test
    public void everyReplyIsWellUnderTheTelegramLimit() throws Exception {
        visits.status.put("enabled", true).put("active", true).put("hidden", true);
        JSONArray many = new JSONArray();
        for (int i = 0; i < 400; i++) many.put("com.example.app_" + i);
        visits.status.put("hiddenPackages", many);
        String reply = run("/service", "status");
        assertTrue(reply, reply.contains("com.example.app\\_0"));
        assertTrue("well under the limit, never cut mid-escape: " + reply.length(), reply.length() < 1_500);
        assertMarkdownSafe(reply);
    }

    @Test
    public void registeredBesideTheManager() throws Exception {
        String http = read("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        String start = body(http, "public void start() {", "    ");
        int gates = start.indexOf("ServiceModeManager.start();");
        int telegram = start.indexOf("ServiceModeTelegram.register();");
        assertTrue(gates > 0 && telegram > gates);
        assertTrue(telegram < start.indexOf("while (running"));
        // Keeping the bot up for the visit is AccSentryDaemon's: ServiceVisitTelegramKeeperTest.
    }

    // ---- helpers ----

    private static String run(String... args) {
        String reply = TelegramCommands.run(args[0].substring(1), args);
        assertNotNull("/service is registered", reply);
        return reply;
    }

    /** Every Markdown marker the bot's parse_mode=Markdown reads is paired once escapes are taken out. */
    private static void assertMarkdownSafe(String text) {
        String plain = text.replaceAll("\\\\[_*`\\[\\]]", "");
        // Code spans are literal: take them out whole, then nothing else may be left open.
        plain = plain.replaceAll("`[^`]*`", "");
        for (char marker : new char[] {'_', '*', '`'}) {
            int count = 0;
            for (char c : plain.toCharArray()) if (c == marker) count++;
            assertEquals("unpaired " + marker + " in: " + text, 0, count % 2);
        }
        assertFalse("an unescaped [ starts a link: " + text, plain.contains("["));
    }

    /** Service Mode as the command sees it: a status, a preset, and recorded starts and ends. */
    private static final class FakeVisits implements ServiceModeTelegram.Visits {
        final JSONObject status = new JSONObject();
        final JSONObject preset = new JSONObject();
        final List<JSONObject> starts = new CopyOnWriteArrayList<>();
        final List<String> endsDone = new CopyOnWriteArrayList<>();
        final CountDownLatch endStarted = new CountDownLatch(1);
        final CountDownLatch endFinished = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile String endThread;
        volatile boolean slowStart;
        volatile String startError;

        @Override public JSONObject status() throws Exception {
            return new JSONObject(status.toString());
        }

        @Override public JSONObject preset() throws Exception {
            return new JSONObject(preset.toString());
        }

        @Override public JSONObject start(String endDate, JSONArray packages, JSONArray features, JSONObject options)
                throws Exception {
            starts.add(new JSONObject().put("endDate", endDate)
                    .put("packages", packages == null ? new JSONArray() : packages)
                    .put("features", features == null ? new JSONArray() : features)
                    .put("options", options == null ? new JSONObject() : options));
            if (slowStart) release.await(10, TimeUnit.SECONDS);
            if (startError != null) return new JSONObject().put("success", false).put("error", startError);
            return new JSONObject().put("success", true).put("hidden", options != null && options.optBoolean("hidden"))
                    .put("endsAtEpochMs", 1_798_000_000_000L).put("timeZoneId", "UTC");
        }

        @Override public JSONObject end(String reason) throws Exception {
            endThread = Thread.currentThread().getName();
            endStarted.countDown();
            release.await(10, TimeUnit.SECONDS);
            endsDone.add(reason);
            endFinished.countDown();
            return new JSONObject().put("success", true);
        }

        @Override public LocalDate today() {
            return TODAY;
        }
    }
}
