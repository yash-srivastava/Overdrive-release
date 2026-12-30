package com.overdrive.app.automation.condition;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.AutomationCategories;
import com.overdrive.app.automation.Automations;
import com.overdrive.app.automation.action.SetVariableAction;
import com.overdrive.app.automation.value.Value;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.UUID;

/** Route guidance as the rules see it: the app's three words, and its silence (#2710). */
public class RouteEventTest {
    private final String id = UUID.randomUUID().toString().substring(0, 8);
    private final String starts = "routeStarts_" + id;
    private final String ends = "routeEnds_" + id;
    private final long silentMs = RouteEvent.silentMs;

    /** android.util.Log is not mocked on the JVM. */
    @BeforeClass
    public static void muteAndroidLog() {
        DaemonLogger.Config cfg = new DaemonLogger.Config();
        cfg.enableConsoleLog = false;
        cfg.enableFileLog = false;
        cfg.enableStdoutLog = true;
        DaemonLogger.configure(cfg);
    }

    @Before
    public void setUp() throws Exception {
        RouteEvent.relayed("ended");
        assertTrue(Automations.updateAutomation(starts, countWhen("on", starts)));
        assertTrue(Automations.updateAutomation(ends, countWhen("off", ends)));
    }

    @After
    public void tearDown() {
        RouteEvent.silentMs = silentMs;
        RouteEvent.relayed("ended");
        Automations.deleteAutomation(starts);
        Automations.deleteAutomation(ends);
    }

    private static JSONObject countWhen(String value, String counter) throws Exception {
        return new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject()
                        .put("type", "routeGuidance").put("variables", new JSONObject())))
                .put("conditions", new JSONArray().put(new JSONObject()
                        .put("type", "routeGuidance").put("variables", new JSONObject())
                        .put("comparator", "eq").put("value", value)))
                .put("delay", 0)
                .put("actions", new JSONArray().put(new JSONObject()
                        .put("type", "incrementVariable")
                        .put("variables", new JSONObject().put("name", counter).put("amount", 1))))
                .put("name", counter)
                .put("disabled", false);
    }

    @Test
    public void aRouteFiresOnceAsItStartsAndOnceAsItEnds() throws Exception {
        RouteEvent.relayed("started");
        awaitCount(starts, 1);
        assertEquals("on", state());
        RouteEvent.relayed("running");
        RouteEvent.relayed("started");
        RouteEvent.relayed("ended");
        RouteEvent.relayed("ended");
        awaitCount(ends, 1);
        assertEquals("off", state());
        settle();
        assertEquals("one start", 1, count(starts));
        assertEquals("one end", 1, count(ends));
    }

    @Test
    public void aRouteFoundRunningAfterADaemonRestartFiresOnlyItsEnd() throws Exception {
        RouteEvent.relayed("running");
        assertEquals("conditions know it", "on", state());
        settle();
        assertEquals(0, count(starts));
        RouteEvent.relayed("ended");
        awaitCount(ends, 1);
    }

    @Test
    public void aRouteEndsWhenTheAppGoesQuiet() throws Exception {
        RouteEvent.silentMs = 300;
        RouteEvent.relayed("started");
        awaitCount(starts, 1);
        awaitCount(ends, 1);
        assertEquals("off", state());
    }

    @Test
    public void onlyTheThreeWordsAreTaken() {
        assertTrue(Automations.publishExternalEvent("routeGuidance", "started"));
        assertEquals("on", state());
        for (String word : new String[] {"on", "off", "", null}) {
            assertFalse(Automations.publishExternalEvent("routeGuidance", word));
        }
        assertEquals("on", state());
        assertNotEquals(AutomationCategories.OTHER, AutomationCategories.forId("routeGuidance"));
    }

    private static String state() {
        return String.valueOf(Automations.getStateValue(BydEvent.ROUTE_GUIDANCE));
    }

    private static int count(String counter) {
        Value v = Automations.getStateValue(SetVariableAction.variableEvent(counter));
        String text = v == null ? "" : v.toString();
        return text.isEmpty() ? 0 : (int) Double.parseDouble(text);
    }

    private static void awaitCount(String counter, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (count(counter) < expected && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertEquals(counter, expected, count(counter));
    }

    /** The queue works on its own thread: time for a run that should not come. */
    private static void settle() throws InterruptedException {
        Thread.sleep(700);
    }
}
