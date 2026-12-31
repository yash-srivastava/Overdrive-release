package com.overdrive.app.automation.condition;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.overdrive.app.automation.Automations;

import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Test;

public class SeatPositionAppliedTriggerTest {
    private final SeatPositionAppliedTrigger trigger = new SeatPositionAppliedTrigger();

    @BeforeClass
    public static void logToStdout() {
        com.overdrive.app.logging.DaemonLogger.Config cfg =
                new com.overdrive.app.logging.DaemonLogger.Config();
        cfg.enableConsoleLog = false;
        cfg.enableFileLog = false;
        cfg.enableStdoutLog = true;
        com.overdrive.app.logging.DaemonLogger.configure(cfg);
    }

    /** The driver's apply publishes; an apply made by an automation run does not, so a rule can't loop. */
    @Test
    @SuppressWarnings("unchecked")
    public void applyInsideAnAutomationRunIsNotPublished() throws Exception {
        String byDriver = "user-trigger_test_driver_" + System.nanoTime();
        SeatPositionAppliedTrigger.publish(byDriver);
        assertNotNull(Automations.getStateValue(SeatPositionAppliedTrigger.event(byDriver)));

        java.lang.reflect.Field f = Automations.class.getDeclaredField("CURRENT_EXECUTION_TOKEN");
        f.setAccessible(true);
        ThreadLocal<Long> token = (ThreadLocal<Long>) f.get(null);
        String byRule = "user-trigger_test_rule_" + System.nanoTime();
        token.set(42L);
        try {
            SeatPositionAppliedTrigger.publish(byRule);
        } finally {
            token.remove();
        }
        assertNull(Automations.getStateValue(SeatPositionAppliedTrigger.event(byRule)));
    }

    private EventData parse(String variables) throws Exception {
        return trigger.eventData(new JSONObject("{\"variables\":" + variables + "}"));
    }

    @Test
    public void storedPositionMatchesThePublishedKey() throws Exception {
        assertEquals(SeatPositionAppliedTrigger.event("user-driver_1"), parse("{\"position\":\"user-driver_1\"}"));
    }

    @Test
    public void anyPositionIsAStoredChoice() throws Exception {
        assertEquals(SeatPositionAppliedTrigger.event("any"), parse("{\"position\":\"any\"}"));
    }

    @Test
    public void missingOrMalformedPositionIsRejected() throws Exception {
        assertNull(parse("{}"));
        assertNull(parse("{\"position\":\"\"}"));
        assertNull(parse("{\"position\":\"a\\\"b\"}"));
    }

    @Test
    public void triggerOnly() {
        assertFalse(trigger.canCondition());
    }
}
