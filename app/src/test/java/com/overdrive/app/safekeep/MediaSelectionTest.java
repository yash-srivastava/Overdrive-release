package com.overdrive.app.safekeep;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class MediaSelectionTest {

    @Test
    public void videosOnlyDefaultsOffAndIsIndependentPerDestination() throws Exception {
        JSONArray destinations = new JSONArray()
                .put(new JSONObject().put("id", "legacy"))
                .put(new JSONObject().put("id", "full").put("videosOnly", false))
                .put(new JSONObject().put("id", "video").put("videosOnly", true));
        SafeKeepConfig cfg = SafeKeepConfig.from(new JSONObject().put(SafeKeepConfig.SECTION,
                new JSONObject().put("destinations", destinations)));
        assertFalse(cfg.destination("legacy").videosOnly);
        assertTrue(cfg.destination("legacy").includesMediaFile(false));
        assertTrue(cfg.destination("full").includesMediaFile(false));
        assertTrue(cfg.destination("video").videosOnly);
        assertFalse(cfg.destination("video").includesMediaFile(false));
        for (SafeKeepConfig.Destination d : cfg.destinations) {
            assertTrue(d.includesMediaFile(true));
        }
    }
}
