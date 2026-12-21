package com.overdrive.app.automation.condition;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

public class SeatPositionAppliedTriggerTest {
    private final SeatPositionAppliedTrigger trigger = new SeatPositionAppliedTrigger();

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
