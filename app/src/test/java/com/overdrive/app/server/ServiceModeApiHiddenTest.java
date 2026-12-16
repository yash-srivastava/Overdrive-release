package com.overdrive.app.server;

import static com.overdrive.app.server.ServiceVisitTestSupport.call;
import static com.overdrive.app.server.ServiceVisitTestSupport.dateIn;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.server.ServiceVisitTestSupport.HeadUnit;
import com.overdrive.app.server.ServiceVisitTestSupport.Reply;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The phone's Service Mode API for a hidden visit: start takes Hide OverDrive and what it keeps (booleans only, no
 * unknown keys), the preset can be read and saved, End says how it was ended, and status tells where HOME is.
 */
public class ServiceModeApiHiddenTest {
    private static final String APP = "com.example.app";

    private HeadUnit car;
    private final List<String> alerts = new CopyOnWriteArrayList<>();

    @Before
    public void setUp() throws Exception {
        ServiceVisitTestSupport.pinEnglish();
        ServiceVisitTestSupport.resetShared();
        car = new HeadUnit();
        car.apps.put(APP, 0);
        ServiceModeManager.platformForTest(car);
        ServiceVisitAlerts.resetForTest();
        ServiceVisitAlerts.sinkForTest(new ServiceVisitAlerts.Sink() {
            @Override public void started(long endsAtEpochMs) { alerts.add("started"); }
            @Override public void ended(String reason) { alerts.add("ended:" + reason); }
            @Override public void expired() { alerts.add("expired"); }
            @Override public void restoreFailed(String error) { alerts.add("restoreFailed"); }
        });
        car.launcherHome = new JSONObject().put("state", "handed").put("stockHome", true);
    }

    @After
    public void tearDown() throws Exception {
        ServiceModeManager.platformForTest(null);
        ServiceVisitAlerts.resetForTest();
        ServiceVisitTestSupport.resetShared();
        LocaleManager.invalidateCaches();
    }

    // ---- start ----

    @Test
    public void startTakesHideOverDriveAndWhatItKeeps() throws Exception {
        Reply reply = start(new JSONObject().put("hidden", true)
                .put("keep", new JSONObject().put("alerts", false).put("cabin_audio", true)));
        assertEquals(reply.toString(), 200, reply.status);

        JSONObject status = call("GET", "/api/service-mode/status", null).json;
        assertTrue(status.toString(), status.getBoolean("hidden"));
        JSONObject keep = status.getJSONObject("keep");
        assertTrue(keep.getBoolean("dashcam"));
        assertTrue(keep.getBoolean("cabin_audio"));
        assertFalse(keep.getBoolean("alerts"));
        assertTrue(car.calls.contains("entry:hide"));
    }

    @Test
    public void startRefusesAnythingButBooleans() throws Exception {
        // Each request would start a visit (it hides an app) if the bad option were ignored.
        Object[] notBooleans = {"true", 1, JSONObject.NULL, new JSONArray(), new JSONObject()};
        for (Object value : notBooleans) {
            assertRefused(start(withApp().put("hidden", value)), "hidden=" + value);
            assertRefused(start(withApp().put("hidden", true)
                    .put("keep", new JSONObject().put("alerts", value))), "keep.alerts=" + value);
        }
        assertRefused(start(withApp().put("hidden", true).put("keep", true)), "keep=true");
        assertRefused(start(withApp().put("hidden", true).put("keep", new JSONArray())), "keep=[]");
        assertRefused(start(withApp().put("hidden", true).put("keep", "dashcam")), "keep=string");
        assertNothingChanged();
    }

    @Test
    public void startRefusesUnknownKeys() throws Exception {
        assertRefused(start(withApp().put("force", true)), "top-level key");
        assertRefused(start(withApp().put("hidden", true)
                .put("keep", new JSONObject().put("dashcam", true).put("microphone", true))), "keep key");
        assertRefused(start(new JSONObject().put("hiddenPackages", APP)
                .put("disabledFeatures", new JSONArray().put("keymap"))), "packages not a list");
        assertRefused(start(new JSONObject().put("hiddenPackages", new JSONArray().put(APP))
                .put("disabledFeatures", "keymap")), "features not a list");
        assertNothingChanged();
    }

    @Test
    public void malformedRequestsAreRefused() throws Exception {
        for (String body : new String[] {"not json", "[1,2]", "{\"endDate\":", "42"}) {
            Reply reply = call("POST", "/api/service-mode/start", body);
            assertEquals(body + " -> " + reply, 400, reply.status);
            assertFalse(reply.json.optBoolean("success", true));
            assertEquals(Messages.get("service_mode.invalid_request"), reply.json.getString("error"));
        }
        assertNothingChanged();
    }

    @Test
    public void startWithoutTheOptionIsTheVisitOfToday() throws Exception {
        JSONObject request = new JSONObject()
                .put("endDate", dateIn(car.now, 1))
                .put("hiddenPackages", new JSONArray().put(APP))
                .put("disabledFeatures", new JSONArray());
        Reply reply = call("POST", "/api/service-mode/start", request.toString());
        assertEquals(reply.toString(), 200, reply.status);
        assertFalse(car.saved().optBoolean("hidden", false));
        assertFalse(car.calls.contains("entry:hide"));
        assertFalse(car.calls.contains("putGlobal"));

        // hidden:false is that same visit.
        call("POST", "/api/service-mode/end", "");
        reply = start(new JSONObject().put("hidden", false).put("hiddenPackages", new JSONArray().put(APP)));
        assertEquals(reply.toString(), 200, reply.status);
        assertFalse(car.saved().optBoolean("hidden", false));
        assertFalse(car.calls.contains("entry:hide"));
    }

    // ---- preset ----

    @Test
    public void presetCanBeReadAndSaved() throws Exception {
        Reply got = call("GET", "/api/service-mode/preset", null);
        assertEquals(got.toString(), 200, got.status);
        JSONObject preset = got.json.getJSONObject("preset");
        assertFalse(preset.getBoolean("hidden"));
        assertEquals(7, preset.getInt("days"));
        assertEquals("[87,87,87,88,88,88]", preset.getJSONArray("exitKeys").toString());
        assertTrue(preset.getJSONObject("keep").getBoolean("dashcam"));

        Reply saved = call("POST", "/api/service-mode/preset", new JSONObject()
                .put("hidden", true)
                .put("keep", new JSONObject().put("alerts", false))
                .put("exitKeys", new JSONArray().put(88).put(87).put(88)).toString());
        assertEquals(saved.toString(), 200, saved.status);
        assertTrue(saved.json.getJSONObject("preset").getBoolean("hidden"));

        preset = call("GET", "/api/service-mode/preset", null).json.getJSONObject("preset");
        assertTrue(preset.getBoolean("hidden"));
        assertFalse(preset.getJSONObject("keep").getBoolean("alerts"));
        assertEquals("[88,87,88]", preset.getJSONArray("exitKeys").toString());
    }

    @Test
    public void presetIsValidatedLikeAStart() throws Exception {
        String[] bad = {
                "{\"hidden\":\"yes\"}",
                "{\"keep\":{\"alerts\":1}}",
                "{\"keep\":{\"radio\":true}}",
                "{\"days\":0}",
                "{\"days\":367}",
                "{\"exitKeys\":[]}",
                "{\"exitKeys\":[87,\"88\"]}",
                "{\"hiddenPackages\":[\"com.overdrive.app\"]}",
                "{\"disabledFeatures\":[\"radio\"]}",
                "{\"anything\":true}",
                "[]",
                "nope"
        };
        for (String body : bad) {
            Reply reply = call("POST", "/api/service-mode/preset", body);
            assertEquals(body + " -> " + reply, 400, reply.status);
            assertFalse(body, reply.json.optBoolean("success", true));
        }
        assertFalse(car.calls.toString(), car.calls.contains("write:serviceModePreset"));
    }

    @Test
    public void presetRejectsShortCombo() throws Exception {
        // Fewer than three presses could end a hidden visit by chance; codes are whole numbers only.
        for (String keys : new String[] {"[87]", "[88,88]", "[87,87,\"88\"]", "[87,87,88.5]", "[87,87,true]",
                "[87,87,0]", "[87,87,1001]", "[]"}) {
            Reply reply = call("POST", "/api/service-mode/preset", "{\"exitKeys\":" + keys + "}");
            assertEquals(keys + " -> " + reply, 400, reply.status);
            assertFalse(keys, reply.json.optBoolean("success", true));
        }
        assertFalse(car.calls.toString(), car.calls.contains("write:serviceModePreset"));

        Reply saved = call("POST", "/api/service-mode/preset", "{\"exitKeys\":[87,87,88]}");
        assertEquals(saved.toString(), 200, saved.status);
        assertEquals("[87,87,88]", saved.json.getJSONObject("preset").getJSONArray("exitKeys").toString());
        // A shorter combo stored before is never offered: the default comes back instead.
        car.sections.put("serviceModePreset", new JSONObject().put("exitKeys", new JSONArray().put(87)));
        assertEquals("[87,87,87,88,88,88]", call("GET", "/api/service-mode/preset", null).json
                .getJSONObject("preset").getJSONArray("exitKeys").toString());
    }

    // ---- end ----

    @Test
    public void endTellsHowTheVisitWasEnded() throws Exception {
        start(new JSONObject().put("hidden", true));
        Reply ended = call("POST", "/api/service-mode/end", "");
        assertEquals(ended.toString(), 200, ended.status);
        assertEquals("ended:phone", lastAlert());

        start(new JSONObject().put("hidden", true));
        ended = call("POST", "/api/service-mode/end", "{}");
        assertEquals(ended.toString(), 200, ended.status);
        assertEquals("ended:phone", lastAlert());

        start(new JSONObject().put("hidden", true));
        ended = call("POST", "/api/service-mode/end", "{\"reason\":\"combo\"}");
        assertEquals(ended.toString(), 200, ended.status);
        assertEquals("ended:combo", lastAlert());
    }

    @Test
    public void endRefusesOtherReasons() throws Exception {
        start(new JSONObject().put("hidden", true));
        for (String body : new String[] {"{\"reason\":\"telegram\"}", "{\"reason\":\"expired\"}",
                "{\"reason\":\"manual\"}", "{\"reason\":5}", "{\"reason\":null}", "{\"why\":\"phone\"}",
                "{\"reason\":\"phone\",\"now\":true}", "{bad", "[]"}) {
            Reply reply = call("POST", "/api/service-mode/end", body);
            assertEquals(body + " -> " + reply, 400, reply.status);
            assertFalse(body, reply.json.optBoolean("success", true));
        }
        JSONObject status = call("GET", "/api/service-mode/status", null).json;
        assertTrue("a refused End leaves the visit on", status.getBoolean("active"));
        assertTrue(status.getBoolean("hidden"));
    }

    // ---- status ----

    @Test
    public void statusTellsWhereHomeIsDuringAHiddenVisit() throws Exception {
        JSONObject status = call("GET", "/api/service-mode/status", null).json;
        assertFalse("no visit: status as before", status.has("home"));

        Reply partial = start(new JSONObject().put("hidden", false).put("keep", new JSONObject())
                .put("hiddenPackages", new JSONArray().put(APP)));
        assertEquals(partial.toString(), 200, partial.status);
        assertFalse(call("GET", "/api/service-mode/status", null).json.has("home"));
        call("POST", "/api/service-mode/end", "");

        // The launcher bundle's word (LauncherBundle.visitHomeStatus): BYD's home has HOME for the visit.
        start(new JSONObject().put("hidden", true));
        status = call("GET", "/api/service-mode/status", null).json;
        JSONObject home = status.getJSONObject("home");
        assertEquals("handed", home.getString("state"));
        assertTrue(home.getBoolean("stockHome"));
        assertTrue(status.getBoolean("entryHidden"));
        assertEquals("", status.getString("lastError"));

        // No other home on this car: the launcher stays the home, and the status says so rather than "not yet".
        car.launcherHome = new JSONObject().put("state", "kept").put("stockHome", false);
        home = call("GET", "/api/service-mode/status", null).json.getJSONObject("home");
        assertEquals("kept", home.getString("state"));
        assertFalse(home.getBoolean("stockHome"));

        car.launcherHome = null;
        status = call("GET", "/api/service-mode/status", null).json;
        assertTrue(status.toString(), status.has("home") && status.isNull("home"));
        car.launcherHomeFailure = new IllegalStateException("no package manager");
        assertTrue(call("GET", "/api/service-mode/status", null).json.isNull("home"));
        car.launcherHomeFailure = null;

        // While the visit ends (its icon not back yet), the status still tells where HOME is.
        car.showFailures = 5;
        car.launcherHome = new JSONObject().put("state", "restoring").put("stockHome", true);
        call("POST", "/api/service-mode/end", "");
        status = call("GET", "/api/service-mode/status", null).json;
        assertTrue(status.toString(), status.getBoolean("restoring"));
        assertEquals("restoring", status.getJSONObject("home").getString("state"));
    }

    @Test
    public void statusTellsWhetherTheClusterIsStock() throws Exception {
        assertFalse("no visit: status as before", call("GET", "/api/service-mode/status", null).json.has("cluster"));
        start(new JSONObject().put("hidden", false).put("hiddenPackages", new JSONArray().put(APP)));
        assertFalse(call("GET", "/api/service-mode/status", null).json.has("cluster"));
        call("POST", "/api/service-mode/end", "");

        // A hidden visit: BYD's own cluster, or OverDrive's takeover still closing, or not known.
        start(new JSONObject().put("hidden", true));
        car.clusterStock = Boolean.TRUE;
        assertEquals("stock", call("GET", "/api/service-mode/status", null).json.getString("cluster"));
        car.clusterStock = Boolean.FALSE;
        assertEquals("overdrive", call("GET", "/api/service-mode/status", null).json.getString("cluster"));
        car.clusterStock = null;
        JSONObject status = call("GET", "/api/service-mode/status", null).json;
        assertTrue(status.toString(), status.has("cluster") && status.isNull("cluster"));
        car.clusterFailure = new IllegalStateException("no projection controller");
        assertTrue(call("GET", "/api/service-mode/status", null).json.isNull("cluster"));
        car.clusterFailure = null;

        // From the public cluster state the visit closes: the DiLink 3/4 projection, a DiLink 5 session, the
        // cluster session owners' seam (stubbed in the open-source build).
        String device = ServiceVisitTestSupport.read("app/src/main/java/com/overdrive/app/server/ServiceModePlatform.java");
        String stock = device.substring(device.indexOf("public Boolean clusterStock() {"));
        stock = stock.substring(0, stock.indexOf("\n        }\n") + 10);
        for (String source : new String[] {"ClusterProjectionController.clusterAdasState()",
                "ClusterTransport.usesHostedProjectionService()", "DiLink5ClusterCast.clusterAdasState()",
                "CustomLayoutsController.ownsCluster()"}) {
            assertTrue(source, stock.contains(source));
        }
    }

    @Test
    public void presetSaysWhetherAnOwnerPinIsSet() throws Exception {
        // The page nudges the owner to set a PIN, so the exit combo can't end a visit by accident.
        assertFalse(call("GET", "/api/service-mode/preset", null).json.getBoolean("ownerPin"));
        JSONObject pin = new JSONObject().put("hash", "aGFzaA==").put("salt", "c2FsdA==").put("iterations", 1);
        car.sections.put("pinLock", new JSONObject(pin.toString()).put("enabled", true));
        assertTrue("the app lock's PIN", call("GET", "/api/service-mode/preset", null).json.getBoolean("ownerPin"));
        car.sections.put("pinLock", new JSONObject(pin.toString()).put("pinWithoutAppLock", true));
        assertTrue("a PIN set without the app lock", call("GET", "/api/service-mode/preset", null).json
                .getBoolean("ownerPin"));
        car.sections.put("pinLock", new JSONObject(pin.toString()).put("enabled", false));
        assertFalse("turned off", call("GET", "/api/service-mode/preset", null).json.getBoolean("ownerPin"));
        car.sections.put("pinLock", new JSONObject().put("enabled", true));
        assertFalse("no PIN material", call("GET", "/api/service-mode/preset", null).json.getBoolean("ownerPin"));
        // Only whether one is set leaves the car: never the PIN's material.
        String body = call("GET", "/api/service-mode/preset", null).json.toString();
        assertFalse(body, body.contains("hash") || body.contains("salt"));
    }

    @Test
    public void unknownRoutesStayUnknown() throws Exception {
        assertEquals(404, call("PUT", "/api/service-mode/preset", "{}").status);
        assertEquals(404, call("DELETE", "/api/service-mode/preset", null).status);
        assertEquals(404, call("GET", "/api/service-mode/presets", null).status);
    }

    // ---- helpers ----

    /** POST start for tomorrow with no apps or features, plus [options]' keys. */
    private Reply start(JSONObject options) throws Exception {
        JSONObject request = new JSONObject()
                .put("endDate", dateIn(car.now, 1))
                .put("hiddenPackages", new JSONArray())
                .put("disabledFeatures", new JSONArray());
        for (java.util.Iterator<String> keys = options.keys(); keys.hasNext(); ) {
            String key = keys.next();
            request.put(key, options.get(key));
        }
        return call("POST", "/api/service-mode/start", request.toString());
    }

    /** Start options that hide [APP]. */
    private static JSONObject withApp() throws Exception {
        return new JSONObject().put("hiddenPackages", new JSONArray().put(APP));
    }

    private static void assertRefused(Reply reply, String what) {
        assertEquals(what + " -> " + reply, 400, reply.status);
        assertFalse(what, reply.json.optBoolean("success", true));
        assertFalse(what, reply.json.optString("error", "").isEmpty());
    }

    /** No section written, nothing asked of the app or the settings: a refused request reached nothing. */
    private void assertNothingChanged() {
        assertFalse(car.calls.toString(), car.wroteAnything());
        assertFalse(car.calls.toString(), car.calls.contains("entry:hide"));
        List<String> none = Arrays.asList("putGlobal", "deleteGlobal", "shell");
        for (String call : car.calls) assertFalse(car.calls.toString(), none.contains(call));
    }

    private String lastAlert() {
        ServiceVisitAlerts.drainForTest();
        return alerts.isEmpty() ? "" : alerts.get(alerts.size() - 1);
    }
}
