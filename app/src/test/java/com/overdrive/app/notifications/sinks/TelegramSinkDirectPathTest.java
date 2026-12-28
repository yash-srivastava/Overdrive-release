package com.overdrive.app.notifications.sinks;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TelegramSinkDirectPathTest {

    @Test
    public void parkedImpactIsForwardedByTheSink() {
        assertFalse(TelegramSink.isDeliveredDirectly("surveillance.impact"));
    }

    @Test
    public void motionCategoriesStayOnTheDirectPath() {
        assertTrue(TelegramSink.isDeliveredDirectly("surveillance.motion"));
        assertTrue(TelegramSink.isDeliveredDirectly("surveillance.motion.alert"));
        assertTrue(TelegramSink.isDeliveredDirectly("surveillance.motion.critical"));
        assertTrue(TelegramSink.isDeliveredDirectly("surveillance.proximity"));
    }

    @Test
    public void otherCategoriesAreNotDirect() {
        assertFalse(TelegramSink.isDeliveredDirectly("vehicle.health.tyre.alarm"));
        assertFalse(TelegramSink.isDeliveredDirectly(null));
    }
}
