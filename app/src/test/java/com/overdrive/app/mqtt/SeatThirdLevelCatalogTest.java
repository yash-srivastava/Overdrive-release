package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.value.Label;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * seat-levels: the seat selects take "max", a seat's third level, only on a seat whose top level is 3; Home Assistant's
 * options and the automation editor's stay off/low/high, so a car with two levels never offers a third.
 */
public class SeatThirdLevelCatalogTest {

    @Test
    public void maxIsTheThirdLevelOnlyWhereTheSeatHasOne() {
        assertEquals(3, VehicleControlCatalog.seatLevel("max", 3));
        assertEquals(3, VehicleControlCatalog.seatLevel(" MAX ", 3));
        assertEquals(-1, VehicleControlCatalog.seatLevel("max", 2));
    }

    @Test
    public void theUsualWordsAreUnchanged() {
        for (int top = 2; top <= 3; top++) {
            assertEquals(0, VehicleControlCatalog.seatLevel("off", top));
            assertEquals(1, VehicleControlCatalog.seatLevel("low", top));
            assertEquals(2, VehicleControlCatalog.seatLevel("high", top));
            assertEquals(2, VehicleControlCatalog.seatLevel("medium", top));
            assertEquals(-1, VehicleControlCatalog.seatLevel("hot", top));
            assertEquals(-1, VehicleControlCatalog.seatLevel("", top));
        }
        assertEquals(-1, VehicleControlCatalog.seatLevel(null, 3));
    }

    @Test
    public void theSelectsStateForAThirdLevelIsHigh() {
        assertEquals("off", VehicleControlCatalog.seatOption(0));
        assertEquals("low", VehicleControlCatalog.seatOption(1));
        assertEquals("high", VehicleControlCatalog.seatOption(2));
        assertEquals("high", VehicleControlCatalog.seatOption(3));
    }

    @Test
    public void anUnlistedWordIsTakenButNeverOffered() throws Exception {
        EnumType e = new EnumType(new Label("payload", "automation.state"),
                new Label("off", "automation.off"), new Label("high", "automation.high")).alsoAccepts("max");
        assertTrue(e.isValidValue("off"));
        assertTrue(e.isValidValue("max"));
        assertFalse(e.isValidValue("medium"));
        JSONArray offered = new JSONArray();
        for (Label l : e.getOptions()) offered.put(l.getId());
        assertEquals("[\"off\",\"high\"]", offered.toString());
        JSONObject schema = e.toJson();
        assertFalse(schema.toString().contains("\"max\""));
    }
}
