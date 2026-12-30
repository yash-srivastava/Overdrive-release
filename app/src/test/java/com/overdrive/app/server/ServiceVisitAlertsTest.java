package com.overdrive.app.server;

import static com.overdrive.app.server.ServiceVisitTestSupport.body;
import static com.overdrive.app.server.ServiceVisitTestSupport.dateIn;
import static com.overdrive.app.server.ServiceVisitTestSupport.read;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.notifications.CategoryRegistry;
import com.overdrive.app.notifications.NotificationEvent;
import com.overdrive.app.server.ServiceVisitTestSupport.HeadUnit;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The visit's phone alerts: the car switched on once per ACC-on edge and driven once per ACC cycle, only during a
 * hidden visit that keeps its alerts; a failed restore always; every alert queued, never delivered on the caller.
 */
public class ServiceVisitAlertsTest {
    private static final String WHERE = "https://maps.google.com/?q=52.370216,4.895168";

    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final ServiceVisitAlerts.Sink recorder = new ServiceVisitAlerts.Sink() {
        @Override public void started(long endsAtEpochMs) { seen.add("started"); }
        @Override public void ended(String reason) { seen.add("ended:" + reason); }
        @Override public void expired() { seen.add("expired"); }
        @Override public void restoreFailed(String error) { seen.add("restoreFailed"); }
        @Override public void carOn(String locationUrl) { seen.add("carOn:" + locationUrl); }
        @Override public void driving(int speedKmh, String locationUrl) {
            seen.add("driving:" + speedKmh + ":" + locationUrl);
        }
    };

    @Before
    public void setUp() throws Exception {
        ServiceVisitTestSupport.pinEnglish();
        ServiceVisitTestSupport.resetShared();
        ServiceVisitAlerts.resetForTest();
        ServiceVisitAlerts.locationForTest(() -> WHERE);
    }

    @After
    public void tearDown() throws Exception {
        ServiceModeManager.platformForTest(null);
        ServiceVisitAlerts.resetForTest();
        ServiceVisitTestSupport.resetShared();
        LocaleManager.invalidateCaches();
    }

    @Test
    public void carOnFiresOncePerAccEdge() throws Exception {
        ServiceVisitAlerts.installForTest(recorder);
        ServiceVisit.apply(true, new JSONObject());

        ServiceVisitAlerts.accChanged(true);
        ServiceVisitAlerts.accChanged(true);
        assertEquals(Collections.singletonList("carOn:" + WHERE), alerts());

        ServiceVisitAlerts.accChanged(false);
        ServiceVisitAlerts.accChanged(false);
        assertEquals(1, alerts().size());
        ServiceVisitAlerts.accChanged(true);
        assertEquals(Arrays.asList("carOn:" + WHERE, "carOn:" + WHERE), alerts());
    }

    @Test
    public void drivingFiresOncePerCycle() throws Exception {
        ServiceVisitAlerts.installForTest(recorder);
        ServiceVisit.apply(true, new JSONObject());
        ServiceVisitAlerts.accChanged(true);
        alerts();
        seen.clear();

        ServiceVisitAlerts.speed(-1);
        ServiceVisitAlerts.speed(0);
        ServiceVisitAlerts.speed(ServiceVisitAlerts.DRIVING_KMH);
        assertTrue("5 km/h is not driving yet: " + alerts(), alerts().isEmpty());

        ServiceVisitAlerts.speed(6);
        ServiceVisitAlerts.speed(48);
        ServiceVisitAlerts.speed(0);
        ServiceVisitAlerts.speed(30);
        assertEquals(Collections.singletonList("driving:6:" + WHERE), alerts());

        // A new ACC cycle may tell it again, once.
        ServiceVisitAlerts.accChanged(false);
        ServiceVisitAlerts.speed(20);
        assertEquals("not while the car is off", 1, alerts().size());
        ServiceVisitAlerts.accChanged(true);
        ServiceVisitAlerts.speed(12);
        ServiceVisitAlerts.speed(70);
        assertEquals(Arrays.asList("driving:6:" + WHERE, "carOn:" + WHERE, "driving:12:" + WHERE), alerts());
    }

    @Test
    public void nothingFiresWhenAlertsAreNotKept() throws Exception {
        ServiceVisitAlerts.installForTest(recorder);
        ServiceVisit.apply(true, new JSONObject().put("alerts", false));

        ServiceVisitAlerts.accChanged(true);
        ServiceVisitAlerts.speed(50);
        ServiceVisitAlerts.accChanged(false);
        ServiceVisitAlerts.accChanged(true);
        ServiceVisitAlerts.speed(50);
        assertTrue(alerts().toString(), alerts().isEmpty());
    }

    @Test
    public void nothingFiresWhenNotHidden() throws Exception {
        ServiceVisitAlerts.installForTest(recorder);

        ServiceVisitAlerts.accChanged(true);
        ServiceVisitAlerts.speed(50);
        assertTrue(alerts().toString(), alerts().isEmpty());

        // After a visit too.
        ServiceVisit.apply(true, new JSONObject());
        ServiceVisit.apply(false, null);
        ServiceVisitAlerts.accChanged(false);
        ServiceVisitAlerts.accChanged(true);
        ServiceVisitAlerts.speed(50);
        assertTrue(alerts().toString(), alerts().isEmpty());
    }

    @Test
    public void onlyTheInstalledDaemonTellsAndAnEarlierEdgeIsToldOnce() throws Exception {
        // Any other process (AccMonitor runs in more than one) never installs: its edges send nothing.
        ServiceVisitAlerts.sinkForTest(recorder);
        ServiceVisit.apply(true, new JSONObject());
        ServiceVisitAlerts.accChanged(true);
        ServiceVisitAlerts.speed(50);
        assertTrue(alerts().toString(), alerts().isEmpty());

        // The camera daemon installs after the visit's gates: the car came on before that, so it is told now.
        ServiceVisitAlerts.installForTest(recorder);
        assertEquals(Collections.singletonList("carOn:" + WHERE), alerts());
        ServiceVisitAlerts.installForTest(recorder);
        assertEquals("told once", 1, alerts().size());

        // Off again before the install: nothing is owed.
        ServiceVisitAlerts.resetForTest();
        ServiceVisitAlerts.locationForTest(() -> null);
        seen.clear();
        ServiceVisitAlerts.accChanged(true);
        ServiceVisitAlerts.accChanged(false);
        ServiceVisitAlerts.installForTest(recorder);
        assertTrue(alerts().toString(), alerts().isEmpty());
    }

    @Test
    public void carAlertsGoWithoutALocationWhenNoneIsKnown() throws Exception {
        ServiceVisitAlerts.installForTest(recorder);
        ServiceVisitAlerts.locationForTest(() -> {
            throw new IllegalStateException("no GPS yet");
        });
        ServiceVisit.apply(true, new JSONObject());
        ServiceVisitAlerts.accChanged(true);
        ServiceVisitAlerts.speed(9);
        assertEquals(Arrays.asList("carOn:null", "driving:9:null"), alerts());
    }

    @Test
    public void edgesNeverWaitForDelivery() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        List<String> threads = new CopyOnWriteArrayList<>();
        ServiceVisitAlerts.installForTest(new ServiceVisitAlerts.Sink() {
            @Override public void started(long endsAtEpochMs) { }
            @Override public void ended(String reason) { }
            @Override public void expired() { }
            @Override public void restoreFailed(String error) { }
            @Override public void carOn(String locationUrl) {
                threads.add(Thread.currentThread().getName());
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                }
            }
            @Override public void driving(int speedKmh, String locationUrl) {
                threads.add(Thread.currentThread().getName());
            }
        });
        ServiceVisit.apply(true, new JSONObject());
        long begin = System.nanoTime();
        ServiceVisitAlerts.accChanged(true);
        ServiceVisitAlerts.speed(30);
        long tookMs = (System.nanoTime() - begin) / 1_000_000L;
        assertTrue("the edge waited " + tookMs + " ms", tookMs < 2_000L);
        release.countDown();
        ServiceVisitAlerts.drainForTest();
        assertEquals(Arrays.asList("ServiceVisitAlerts", "ServiceVisitAlerts"), threads);
    }

    @Test
    public void restoreFailedIgnoresKeepAlerts() throws Exception {
        HeadUnit car = new HeadUnit();
        ServiceModeManager.platformForTest(car);
        ServiceVisitAlerts.sinkForTest(recorder);

        JSONObject started = ServiceModeManager.startServiceMode(dateIn(car.now, 1), new JSONArray(),
                new JSONArray(), new JSONObject().put("hidden", true)
                        .put("keep", new JSONObject().put("alerts", false)));
        assertTrue(started.toString(), started.optBoolean("success"));
        assertTrue("alerts off: no start alert", alerts().isEmpty());

        car.showFailures = 1;
        JSONObject end = ServiceModeManager.endServiceMode(ServiceModeManager.END_PHONE);
        assertFalse(end.toString(), end.optBoolean("success"));
        assertEquals("a failed restore is told even with alerts off",
                Collections.singletonList("restoreFailed"), alerts());

        ServiceModeManager.tickForTest();
        assertFalse(car.saved().getBoolean("enabled"));
        assertEquals("alerts off: no end alert", Collections.singletonList("restoreFailed"), alerts());
    }

    @Test
    public void restoreFailedIsNotSentForAVisitWithoutHideOverDrive() throws Exception {
        HeadUnit car = new HeadUnit();
        car.apps.put("com.example.app", 0);
        ServiceModeManager.platformForTest(car);
        ServiceVisitAlerts.sinkForTest(recorder);

        JSONObject started = ServiceModeManager.startServiceMode(dateIn(car.now, 1),
                new JSONArray().put("com.example.app"), new JSONArray(), null);
        assertTrue(started.toString(), started.optBoolean("success"));
        car.failingCommand = "pm default-state";
        JSONObject end = ServiceModeManager.endServiceMode(ServiceModeManager.END_PHONE);
        assertFalse(end.toString(), end.optBoolean("success"));
        assertTrue("a visit without Hide OverDrive sends no alerts: " + alerts(), alerts().isEmpty());
    }

    @Test
    public void busSinkPublishesTheVisitCategory() throws Exception {
        List<NotificationEvent> events = new ArrayList<>();
        ServiceVisitAlerts.Sink bus = new ServiceVisitAlerts.BusSink(events::add);
        long endsAt = System.currentTimeMillis() + 3_600_000L;
        bus.started(endsAt);
        bus.ended(ServiceModeManager.END_TELEGRAM);
        bus.expired();
        bus.restoreFailed("com.example.app_x: still disabled after pm");
        bus.carOn(WHERE);
        bus.driving(23, null);

        List<String> kinds = new ArrayList<>();
        for (NotificationEvent event : events) {
            assertEquals(ServiceVisit.ALERT_CATEGORY, event.category);
            assertEquals("/service-mode", event.clickUrl);
            assertFalse(event.title, event.title.isEmpty() || event.title.startsWith("notifications."));
            assertFalse(event.body, event.body.isEmpty() || event.body.contains("notifications.")
                    || event.body.contains("null") || event.body.contains("{0}"));
            kinds.add(event.data.optString("event"));
            // Telegram forwards warn and critical events only.
            assertTrue(event.severity != NotificationEvent.Severity.INFO);
        }
        assertEquals(Arrays.asList("started", "ended", "expired", "restore_failed", "car_on", "driving"), kinds);
        assertEquals(NotificationEvent.Severity.CRITICAL, events.get(3).severity);
        assertEquals(NotificationEvent.Severity.WARN, events.get(4).severity);
        assertEquals(ServiceModeManager.END_TELEGRAM, events.get(1).data.optString("reason"));
        assertTrue(events.get(1).body, events.get(1).body.contains("Telegram"));
        assertTrue(events.get(3).body, events.get(3).body.contains("com.example.app_x"));
        assertTrue(events.get(4).body, events.get(4).body.contains(WHERE));
        assertEquals(WHERE, events.get(4).data.optString("locationUrl"));
        assertFalse(events.get(5).data.has("locationUrl"));
        assertEquals(23, events.get(5).data.optInt("speedKmh"));
    }

    @Test
    public void theCategoryIsRegistered() throws Exception {
        assertEquals(ServiceVisit.ALERT_CATEGORY, CategoryRegistry.SERVICE_VISIT);
        CategoryRegistry registry = CategoryRegistry.parse(read("app/src/main/assets/notifications-categories.json"));
        CategoryRegistry.Entry entry = registry.get(CategoryRegistry.SERVICE_VISIT);
        assertNotNull(entry);
        assertTrue(entry.defaultEnabled);
        assertEquals("auto", entry.severity);
        assertEquals("/service-mode", entry.defaultClickUrl);
        assertEquals("Security", entry.group);
        // Its label and note follow the web UI language like the other categories.
        JSONObject notif = new JSONObject(read("app/src/main/assets/web/i18n/en.json")).getJSONObject("notif");
        assertEquals(entry.label, notif.getJSONObject("category_labels").getString("service_visit"));
        assertEquals(entry.note, notif.getJSONObject("category_notes").getString("service_visit"));
    }

    @Test
    public void serviceVisitCategoryBypassesQuietHours() throws Exception {
        // The car switched on or driven overnight at the dealer is when it matters most.
        CategoryRegistry registry = CategoryRegistry.parse(read("app/src/main/assets/notifications-categories.json"));
        assertTrue(registry.get(CategoryRegistry.SERVICE_VISIT).bypassQuietHours);
        // Web Push skips quiet hours for a category that says so, whatever the event's severity.
        String push = read("app/src/main/java/com/overdrive/app/notifications/sinks/PushSink.java");
        assertTrue(push.contains("categoryBypassesQuiet = meta.bypassQuietHours;"));
        assertTrue(push.contains("&& !categoryBypassesQuiet) {"));
    }

    @Test
    public void theCarsEdgesAreHooked() throws Exception {
        String acc = read("app/src/main/java/com/overdrive/app/monitor/AccMonitor.java");
        String edge = body(acc, "private static void notifyAccEdge(boolean isAccOn) {", "    ");
        int dedupe = edge.indexOf("if (previousEdgeState == (isAccOn ? 1 : 0)) return;");
        int hook = edge.indexOf("com.overdrive.app.server.ServiceVisitAlerts.accChanged(isAccOn);");
        assertTrue(dedupe > 0 && hook > dedupe);
        assertTrue("before the ACC-off branch returns", hook < edge.indexOf("if (!isAccOn) {"));

        String telemetry = read("app/src/main/java/com/overdrive/app/telemetry/TelemetryDataCollector.java");
        int published = telemetry.indexOf("latestSnapshot = nextSnapshot;");
        int speed = telemetry.indexOf(
                "com.overdrive.app.server.ServiceVisitAlerts.speed(nextSnapshot.speedValid ? nextSnapshot.speedKmh : -1);");
        assertTrue(published > 0 && speed > published);

        String http = read("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        String start = body(http, "public void start() {", "    ");
        int gates = start.indexOf("ServiceModeManager.start();");
        int install = start.indexOf("ServiceVisitAlerts.install();");
        assertTrue(gates > 0 && install > gates);
        assertTrue("before the first request", install < start.indexOf("while (running"));
    }

    /** What the alert thread delivered so far. */
    private List<String> alerts() {
        ServiceVisitAlerts.drainForTest();
        return new ArrayList<>(seen);
    }
}
