package com.overdrive.app.notifications.sinks;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.notifications.NotificationEvent;
import com.overdrive.app.notifications.push.PushSubscription;

import org.json.JSONObject;
import org.junit.Test;

public class PushSinkImpactMuteTest {

    @Test
    public void impactOnlyClipFollowsTheParkedImpactMute() throws Exception {
        PushSubscription sub = sub("surveillance.impact");
        assertTrue(PushSink.isMutedFor(sub, clip(new JSONObject().put("impactOnly", true))));
        assertFalse(PushSink.isMutedFor(sub, clip(new JSONObject())));
    }

    @Test
    public void unmutedDeviceStillGetsTheImpactOnlyClip() throws Exception {
        assertFalse(PushSink.isMutedFor(sub(), clip(new JSONObject().put("impactOnly", true))));
    }

    @Test
    public void motionTierMuteStillApplies() {
        assertTrue(PushSink.isMutedFor(sub("surveillance.motion.alert"), clip(new JSONObject())));
    }

    private static PushSubscription sub(String... muted) {
        PushSubscription s = new PushSubscription("id", "https://push.example/e", new byte[0],
                new byte[0], null, 1L);
        for (String m : muted) s.mutedCategories.add(m);
        return s;
    }

    private static NotificationEvent clip(JSONObject data) {
        return new NotificationEvent("surveillance.motion.alert", NotificationEvent.Severity.WARN,
                "t", "b", "tag", null, data);
    }
}
