package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class SafeLocationTest {

    @Test public void radiusClampsToFiveThousandMetres() throws Exception {
        assertEquals(5000, new SafeLocation("City", 14.6, 121.0, 5000).getRadiusMeters());
        assertEquals(5000, new SafeLocation("City", 14.6, 121.0, 99999).getRadiusMeters());
        assertEquals(15, new SafeLocation("Home", 14.6, 121.0, 1).getRadiusMeters());

        SafeLocation zone = new SafeLocation("Home", 14.6, 121.0, 150);
        zone.setRadiusMeters(5000);
        assertEquals(5000, zone.getRadiusMeters());
        zone.setRadiusMeters(99999);
        assertEquals(5000, zone.getRadiusMeters());

        JSONObject json = new JSONObject();
        json.put("name", "City");
        json.put("lat", 14.6);
        json.put("lng", 121.0);
        json.put("radiusM", 5000);
        assertEquals(5000, new SafeLocation(json).getRadiusMeters());
        json.put("radiusM", 99999);
        assertEquals(5000, new SafeLocation(json).getRadiusMeters());
    }

    @Test public void onlySmallZonesNamePlaces() {
        assertTrue(new SafeLocation("Home", 14.6, 121.0, 500).namesPlaces());
        assertFalse(new SafeLocation("City", 14.6, 121.0, 501).namesPlaces());
        assertFalse(new SafeLocation("City", 14.6, 121.0, 5000).namesPlaces());
    }
}
